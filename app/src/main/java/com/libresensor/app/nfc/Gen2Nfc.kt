package com.libresensor.app.nfc

import android.nfc.Tag
import android.nfc.tech.NfcV
import com.libresensor.app.data.SensorConfig
import com.libresensor.app.protocol.Gen2Crypto
import com.libresensor.app.protocol.Gen2Session
import com.libresensor.app.util.toHex
import com.libresensor.app.util.toHexAddress
import java.io.IOException

/**
 * NFC onboarding for Libre 2+ Gen2 sensors.
 *
 * The NFC exchange yields:
 *  - the authentication root slot,
 *  - a challenge used to authenticate the enable-streaming command,
 *  - the sensor's BLE address,
 *  - a 12-byte provisioning record used later by the BLE login.
 *
 * If the sensor is not yet activated, activation is attempted first and
 * streaming is enabled afterwards.
 */
object Gen2Nfc {

    private const val NFC_FLAGS = 2
    private const val ABBOTT_COMMAND = 0xA1
    private const val ABBOTT_MANUFACTURER = 7

    private const val ACTIVATE = 0x1B
    private const val ENABLE_STREAMING = 0x1E
    private const val READ_CHALLENGE = 0x20
    private const val READ_ROOT_SLOT = 0x22

    data class OnboardResult(
        val config: SensorConfig,
        val activated: Boolean
    )

    private data class StreamResult(
        val address: String,
        val provisioning: ByteArray,
        val rootSlot: Int
    )

    private data class TransceiveOutcome(
        val response: ByteArray?,
        val tagError: ByteArray? = null
    )

