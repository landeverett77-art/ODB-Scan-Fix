package com.example.obdscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327ProtocolTest {
    @Test
    fun decodesStandardLivePids() {
        assertEquals(1726.0, Elm327Protocol.decodePid("41 0C 1A F8", 0x0C)!!.value, 0.0)
        assertEquals(40.0, Elm327Protocol.decodePid("410D28", 0x0D)!!.value, 0.0)
        assertEquals(43.0, Elm327Protocol.decodePid("41057B", 0x05)!!.value, 0.0)
    }

    @Test
    fun decodesSupportedPidBitmap() {
        val supported = Elm327Protocol.supportedPids("41 00 BE 3E B8 13")
        assertTrue(1 in supported)
        assertTrue(3 in supported)
        assertTrue(4 in supported)
    }

    @Test
    fun decodesTroubleCodeAndIgnoresPadding() {
        assertEquals(listOf("P0133"), Elm327Protocol.decodeTroubleCodes("43 01 33 00 00"))
    }

    @Test
    fun rejectsMismatchedAndMalformedPidResponses() {
        assertEquals(null, Elm327Protocol.decodePid("410D28", 0x0C))
        assertEquals(null, Elm327Protocol.decodePid("NO DATA", 0x0C))
        assertTrue(Elm327Protocol.supportedPids("NO DATA").isEmpty())
    }

    @Test
    fun validatesMode04PositiveAndNegativeResponses() {
        assertTrue(Elm327Protocol.isClearCodesAccepted("44"))
        assertTrue(!Elm327Protocol.isClearCodesAccepted("7F 04 12"))
        assertEquals(0x12, Elm327Protocol.negativeResponseCode("7F 04 12", 0x04))
        assertEquals(null, Elm327Protocol.negativeResponseCode("44", 0x04))
    }

    @Test
    fun stripsSearchingAndCommandEcho() {
        assertEquals("410D28", Elm327Protocol.compactHex("010D\rSEARCHING...\r41 0D 28\r>", "010D"))
    }
}
