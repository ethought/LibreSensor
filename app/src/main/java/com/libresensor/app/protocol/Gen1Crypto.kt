package com.libresensor.app.protocol

/**
 * Libre 2 (Gen1) cryptographic primitives for NFC streaming unlock, FRAM
 * decryption, BLE login payload generation, and 46-byte BLE frame decryption.
 *
 * Ported from the public MIT-licensed DiaBLE / LibreTools protocol description.
 */
object Gen1Crypto {

    const val ACTIVATION_SECRET: Int = 0x1B6A

    private const val KEY0 = 0xA0C5
    private const val KEY1 = 0x6860
    private const val KEY2 = 0x0000
    private const val KEY3 = 0x14C6

    fun prepareVariables(uid: ByteArray, x: Int, y: Int): IntArray {
        val s1 = (u16le(uid, 4) + x + y) and 0xFFFF
        val s2 = (u16le(uid, 2) + KEY2) and 0xFFFF
        val s3 = (u16le(uid, 0) + (x * 2)) and 0xFFFF
        val s4 = (0x241A xor KEY3) and 0xFFFF
        return intArrayOf(s1, s2, s3, s4)
    }

    fun prepareVariables2(uid: ByteArray, i1: Int, i2: Int, i3: Int, i4: Int): IntArray {
        val s1 = (u16le(uid, 4) + i1) and 0xFFFF
        val s2 = (u16le(uid, 2) + i2) and 0xFFFF
        val s3 = (u16le(uid, 0) + i3 + KEY2) and 0xFFFF
        val s4 = (i4 + KEY3) and 0xFFFF
        return intArrayOf(s1, s2, s3, s4)
    }

    fun processCrypto(input: IntArray): IntArray {
        fun op(value: Int): Int {
            var res = (value and 0xFFFF) ushr 2
            if ((value and 1) != 0) res = res xor KEY1
            if ((value and 2) != 0) res = res xor KEY0
            return res and 0xFFFF
        }

        val r0 = (op(input[0]) xor input[3]) and 0xFFFF
        val r1 = (op(r0) xor input[2]) and 0xFFFF
        val r2 = (op(r1) xor input[1]) and 0xFFFF
        val r3 = (op(r2) xor input[0]) and 0xFFFF
        val r4 = op(r3)
        val r5 = op(r4 xor r0)
        val r6 = op(r5 xor r1)
        val r7 = op(r6 xor r2)

        val f1 = (r0 xor r4) and 0xFFFF
        val f2 = (r1 xor r5) and 0xFFFF
        val f3 = (r2 xor r6) and 0xFFFF
        val f4 = (r3 xor r7) and 0xFFFF
        return intArrayOf(f4, f3, f2, f1)
    }

    fun usefulFunction(uid: ByteArray, x: Int, y: Int): ByteArray {
        val blockKey = processCrypto(prepareVariables(uid, x and 0xFFFF, y and 0xFFFF))
        val r1 = (blockKey[0] xor 0x4163) and 0xFFFF
        val r2 = (blockKey[1] xor 0x4344) and 0xFFFF
        return byteArrayOf(
            (r1 and 0xFF).toByte(),
            ((r1 ushr 8) and 0xFF).toByte(),
            (r2 and 0xFF).toByte(),
            ((r2 ushr 8) and 0xFF).toByte()
        )
    }

    /**
     * Builds an ISO 15693 Abbott 0xA1 custom NFC command for Libre 2 (Gen1):
     * [flags=0x02, cmd=0xA1, mfg, subcommand, ...params, ...usefulFunction]
     */
    fun buildNfcCommand(
        uid: ByteArray,
        mfgByte: Byte,
        subcommand: Int,
        params: ByteArray = ByteArray(0),
        secret: Int = ACTIVATION_SECRET
    ): ByteArray {
        val auth = if (subcommand < 0x20) {
            usefulFunction(uid, subcommand, secret)
        } else {
            ByteArray(0)
        }
        val out = ByteArray(4 + params.size + auth.size)
        out[0] = 0x02
        out[1] = 0xA1.toByte()
        out[2] = mfgByte
        out[3] = subcommand.toByte()
        params.copyInto(out, 4)
        auth.copyInto(out, 4 + params.size)
        return out
    }

