package com.libresensor.app.nfc

import android.nfc.Tag
import android.nfc.tech.NfcV
import com.libresensor.app.data.SensorConfig
import com.libresensor.app.protocol.CalibrationInfo
import com.libresensor.app.protocol.Gen1Crypto
import com.libresensor.app.protocol.Gen2Crypto
import com.libresensor.app.protocol.Gen2Session
import com.libresensor.app.protocol.PatchInfoMeta
import com.libresensor.app.protocol.SensorTypeInfo
import com.libresensor.app.util.toHex
import com.libresensor.app.util.toHexAddress
import java.io.IOException

/**
 * Unified NFC onboarding for FreeStyle Libre 2 (Gen1 & Gen2) and Libre 2+ sensors.
 *
 * Reads the tag's patchInfo (0xA1) to auto-detect Gen1 vs Gen2 and 14- vs 15-day
 * wear duration, then executes the matching activation and BLE streaming unlock flow.
 */
object Gen2Nfc {

    private const val NFC_FLAGS = 2
    private const val ABBOTT_COMMAND = 0xA1
    private const val ABBOTT_MANUFACTURER = 7

    private const val ACTIVATE = 0x1B
    private const val ENABLE_STREAMING = 0x1E
    private const val READ_CHALLENGE = 0x20
    private const val READ_ROOT_SLOT = 0x22

    private const val ISO_READ_SINGLE_BLOCK = 0x20
    private const val ISO_READ_MULTIPLE_BLOCKS = 0x23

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

            val patchInfo = readPatchInfo(nfc, uid, logger)
            val meta = if (patchInfo != null) {
                SensorTypeInfo.parsePatchInfo(patchInfo).also {
                    logger("NFC: patchInfo=${patchInfo.toHex()} -> ${it.modelName} (${it.lifetimeDays}d)")
                }
            } else {
                logger("NFC: patchInfo unavailable; assuming Gen2")
                PatchInfoMeta("FreeStyle Libre 2+ (Gen2)", 2, 15, true)
            }

