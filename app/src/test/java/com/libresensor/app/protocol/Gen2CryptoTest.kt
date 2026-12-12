package com.libresensor.app.protocol

import org.junit.Assert.assertTrue
import org.junit.Test

class Gen2CryptoTest {

    @Test
    fun speckSelfTestMatchesKnownVector() {
        assertTrue(Gen2Crypto.selfTest())
    }
}
