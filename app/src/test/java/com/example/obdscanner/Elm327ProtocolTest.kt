package com.example.obdscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327ProtocolTest {
    @Test
    fun decodesStandardLivePids() {
        assertEquals(1726.0, Elm327Protocol.decodePid("41 0C 1A F8", 0x0C)!!.value, 0.0)
        assertEquals(40.0, Elm327Protocol.decodePid("410D28", 0x0D)!!.value, 0.0)
        // PID 05 uses A - 40; 0x53 (83) therefore represents 43 °C.
        assertEquals(43.0, Elm327Protocol.decodePid("410553", 0x05)!!.value, 0.0)
    }

    @Test
    fun decodesSupportedPidBitmap() {
        val supported = Elm327Protocol.supportedPids("41 00 BE 3E B8 13")
        assertTrue(1 in supported)
        assertTrue(3 in supported)
        assertTrue(4 in supported)
    }

    @Test
    fun decodesSupportedPidBitmapRanges() {
        val supported = Elm327Protocol.supportedPids("41 20 80 00 00 01", 0x20)
        assertTrue(0x21 in supported)
        assertTrue(0x40 in supported)
    }

    @Test
    fun decodesCommonPidScaling() {
        assertEquals(5.0, Elm327Protocol.decodePid("41 10 01 F4", 0x10)!!.value, 0.0)
        assertEquals(300.0, Elm327Protocol.decodePid("41 0A 64", 0x0A)!!.value, 0.0)
        assertEquals(1.0, Elm327Protocol.decodePid("41 42 03 E8", 0x42)!!.value, 0.0)
        assertEquals(60.0, Elm327Protocol.decodePid("41 3C 03 E8", 0x3C)!!.value, 0.0)
        assertEquals(50.19607843137255, Elm327Protocol.decodePid("41 52 80", 0x52)!!.value, 0.0001)
        assertEquals(100.0, Elm327Protocol.decodePid("41 43 00 FF", 0x43)!!.value, 0.0)
        assertEquals(100.0, Elm327Protocol.decodePid("41 50 0A", 0x50)!!.value, 0.0)
    }

    @Test
    fun decodesStoredPendingAndPermanentTroubleCodes() {
        assertEquals(listOf("P0133"), Elm327Protocol.decodeTroubleCodes("43 01 33 00 00"))
        assertEquals(listOf("P0133"), Elm327Protocol.decodeTroubleCodes("47 01 33 00 00", 0x47))
        assertEquals(listOf("P0133"), Elm327Protocol.decodeTroubleCodes("4A 01 33 00 00", 0x4A))
    }

    @Test
    fun rejectsMismatchedAndMalformedPidResponses() {
        assertEquals(null, Elm327Protocol.decodePid("410D28", 0x0C))
        assertEquals(null, Elm327Protocol.decodePid("NO DATA", 0x0C))
        assertTrue(Elm327Protocol.supportedPids("NO DATA").isEmpty())
    }

    @Test
    fun decodesReadinessAndSegmentedVin() {
        val readiness = Elm327Protocol.decodeReadiness("41 01 81 07 65 00")!!
        assertTrue(readiness.milOn)
        assertEquals(1, readiness.storedDtcCount)
        val vin = Elm327Protocol.decodeVin(
            "49 02 01 31 48 47 43 4D 38 32\n49 02 02 36 33 33 41 30 30 34\n49 02 03 33 35 32"
        )
        assertEquals("1HGCM82633A004352", vin)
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
