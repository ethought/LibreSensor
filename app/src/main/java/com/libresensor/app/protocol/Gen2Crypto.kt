package com.libresensor.app.protocol

/**
 * Libre 2+ (Gen2) cipher primitives.
 *
 * Ported from the public protocol description and Juggluco's clean-room Gen2
 * implementation. The sensor uses a Speck-based block cipher with a CMAC KDF,
 * a CRC16 and a CTR-style stream.
 */
object Gen2Crypto {

    const val NFC = 0
    const val BLE = 1

    private const val SPECK_ROUNDS = 27
    private const val KEY_BYTES = 16
    private const val RANDOM_BYTES = 7
    private const val AUTH_REQUEST_BYTES = 19

    private val sensorRoots = arrayOf(
        byteArrayOf(
            0xA1.toByte(), 0xAA.toByte(), 0x73, 0x8F.toByte(), 0x0C, 0xF7.toByte(), 0x58, 0x01,
            0xA1.toByte(), 0x6D, 0xD4.toByte(), 0xF7.toByte(), 0x90.toByte(), 0x6E, 0x97.toByte(), 0x2A
        ),
        byteArrayOf(
            0x3C, 0xE8.toByte(), 0xBD.toByte(), 0xBB.toByte(), 0x8C.toByte(), 0xB3.toByte(), 0x0A, 0x48,
            0xA7.toByte(), 0xD6.toByte(), 0x93.toByte(), 0xF7.toByte(), 0xB7.toByte(), 0x2E, 0xEC.toByte(), 0x6C
        )
    )

    private val sessionRoots = arrayOf(
        byteArrayOf(
            0xE8.toByte(), 0x2F, 0x8F.toByte(), 0xC3.toByte(), 0x21, 0x99.toByte(), 0x56, 0x3C,
            0xFD.toByte(), 0xA8.toByte(), 0x0C, 0x7F, 0x6C, 0x2A, 0x67, 0x21
        ),
        byteArrayOf(
            0x4E, 0x28, 0x73, 0xBD.toByte(), 0x16, 0xC5.toByte(), 0x4A, 0xDC.toByte(),
            0xE0.toByte(), 0x38, 0xEA.toByte(), 0xD5.toByte(), 0xB2.toByte(), 0x5B, 0x68, 0xA3.toByte()
        )
    )

    private val sensorLabel: ByteArray =
        "ADC_*SpeckPatch#".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    private val sessionLabel: ByteArray =
        "ADC_*SpecKpatch#".toByteArray(Charsets.US_ASCII) + byteArrayOf(0)

    private val outputBits = byteArrayOf(128.toByte(), 0)

    fun deriveSensorKey(rootSlot: Int, uid: ByteArray): ByteArray? {
        if (uid.size < 2) return null
        val slot = rootSlot.coerceIn(1, 2)
        return deriveKey(sensorRoots[slot - 1], sensorLabel, uid.copyOfRange(0, uid.size - 2))
    }

    fun deriveSessionKey(rootSlot: Int, context: ByteArray): ByteArray {
        val slot = rootSlot.coerceIn(1, 2)
        return deriveKey(sessionRoots[slot - 1], sessionLabel, context)
    }