            if (meta.securityGeneration == 1 && patchInfo != null) {
                onboardGen1(nfc, uid, patchInfo, meta, logger)
            } else {
                onboardGen2(nfc, uid, patchInfo, meta, logger)
            }
        } catch (e: Exception) {
            logger("NFC error: ${e.javaClass.name}: ${e.message ?: "no message"}")
            null
        } finally {
            try {
                nfc.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun onboardGen2(
        nfc: NfcV,
        uid: ByteArray,
        patchInfo: ByteArray?,
        meta: PatchInfoMeta,
        logger: (String) -> Unit
    ): OnboardResult? {
        val rootSlot = readRootSlot(nfc, uid, logger) ?: return null

        var activated = activateGen2(nfc, uid, rootSlot, logger)
        logger("NFC: Gen2 activation ${if (activated) "ok" else "not confirmed"}")

        var streaming = enableStreamingGen2(nfc, uid, rootSlot, logger)
        if (streaming == null) {
            logger("NFC: enable streaming failed, retrying activation")
            activated = activateGen2(nfc, uid, rootSlot, logger) || activated
            logger("NFC: Gen2 activation ${if (activated) "ok" else "failed"}")
            streaming = enableStreamingGen2(nfc, uid, rootSlot, logger)
        }
        if (streaming == null) {
            logger("NFC: could not enable Gen2 BLE streaming")
            return null
        }

        val config = SensorConfig(
            uidHex = uid.toHex(),
            address = streaming.address,
            provisioningHex = streaming.provisioning.toHex(),
            rootSlot = streaming.rootSlot,
            onboardedAt = System.currentTimeMillis(),
            securityGeneration = 2,
            modelName = meta.modelName,
            lifetimeDays = meta.lifetimeDays,
            patchInfoHex = patchInfo?.toHex().orEmpty()
        )
        logger("NFC: BLE address ${config.address}")
        logger("NFC: provisioning ${config.provisioningHex}")
        return OnboardResult(config, activated)
    }

    private fun onboardGen1(
        nfc: NfcV,
        uid: ByteArray,
        patchInfo: ByteArray,
        meta: PatchInfoMeta,
        logger: (String) -> Unit
    ): OnboardResult? {
        if (patchInfo.size < 6) {
            logger("NFC: Gen1 patchInfo too short (${patchInfo.size})")
            return null
        }

        // Try Gen1 activation (0xA1 0x1B). Already-active sensors may reject it harmlessly.
        val activated = activateGen1(nfc, uid, logger)
        logger("NFC: Gen1 activation ${if (activated) "ok" else "not confirmed"}")

        val unlockCode = ((System.currentTimeMillis() / 1000L) and 0xFFFFFFFFL).let {
            if (it == 0L) 42L else it
        }
        val params = byteArrayOf(
            (unlockCode and 0xFF).toByte(),
            ((unlockCode ushr 8) and 0xFF).toByte(),
            ((unlockCode ushr 16) and 0xFF).toByte(),
            ((unlockCode ushr 24) and 0xFF).toByte()
        )
        val patchTail = (patchInfo[4].toInt() and 0xFF) or ((patchInfo[5].toInt() and 0xFF) shl 8)
        val secret = (patchTail xor (unlockCode and 0xFFFFL).toInt()) and 0xFFFF

        val enableCmd = Gen1Crypto.buildNfcCommand(
            uid = uid,
            mfgByte = ABBOTT_MANUFACTURER.toByte(),
            subcommand = ENABLE_STREAMING,
            params = params,
            secret = secret
        )
        var outcome = transceive(nfc, enableCmd, "gen1EnableStreaming", logger)
        if (outcome.response == null && outcome.tagError != null && uid[6] != ABBOTT_MANUFACTURER.toByte()) {
            val retryCmd = Gen1Crypto.buildNfcCommand(uid, uid[6], ENABLE_STREAMING, params, secret)
            outcome = transceive(nfc, retryCmd, "gen1EnableStreaming(uidMfg)", logger)
        }

        val response = outcome.response
        if (response == null || response.size < 7) {
            logger("NFC: Gen1 enable streaming failed (${outcome.tagError?.toHex() ?: "len=${response?.size ?: 0}"})")
            return null
        }

        val rawAddr = response.copyOfRange(1, 7)
        val bleAddress = rawAddr.reversedArray().toHexAddress()
        logger("NFC: Gen1 enable streaming ok (rawAddr=${rawAddr.toHex()}, bleAddr=$bleAddress, unlockCode=$unlockCode)")

        // Read & decrypt 43 FRAM blocks for factory calibration and exact max lifetime.
        var calibration: CalibrationInfo? = null
        var lifetimeDays = meta.lifetimeDays
        val encryptedFram = readGen1Fram(nfc, logger)
        if (encryptedFram != null) {
            val decryptedFram = Gen1Crypto.decryptFram(uid, patchInfo, encryptedFram)
            if (decryptedFram != null) {
                calibration = CalibrationInfo.extractFromFram(decryptedFram)
                val maxLifeMin = CalibrationInfo.extractMaxLifeMinutes(decryptedFram)
                if (maxLifeMin != null) {
                    lifetimeDays = ((maxLifeMin + 720) / 1440).coerceIn(1, 30)
                }
                logger(
                    "NFC: Gen1 FRAM decrypted (cal=${if (calibration != null) "ok" else "unavailable"}, " +
                            "maxLife=${maxLifeMin ?: -1}m -> ${lifetimeDays}d)"
                )
            } else {
                logger("NFC: Gen1 FRAM decrypt failed")
            }
        } else {
            logger("NFC: Gen1 FRAM read skipped/incomplete (will use fallback scaling)")
        }

        val config = SensorConfig(
            uidHex = uid.toHex(),
            address = bleAddress,
            provisioningHex = "",
            rootSlot = 1,
            onboardedAt = System.currentTimeMillis(),
            securityGeneration = 1,
            modelName = meta.modelName,
            lifetimeDays = lifetimeDays,
            patchInfoHex = patchInfo.toHex(),
            unlockCode = unlockCode,
            unlockCount = 0,
            calibrationSerialized = calibration?.serialize().orEmpty()
        )
        return OnboardResult(config, activated)
    }

    private fun activateGen1(nfc: NfcV, uid: ByteArray, logger: (String) -> Unit): Boolean {
        val cmd = Gen1Crypto.buildNfcCommand(
            uid = uid,
            mfgByte = ABBOTT_MANUFACTURER.toByte(),
            subcommand = ACTIVATE,
            secret = Gen1Crypto.ACTIVATION_SECRET
        )
        var outcome = transceive(nfc, cmd, "gen1Activate", logger)
        if (outcome.response == null && outcome.tagError != null && uid[6] != ABBOTT_MANUFACTURER.toByte()) {
            val retryCmd = Gen1Crypto.buildNfcCommand(uid, uid[6], ACTIVATE, secret = Gen1Crypto.ACTIVATION_SECRET)
            outcome = transceive(nfc, retryCmd, "gen1Activate(uidMfg)", logger)
        }
        val resp = outcome.response
        if (resp != null) {
            logger("NFC: Gen1 activation reply ${resp.toHex()}")
            return true
        }
        return false
    }

    private fun readGen1Fram(nfc: NfcV, logger: (String) -> Unit): ByteArray? {
        val fram = ByteArray(43 * 8)
        var block = 0
        while (block < 43) {
            val count = minOf(3, 43 - block)
            val multiCmd = byteArrayOf(
                NFC_FLAGS.toByte(),
                ISO_READ_MULTIPLE_BLOCKS.toByte(),
                block.toByte(),
                (count - 1).toByte()
            )
            val multiResp = transceive(nfc, multiCmd, "readFram($block+$count)", logger).response
            if (multiResp != null && multiResp.size >= 1 + count * 8) {
                multiResp.copyInto(fram, block * 8, 1, 1 + count * 8)
                block += count
                continue
            }

            // Fallback to single-block read for Android NFC controllers that dislike 0x23
            for (b in block until block + count) {
                val singleCmd = byteArrayOf(NFC_FLAGS.toByte(), ISO_READ_SINGLE_BLOCK.toByte(), b.toByte())
                val singleResp = transceive(nfc, singleCmd, "readBlock($b)", logger).response
                if (singleResp == null || singleResp.size < 9) {
                    return null
                }
                singleResp.copyInto(fram, b * 8, 1, 9)
            }
            block += count
        }
        return fram
    }

    private fun readPatchInfo(nfc: NfcV, uid: ByteArray, logger: (String) -> Unit): ByteArray? {
        val cmd7 = byteArrayOf(NFC_FLAGS.toByte(), ABBOTT_COMMAND.toByte(), ABBOTT_MANUFACTURER.toByte())
        var outcome = transceive(nfc, cmd7, "getPatchInfo", logger)
        if (outcome.response == null && uid[6] != ABBOTT_MANUFACTURER.toByte()) {
            val cmdUid = byteArrayOf(NFC_FLAGS.toByte(), ABBOTT_COMMAND.toByte(), uid[6])
            outcome = transceive(nfc, cmdUid, "getPatchInfo(uidMfg)", logger)
        }
        val resp = outcome.response ?: return null
        if (resp.size < 7) return null
        return resp.copyOfRange(1, resp.size)
    }

    private fun enableStreamingGen2(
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

        val addressBytes = reply.copyOfRange(0, 6)
        val address = addressBytes.reversedArray().toHexAddress()
        logger("NFC: enable streaming ok (rawAddr=${addressBytes.toHex()}, bleAddr=$address)")

        return StreamResult(
            address = address,
            provisioning = provisioning,
            rootSlot = rootSlot
        )
    }

    private fun activateGen2(
        nfc: NfcV,
        uid: ByteArray,
        rootSlot: Int,
        logger: (String) -> Unit
    ): Boolean {
        val first = attemptActivateGen2(nfc, uid, rootSlot, ABBOTT_MANUFACTURER.toByte(), logger)
        if (first.first) return true
        if (first.second != null && uid[6] != ABBOTT_MANUFACTURER.toByte()) {
            logger("NFC: retrying activation with uid mfg 0x${String.format("%02x", uid[6].toInt() and 0xFF)}")
            return attemptActivateGen2(nfc, uid, rootSlot, uid[6], logger).first
        }
        return false
    }

    private fun attemptActivateGen2(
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
