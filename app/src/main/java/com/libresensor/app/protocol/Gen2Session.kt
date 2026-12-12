package com.libresensor.app.protocol

import java.security.SecureRandom

/**
 * Stateful Gen2 authentication session.
 *
 * One instance corresponds to one NFC or BLE exchange. The exchange values
 * (salt, counter, sensor random, stream prefix, ...) are retained so the
 * authentication response and the subsequent encrypted stream can be verified
 * and decrypted.
 */
class Gen2Session(
    val uid: ByteArray,
    val rootSlot: Int
) {
    private class Exchange {
        var streamPrefix = ByteArray(4)
        var salt = ByteArray(3)
        var counter = ByteArray(4)
        var sensorRandom = ByteArray(7)
        var hostRandom = ByteArray(7)
        var nfcEpoch = ByteArray(2)
    }

    private val exchange = Exchange()
    private val sensorKey: ByteArray = Gen2Crypto.deriveSensorKey(rootSlot, uid)
        ?: error("Invalid sensor UID")
    private var sessionKey: ByteArray? = null
    private var dataNonce: ByteArray? = null

    fun buildNfcAuthRequest(command: Int, challenge: ByteArray, hostRandom: ByteArray): ByteArray? {
        if (challenge.size != 25) return null
        if (!Gen2Crypto.matchesCrc(challenge, 23)) return null

        challenge.copyInto(exchange.sensorRandom, 0, 0, 7)
        challenge.copyInto(exchange.counter, 0, 7, 11)
        challenge.copyInto(exchange.salt, 0, 14, 17)
        challenge.copyInto(exchange.streamPrefix, 0, 17, 21)
        challenge.copyInto(exchange.nfcEpoch, 0, 21, 23)
        exchange.hostRandom = hostRandom.copyOf()

        return Gen2Crypto.writeAuthRequest(
            sensorKey = sensorKey,
            sensorRandom = exchange.sensorRandom,
            hostRandom = hostRandom,
            salt = exchange.salt,
            counter = exchange.counter,
            transport = Gen2Crypto.NFC,
            command = command,
            bleExtra = null
        )
    }

    fun buildBleAuthRequest(
        command: Int,
        provisioning: ByteArray,
        challenge: ByteArray,
        hostRandom: ByteArray
    ): ByteArray? {
        if (provisioning.size < 10 || challenge.size != 14) return null

        provisioning.copyInto(exchange.streamPrefix, 0, 0, 4)
        provisioning.copyInto(exchange.salt, 0, 4, 7)
        challenge.copyInto(exchange.sensorRandom, 0, 0, 7)
        challenge.copyInto(exchange.counter, 0, 7, 11)
        exchange.hostRandom = hostRandom.copyOf()

        return Gen2Crypto.writeAuthRequest(
            sensorKey = sensorKey,
            sensorRandom = exchange.sensorRandom,
            hostRandom = hostRandom,
            salt = exchange.salt,
            counter = exchange.counter,
            transport = Gen2Crypto.BLE,
            command = command,
            bleExtra = provisioning.copyOfRange(7, 10)
        )
    }

    fun acceptAuthResponse(transport: Int, response: ByteArray): Boolean {
        val headerSize = if (transport == Gen2Crypto.NFC) 8 else 0
        val plaintextSize = 23
        if (response.size != headerSize + plaintextSize + 2) return false

        val payload = response.copyOfRange(headerSize, response.size)
        if (transport == Gen2Crypto.NFC && !Gen2Crypto.matchesCrc(payload, plaintextSize)) {
            return false
        }

        val nonce = Gen2Crypto.makeAuthNonce(exchange.salt, exchange.counter, transport, 1)
        val plaintext = ByteArray(plaintextSize)
        Gen2Crypto.cryptCtr(sensorKey, nonce, payload, plaintext, plaintextSize)

        if (!plaintext.copyOfRange(0, 7).contentEquals(exchange.hostRandom)) {
            return false
        }

        sessionKey = Gen2Crypto.deriveSessionKey(rootSlot, plaintext.copyOfRange(7, 23))
        dataNonce = Gen2Crypto.makeDataNonce(exchange.streamPrefix, exchange.nfcEpoch, transport)
        return true
    }

    fun readCommandReply(transport: Int, response: ByteArray, payloadSize: Int): ByteArray? {
        val headerSize = if (transport == Gen2Crypto.NFC) 8 else 0
        val encryptedSize = payloadSize + 14
        if (response.size != headerSize + encryptedSize + 2) return null

        val encrypted = response.copyOfRange(headerSize, response.size)
        if (transport == Gen2Crypto.NFC && !Gen2Crypto.matchesCrc(encrypted, encryptedSize)) {
            return null
        }

        val nonce = Gen2Crypto.makeAuthNonce(exchange.salt, exchange.counter, transport, 1)
        val plaintext = ByteArray(encryptedSize)
        Gen2Crypto.cryptCtr(sensorKey, nonce, encrypted, plaintext, encryptedSize)

        if (!plaintext.copyOfRange(0, 7).contentEquals(exchange.sensorRandom)) {
            return null
        }
        val hostStart = 7 + payloadSize
        if (!plaintext.copyOfRange(hostStart, hostStart + 7).contentEquals(exchange.hostRandom)) {
            return null
        }
        return plaintext.copyOfRange(7, 7 + payloadSize)
    }

    fun exportStreamingMetadata(length: Int): ByteArray {
        require(length >= 9)
        val metadata = ByteArray(length)
        exchange.streamPrefix.copyInto(metadata, 0)
        exchange.salt.copyInto(metadata, 4)
        metadata[7] = (rootSlot and 0xFF).toByte()
        metadata[8] = ((rootSlot ushr 8) and 0xFF).toByte()
        return metadata
    }

    fun decryptNfcBlocks(firstBlock: Int, count: Int, encrypted: ByteArray): ByteArray? {
        val key = sessionKey ?: return null
        val nonce = dataNonce?.copyOf() ?: return null
        val output = ByteArray(count * 8)
        // Gen2Crypto.cryptCtr is not block-address based, so use a tiny helper.
        for (block in 0 until count) {
            nonce[1] = (firstBlock + block).toByte()
            val keystream = ByteArray(8)
            // encryptBlock is private; use cryptCtr with a zero counter.
            val zero = ByteArray(8)
            val blockNonce = nonce.copyOf()
            blockNonce[0] = 0
            Gen2Crypto.cryptCtr(key, blockNonce, zero, keystream, 8)
            for (i in 0 until 8) {
                output[block * 8 + i] =
                    (encrypted[block * 8 + i].toInt() xor keystream[i].toInt()).toByte()
            }
        }
        return output
    }

    fun decryptBleFrame(frame: ByteArray): ByteArray? {
        val key = sessionKey ?: return null
        return Gen2Crypto.decryptBleFrame(key, exchange.streamPrefix, frame)
    }

    companion object {
        fun random7(): ByteArray = ByteArray(7).also { SecureRandom().nextBytes(it) }
    }
}