    private fun load32(bytes: ByteArray, offset: Int = 0): Int {
        return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun store32(bytes: ByteArray, offset: Int, word: Int) {
        bytes[offset] = (word and 0xFF).toByte()
        bytes[offset + 1] = ((word ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((word ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((word ushr 24) and 0xFF).toByte()
    }

    private fun expandKey(key: ByteArray): IntArray {
        val roundKeys = IntArray(SPECK_ROUNDS)
        var current = load32(key, 0)
        var oldest = load32(key, 4)
        var middle = load32(key, 8)
        var newest = load32(key, 12)
        for (round in 0 until SPECK_ROUNDS) {
            roundKeys[round] = current
            val next = (Integer.rotateRight(oldest, 8) + current) xor round
            current = Integer.rotateLeft(current, 3) xor next
            oldest = middle
            middle = newest
            newest = next
        }
        return roundKeys
    }

    private fun encryptBlock(roundKeys: IntArray, input: ByteArray, output: ByteArray) {
        var left = load32(input, 4)
        var right = load32(input, 0)
        for (round in 0 until SPECK_ROUNDS) {
            left = (Integer.rotateRight(left, 8) + right) xor roundKeys[round]
            right = Integer.rotateLeft(right, 3) xor left
        }
        store32(output, 0, right)
        store32(output, 4, left)
    }

    private fun xorKeystream(
        roundKeys: IntArray,
        nonce: ByteArray,
        input: ByteArray,
        output: ByteArray,
        inputOffset: Int,
        outputOffset: Int,
        count: Int
    ) {
        val keystream = ByteArray(8)
        encryptBlock(roundKeys, nonce, keystream)
        for (i in 0 until count) {
            output[outputOffset + i] = (input[inputOffset + i].toInt() xor keystream[i].toInt()).toByte()
        }
    }

    fun cryptCtr(
        key: ByteArray,
        nonce: ByteArray,
        input: ByteArray,
        output: ByteArray,
        size: Int,
        inputOffset: Int = 0,
        outputOffset: Int = 0
    ) {
        val roundKeys = expandKey(key)
        var remaining = size
        var inOff = inputOffset
        var outOff = outputOffset
        while (remaining > 0) {
            val count = minOf(8, remaining)
            xorKeystream(roundKeys, nonce, input, output, inOff, outOff, count)
            nonce[0] = (nonce[0].toInt() + 1).toByte()
            inOff += count
            outOff += count
            remaining -= count
        }
    }

    private fun doubleCmacBlock(block: ByteArray) {
        val carry = (block[0].toInt() and 0x80) != 0
        for (i in 0..6) {
            block[i] = (((block[i].toInt() and 0xFF) shl 1) or
                    ((block[i + 1].toInt() and 0xFF) ushr 7)).toByte()
        }
        block[7] = (((block[7].toInt() and 0xFF) shl 1) xor (if (carry) 0x1b else 0)).toByte()
    }

    private class Cmac {
        val block = ByteArray(8)
        var used = 0
    }

    private fun cmacFeed(cmac: Cmac, roundKeys: IntArray, data: ByteArray, size: Int) {
        for (i in 0 until size) {
            if (cmac.used == 8) {
                encryptBlock(roundKeys, cmac.block, cmac.block)
                cmac.used = 0
            }
            cmac.block[cmac.used] = (cmac.block[cmac.used].toInt() xor data[i].toInt()).toByte()
            cmac.used++
        }
    }

    private fun deriveKey(root: ByteArray, label: ByteArray, context: ByteArray): ByteArray {
        val roundKeys = expandKey(root)
        val subkey = ByteArray(8)
        encryptBlock(roundKeys, subkey, subkey)
        doubleCmacBlock(subkey)
        if ((1 + label.size + context.size + outputBits.size) % 8 != 0) {
            doubleCmacBlock(subkey)
        }

        val key = ByteArray(KEY_BYTES)
        for (counter in 1..2) {
            val cmac = Cmac()
            cmacFeed(cmac, roundKeys, byteArrayOf(counter.toByte()), 1)
            cmacFeed(cmac, roundKeys, label, label.size)
            cmacFeed(cmac, roundKeys, context, context.size)
            cmacFeed(cmac, roundKeys, outputBits, outputBits.size)
            if (cmac.used < 8) {
                cmac.block[cmac.used] = (cmac.block[cmac.used].toInt() xor 0x80).toByte()
            }
            for (i in 0..7) {
                cmac.block[i] = (cmac.block[i].toInt() xor subkey[i].toInt()).toByte()
            }
            val encrypted = ByteArray(8)
            encryptBlock(roundKeys, cmac.block, encrypted)
            encrypted.copyInto(key, (counter - 1) * 8)
        }
        return key
    }

    private fun crcByte(crcIn: Int, byte: Int): Int {
        var crc = crcIn xor byte
        for (bit in 0 until 8) {
            crc = (crc ushr 1) xor (if ((crc and 1) != 0) 0x8408 else 0)
        }
        return crc and 0xFFFF
    }

    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crcByte(crc, b.toInt() and 0xFF)
        }
        if (data.size and 1 != 0) {
            crc = crcByte(crc, 0)
        }
        var reflected = 0
        for (bit in 0 until 16) {
            reflected = ((reflected shl 1) or (crc and 1)) and 0xFFFF
            crc = crc ushr 1
        }
        return reflected
    }

    fun matchesCrc(frame: ByteArray, payloadSize: Int): Boolean {
        if (frame.size < payloadSize + 2) return false
        val stored = (frame[payloadSize].toInt() and 0xFF) or
                ((frame[payloadSize + 1].toInt() and 0xFF) shl 8)
        return crc16(frame.copyOfRange(0, payloadSize)) == stored
    }

    fun selfTest(): Boolean {
        val key = byteArrayOf(0, 1, 2, 3, 8, 9, 10, 11, 16, 17, 18, 19, 24, 25, 26, 27)
        val plain = byteArrayOf(
            0x2D, 0x43, 0x75, 0x74, 0x74, 0x65, 0x72, 0x3B
        )
        val expected = byteArrayOf(
            0x8B.toByte(), 0x02, 0x4E, 0x45, 0x48, 0xA5.toByte(), 0x6F, 0x8C.toByte()
        )
        val encrypted = ByteArray(8)
        encryptBlock(expandKey(key), plain, encrypted)
        return encrypted.contentEquals(expected)
    }

    fun makeAuthNonce(
        salt: ByteArray,
        counter: ByteArray,
        transport: Int,
        counterStep: Int
    ): ByteArray {
        val nonce = ByteArray(8)
        nonce[0] = 0
        nonce[1] = salt[0]
        nonce[2] = salt[1]
        nonce[3] = ((salt[2].toInt() and 0x7F) or (if (transport == BLE) 0x80 else 0)).toByte()
        store32(nonce, 4, load32(counter) + counterStep)
        return nonce
    }

    fun makeDataNonce(
        streamPrefix: ByteArray,
        nfcEpoch: ByteArray,
        transport: Int
    ): ByteArray {
        val nonce = ByteArray(8)
        streamPrefix.copyInto(nonce, 2)
        if (transport == NFC) {
            nonce[5] = (nonce[5].toInt() and 0x7F).toByte()
            nfcEpoch.copyInto(nonce, 6)
        } else {
            nonce[5] = (nonce[5].toInt() or 0x80).toByte()
        }
        return nonce
    }

    fun writeAuthRequest(
        sensorKey: ByteArray,
        sensorRandom: ByteArray,
        hostRandom: ByteArray,
        salt: ByteArray,
        counter: ByteArray,
        transport: Int,
        command: Int,
        bleExtra: ByteArray?
    ): ByteArray {
        val headerSize = if (transport == BLE) 1 else 4
        val request = ByteArray(AUTH_REQUEST_BYTES)
        val payload = ByteArray(AUTH_REQUEST_BYTES - headerSize)
        val nonce = makeAuthNonce(salt, counter, transport, 0)

        if (headerSize - 1 > 0) {
            request.fill(0.toByte(), 0, headerSize - 1)
        }
        request[headerSize - 1] = command.toByte()

        hostRandom.copyInto(payload, 0, 0, RANDOM_BYTES)
        payload[7] = command.inv().toByte()

        var offset = 8
        if (bleExtra != null) {
            bleExtra.copyInto(payload, offset)
            offset += 3
        }
        sensorRandom.copyInto(payload, offset)

        cryptCtr(sensorKey, nonce, payload, payload, payload.size)
        payload.copyInto(request, headerSize)
        return request
    }

    fun decryptBleFrame(
        sessionKey: ByteArray,
        streamPrefix: ByteArray,
        input: ByteArray
    ): ByteArray? {
        if (input.size < 46) return null
        val output = ByteArray(input.size)
        val nonce = ByteArray(8)
        streamPrefix.copyInto(nonce, 2)
        nonce[5] = (nonce[5].toInt() or 0x80).toByte()
        output[0] = input[0]
        nonce[6] = input[0]
        output[1] = input[1]
        nonce[7] = input[1]
        val decrypted = ByteArray(input.size - 2)
        cryptCtr(sessionKey, nonce, input.copyOfRange(2, input.size), decrypted, decrypted.size)
        decrypted.copyInto(output, 2)
        return output
    }
}