    /**
     * Builds the 12-byte BLE streaming unlock payload written to F001 on Libre 2 (Gen1).
     */
    fun streamingUnlockPayload(
        uid: ByteArray,
        initialPatchInfo: ByteArray,
        unlockCode: Long,
        unlockCount: Int
    ): ByteArray? {
        if (uid.size < 6 || initialPatchInfo.size < 6) return null

        val time = (unlockCode + unlockCount.toLong()) and 0xFFFFFFFFL
        val b0 = (time and 0xFF).toByte()
        val b1 = ((time ushr 8) and 0xFF).toByte()
        val b2 = ((time ushr 16) and 0xFF).toByte()
        val b3 = ((time ushr 24) and 0xFF).toByte()

        val ad = usefulFunction(uid, 0x1B, ACTIVATION_SECRET)
        val enableSecret = ((unlockCode and 0xFFFFL).toInt() xor u16le(initialPatchInfo, 4)) and 0xFFFF
        val ed = usefulFunction(uid, 0x1E, enableSecret)

        val t11 = (u16le(ed, 0) xor u16leBytes(b2, b3)) and 0xFFFF
        val t12 = u16le(ad, 0)
        val t13 = (u16le(ed, 2) xor u16leBytes(b0, b1)) and 0xFFFF
        val t14 = u16le(ad, 2)

        val t2 = processCrypto(prepareVariables2(uid, t11, t12, t13, t14))

        val t31 = crc16(
            byteArrayOf(
                0xC1.toByte(), 0xC4.toByte(), 0xC3.toByte(), 0xC0.toByte(),
                0xD4.toByte(), 0xE1.toByte(), 0xE7.toByte(), 0xBA.toByte(),
                (t2[0] and 0xFF).toByte(), ((t2[0] ushr 8) and 0xFF).toByte()
            )
        )
        val t32 = crc16(
            byteArrayOf(
                (t2[1] and 0xFF).toByte(), ((t2[1] ushr 8) and 0xFF).toByte(),
                (t2[2] and 0xFF).toByte(), ((t2[2] ushr 8) and 0xFF).toByte(),
                (t2[3] and 0xFF).toByte(), ((t2[3] ushr 8) and 0xFF).toByte()
            )
        )
        val t33 = crc16(byteArrayOf(ad[0], ad[1], ad[2], ad[3], ed[0], ed[1]))
        val t34 = crc16(byteArrayOf(ed[2], ed[3], b0, b1, b2, b3))

        val t4 = processCrypto(prepareVariables2(uid, t31, t32, t33, t34))

        return byteArrayOf(
            b0, b1, b2, b3,
            (t4[0] and 0xFF).toByte(), ((t4[0] ushr 8) and 0xFF).toByte(),
            (t4[1] and 0xFF).toByte(), ((t4[1] ushr 8) and 0xFF).toByte(),
            (t4[2] and 0xFF).toByte(), ((t4[2] ushr 8) and 0xFF).toByte(),
            (t4[3] and 0xFF).toByte(), ((t4[3] ushr 8) and 0xFF).toByte()
        )
    }

    /**
     * Decrypts a 46-byte Libre 2 (Gen1) BLE packet from F002 into 44 plain bytes
     * (42-byte glucose payload + 2-byte CRC16) and verifies the CRC16.
     */
    fun decryptBle(uid: ByteArray, encrypted46: ByteArray): ByteArray? {
        if (uid.size < 6 || encrypted46.size < 46) return null

        val keystream = bleKeystream(uid, encrypted46[0], encrypted46[1])
        val plain = ByteArray(44)
        for (i in 0 until 44) {
            plain[i] = ((encrypted46[i + 2].toInt() and 0xFF) xor (keystream[i].toInt() and 0xFF)).toByte()
        }

        val storedCrc = u16le(plain, 42)
        val computedCrc = crc16(plain.copyOfRange(0, 42))
        if (storedCrc != computedCrc) return null
        return plain
    }

    internal fun bleKeystream(uid: ByteArray, seq0: Byte, seq1: Byte): ByteArray {
        val d = usefulFunction(uid, 0x1B, ACTIVATION_SECRET)
        val x = ((u16le(d, 0) xor u16le(d, 2)) or 0x63) and 0xFFFF
        val y = (u16leBytes(seq0, seq1) xor 0x63) and 0xFFFF

        val key = ByteArray(64)
        var state = processCrypto(prepareVariables(uid, x, y))
        var pos = 0
        repeat(8) {
            for (word in state) {
                key[pos++] = (word and 0xFF).toByte()
                key[pos++] = ((word ushr 8) and 0xFF).toByte()
            }
            state = processCrypto(state)
        }
        return key
    }

    /**
     * Decrypts 43 blocks (344 bytes) of Libre 2 (Gen1) FRAM.
     */
    fun decryptFram(uid: ByteArray, patchInfo: ByteArray, encryptedFram: ByteArray): ByteArray? {
        if (uid.size < 6 || patchInfo.size < 6 || encryptedFram.size < 344) return null
        val y = (u16le(patchInfo, 4) xor 0x44) and 0xFFFF
        val result = ByteArray(344)
        for (block in 0 until 43) {
            val blockKey = processCrypto(prepareVariables(uid, block, y))
            val base = block * 8
            for (w in 0 until 4) {
                val word = blockKey[w]
                result[base + w * 2] =
                    ((encryptedFram[base + w * 2].toInt() and 0xFF) xor (word and 0xFF)).toByte()
                result[base + w * 2 + 1] =
                    ((encryptedFram[base + w * 2 + 1].toInt() and 0xFF) xor ((word ushr 8) and 0xFF)).toByte()
            }
        }
        return result
    }

    /**
     * Libre 2 (Gen1) CRC16: ISO/IEC 13239 (poly 0x8408, init 0xFFFF) with
     * bit-reversed 16-bit output (no odd-length zero padding).
     */
    fun crc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = (crc ushr 1) xor (if ((crc and 1) != 0) 0x8408 else 0)
            }
        }
        var reflected = 0
        for (bit in 0 until 16) {
            reflected = ((reflected shl 1) or (crc and 1)) and 0xFFFF
            crc = crc ushr 1
        }
        return reflected
    }

    private fun u16le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u16leBytes(low: Byte, high: Byte): Int =
        (low.toInt() and 0xFF) or ((high.toInt() and 0xFF) shl 8)
}
