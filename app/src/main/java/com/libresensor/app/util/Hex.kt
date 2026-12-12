package com.libresensor.app.util

import java.util.Locale

fun ByteArray.toHex(): String = buildString(size * 2) {
    for (b in this@toHex) {
        append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
    }
}

fun ByteArray.toHexAddress(): String = joinToString(":") {
    String.format(Locale.US, "%02X", it.toInt() and 0xFF)
}

fun String.hexToBytes(): ByteArray {
    val clean = replace(":", "").replace(" ", "")
    require(clean.length % 2 == 0) { "Hex string must have an even length" }
    return ByteArray(clean.length / 2) { i ->
        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
}