    fun onboard(tag: Tag, logger: (String) -> Unit): OnboardResult? {
        val nfc = NfcV.get(tag) ?: run {
            logger("NFC: tag is not NfcV")
            return null
        }
        return try {
            logger("NFC: connecting to tag")
            nfc.connect()
            logger("NFC: tag connected")
            val uid = tag.id
            if (uid.size < 7) {
                logger("NFC: unexpected UID length ${uid.size}")
                return null
            }
            logger("NFC: sensor UID ${uid.toHex()} (mfg=0x${String.format("%02x", uid[6].toInt() and 0xFF)})")

            val rootSlot = readRootSlot(nfc, uid, logger) ?: return null

            // Try activation first. If the sensor is already active, the tag
            // may return an error status; if it was just applied, activation
            // starts the 60-minute warm-up and allows BLE streaming.
            var activated = activate(nfc, uid, rootSlot, logger)
            logger("NFC: activation ${if (activated) "ok" else "not confirmed"}")

            var streaming = enableStreaming(nfc, uid, rootSlot, logger)
            if (streaming == null) {
                logger("NFC: enable streaming failed, retrying activation")
                activated = activate(nfc, uid, rootSlot, logger) || activated
                logger("NFC: activation ${if (activated) "ok" else "failed"}")
                streaming = enableStreaming(nfc, uid, rootSlot, logger)
            }
            if (streaming == null) {
                logger("NFC: could not enable BLE streaming")
                return null
            }

            val config = SensorConfig(
                uidHex = uid.toHex(),
                address = streaming.address,
                provisioningHex = streaming.provisioning.toHex(),
                rootSlot = streaming.rootSlot,
                onboardedAt = System.currentTimeMillis()
            )
            logger("NFC: BLE address ${config.address}")
            logger("NFC: provisioning ${config.provisioningHex}")
            OnboardResult(config, activated)
        } catch (e: Exception) {
            logger(
                "NFC error: ${e.javaClass.name}: ${e.message ?: "no message"}"
            )
            null
        } finally {
            try {
                nfc.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun enableStreaming(
        nfc: NfcV,
        uid: ByteArray,
        rootSlot: Int,
        logger: (String) -> Unit
    ): StreamResult? {
        val challenge = readChallenge(nfc, uid, logger) ?: return null
        val session = Gen2Session(uid, rootSlot)

        val request = session.buildNfcAuthRequest(
            ENABLE_STREAMING,
            challenge,
            Gen2Session.random7()
        ) ?: run {
            logger("NFC: streaming challenge validation failed")
            return null
        }
        prepareNfcRequest(request, ENABLE_STREAMING, ABBOTT_MANUFACTURER.toByte())

        val outcome = transceive(nfc, request, "enableStreaming", logger)
        val response = outcome.response
        if (response == null) {
            logger("NFC: enable streaming response was an error (${outcome.tagError?.toHex() ?: "no response"})")
            return null
        }

        val body = response.copyOfRange(1, response.size)
        val reply = session.readCommandReply(Gen2Crypto.NFC, body, 9) ?: run {
            logger("NFC: enable streaming reply auth failed (len=${body.size}, raw=${body.toHex()})")
            return null
        }
        val metadata = session.exportStreamingMetadata(9)
        val provisioning = ByteArray(12)
        metadata.copyInto(provisioning, 0, 0, 7)
        reply.copyInto(provisioning, 7, 6, 9)
        metadata.copyInto(provisioning, 10, 7, 9)

        // Libre 2 / 2+ returns the 6-byte BLE MAC address little-endian (LSB first).
        val addressBytes = reply.copyOfRange(0, 6)
        val address = addressBytes.reversedArray().toHexAddress()
        logger("NFC: enable streaming ok (rawAddr=${addressBytes.toHex()}, bleAddr=$address)")

        return StreamResult(
            address = address,
            provisioning = provisioning,
            rootSlot = rootSlot
        )
    }

    private fun activate(
        nfc: NfcV,
        uid: ByteArray,
        rootSlot: Int,
        logger: (String) -> Unit
    ): Boolean {
        val first = attemptActivate(nfc, uid, rootSlot, ABBOTT_MANUFACTURER.toByte(), logger)
        if (first.first) return true
        // If the tag explicitly returned an ISO 15693 error with mfg 0x07 and
        // its UID uses a different manufacturer byte (e.g. 0x7A on Libre 2+),
        // retry once using uid[6].
        if (first.second != null && uid[6] != ABBOTT_MANUFACTURER.toByte()) {
            logger("NFC: retrying activation with uid mfg 0x${String.format("%02x", uid[6].toInt() and 0xFF)}")
            return attemptActivate(nfc, uid, rootSlot, uid[6], logger).first
        }
        return false
    }

    private fun attemptActivate(
        nfc: NfcV,
        uid: ByteArray,
        rootSlot: Int,
        mfgByte: Byte,
        logger: (String) -> Unit
    ): Pair<Boolean, ByteArray?> {
        val challenge = readChallenge(nfc, uid, logger) ?: return false to null
        val session = Gen2Session(uid, rootSlot)
        val request = session.buildNfcAuthRequest(
            ACTIVATE,
            challenge,
            Gen2Session.random7()
        ) ?: run {
            logger("NFC: activation challenge validation failed")
            return false to null
        }
        prepareNfcRequest(request, ACTIVATE, mfgByte)

        val outcome = transceive(nfc, request, "activate", logger)
        val response = outcome.response
        if (response == null) {
            logger("NFC: activation response was an error (${outcome.tagError?.toHex() ?: "no response"})")
            return false to outcome.tagError
        }
        val body = response.copyOfRange(1, response.size)
        var reply = session.readCommandReply(Gen2Crypto.NFC, body, 5)
        if (reply == null && body.size >= 24) {
            val inferredPayloadSize = body.size - 8 - 14 - 2
            if (inferredPayloadSize >= 0 && inferredPayloadSize != 5) {
                logger("NFC: activation reply had payloadSize=$inferredPayloadSize (expected 5)")
                reply = session.readCommandReply(Gen2Crypto.NFC, body, inferredPayloadSize)
            }
        }
        if (reply == null) {
            logger("NFC: activation reply auth failed (len=${body.size}, raw=${body.toHex()})")
            return false to null
        }
        logger("NFC: activation reply ${reply.toHex()}")
        return true to null
    }

    private fun readRootSlot(nfc: NfcV, uid: ByteArray, logger: (String) -> Unit): Int? {
        val outcome = transceive(
            nfc,
            byteArrayOf(NFC_FLAGS.toByte(), ABBOTT_COMMAND.toByte(), uid[6], READ_ROOT_SLOT.toByte()),
            "readRootSlot",
            logger
        )
        val response = outcome.response
        if (response == null || response.size < 5) {
            logger("NFC: could not read root slot (${outcome.tagError?.toHex() ?: "len=${response?.size ?: 0}"})")
            return null
        }
        val rootSlot = (response[3].toInt() and 0xFF) or
                ((response[4].toInt() and 0xFF) shl 8)
        logger("NFC: root slot $rootSlot (raw=${response.toHex()})")
        return if (rootSlot in 1..2) rootSlot else 1
    }

    private fun readChallenge(nfc: NfcV, uid: ByteArray, logger: (String) -> Unit): ByteArray? {
        val outcome = transceive(
            nfc,
            byteArrayOf(NFC_FLAGS.toByte(), ABBOTT_COMMAND.toByte(), uid[6], READ_CHALLENGE.toByte()),
            "readChallenge",
            logger
        )
        val response = outcome.response
        if (response == null) {
            logger("NFC: could not read challenge (${outcome.tagError?.toHex() ?: "no response"})")
            return null
        }
        val challenge = response.copyOfRange(1, response.size)
        if (challenge.size != 25) {
            logger("NFC: unexpected challenge length ${challenge.size} (raw=${challenge.toHex()})")
            return null
        }
        return challenge
    }

    private fun prepareNfcRequest(request: ByteArray, command: Int, mfgByte: Byte) {
        request[0] = NFC_FLAGS.toByte()
        request[1] = ABBOTT_COMMAND.toByte()
        request[2] = mfgByte
        request[3] = command.toByte()
    }

    private fun transceive(
        nfc: NfcV,
        command: ByteArray,
        label: String,
        logger: (String) -> Unit
    ): TransceiveOutcome {
        var lastTagError: ByteArray? = null
        var tagErrorCount = 0
        repeat(5) { attempt ->
            try {
                if (!nfc.isConnected) {
                    logger("NFC: reconnecting for $label (attempt ${attempt + 1})")
                    nfc.connect()
                }
                val response = nfc.transceive(command)
                if (goodNfc(response)) {
                    return TransceiveOutcome(response)
                }
                lastTagError = response
                tagErrorCount++
                logger("NFC: $label error status ${response?.toHex() ?: "null"} (attempt ${attempt + 1})")
                if (tagErrorCount >= 2) {
                    return TransceiveOutcome(null, lastTagError)
                }
            } catch (e: IOException) {
                logger(
                    "NFC: $label ${e.javaClass.simpleName}: ${e.message ?: "no message"} " +
                            "(attempt ${attempt + 1})"
                )
                try {
                    nfc.close()
                } catch (_: Exception) {
                }
                try {
                    nfc.connect()
                } catch (_: Exception) {
                }
            } catch (e: Exception) {
                logger("NFC: $label ${e.javaClass.simpleName}: ${e.message ?: "no message"}")
                return TransceiveOutcome(null, lastTagError)
            }
            try {
                Thread.sleep(60)
            } catch (_: InterruptedException) {
            }
        }
        return TransceiveOutcome(null, lastTagError)
    }

    private fun goodNfc(data: ByteArray?): Boolean {
        return data != null && data.isNotEmpty() && (data[0].toInt() and 1) == 0
    }
}
