package com.cvfollow.android.robot

import org.junit.Assert.assertEquals
import org.junit.Test

class RobotProtocolTest {

    @Test
    fun matchesPcScriptSelfTest() {
        // test_drive.py: assert frame(0.3, 0.5).hex() == "aa9a99993e0000003ffd"
        assertEquals("aa9a99993e0000003ffd", RobotProtocol.toHex(RobotProtocol.encode(0.3f, 0.5f)))
    }

    @Test
    fun stopFrame() {
        val f = RobotProtocol.encode(0f, 0f)
        assertEquals(10, f.size)
        assertEquals(0xAA.toByte(), f[0])
        assertEquals(RobotProtocol.crc8(f, 9), f[9].toInt() and 0xFF)
    }

    @Test
    fun negativeSpeedsAreLittleEndianFloats() {
        val f = RobotProtocol.encode(-0.1f, -1.5f)
        val buf = java.nio.ByteBuffer.wrap(f, 1, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(-0.1f, buf.float, 0f)
        assertEquals(-1.5f, buf.float, 0f)
        assertEquals(RobotProtocol.crc8(f, 9), f[9].toInt() and 0xFF)
    }

    @Test
    fun crc8SmbusCheckValue() {
        // Standard CRC-8/SMBUS check value for the ASCII string "123456789".
        assertEquals(0xF4, RobotProtocol.crc8("123456789".toByteArray()))
    }
}
