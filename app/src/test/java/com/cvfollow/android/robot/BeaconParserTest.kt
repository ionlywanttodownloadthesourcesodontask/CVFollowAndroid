package com.cvfollow.android.robot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class BeaconParserTest {

    /** Builds a heading packet exactly as link_packet.h / visualizer.py describe it. */
    private fun packet(seq: Int, flags: Int, heading: Double, instant: Double, q: Int, snr: Int, age: Int, cpu: Int): ByteArray {
        val p = ByteBuffer.allocate(4 + 13 + 2).order(ByteOrder.LITTLE_ENDIAN)
        p.put(0xA5.toByte()).put(0x5A.toByte()).put(1).put(13)
        p.putShort(seq.toShort()).put(flags.toByte()).putShort((heading * 100).toInt().toShort())
            .putShort((instant * 100).toInt().toShort()).put(q.toByte()).put(snr.toByte())
            .putShort(age.toShort()).putShort(cpu.toShort())
        val a = p.array()
        val crc = BeaconParser.crc16(a, 2, 17)
        a[17] = (crc and 0xFF).toByte()
        a[18] = (crc shr 8).toByte()
        return a
    }

    @Test
    fun crcMatchesStandardCheckValue() {
        // CRC-16/CCITT-FALSE check value, same algorithm as crc16_ccitt in visualizer.py.
        assertEquals(0x29B1, BeaconParser.crc16("123456789".toByteArray()))
    }

    @Test
    fun decodesAPacket() {
        val flags = BeaconHeading.HAS_FIX or BeaconHeading.NEW or BeaconHeading.LOCKED
        val h = BeaconParser().feed(packet(42, flags, 271.25, 270.5, 204, 18, 35, 812)).single()
        assertEquals(42, h.seq)
        assertEquals(271.25f, h.headingDeg, 1e-3f)
        assertEquals(270.5f, h.instantDeg, 1e-3f)
        assertEquals(0.8f, h.quality, 1e-3f)
        assertEquals(18, h.snrDb)
        assertEquals(35, h.ageMs)
        assertEquals(812, h.computeUs)
        assertTrue(h.hasFix && h.isNew && h.locked && !h.micFault)
    }

    @Test
    fun encoderRoundTripsAndMatchesTheHandBuiltPacket() {
        val h = BeaconHeading(7, BeaconHeading.HAS_FIX or BeaconHeading.LOCKED, 123.45f, 120.5f, 0.8f, 18, 35, 812)
        val bytes = BeaconParser.encode(h)
        assertTrue(bytes.contentEquals(packet(7, 5, 123.45, 120.5, 204, 18, 35, 812)))
        assertEquals(h, BeaconParser().feed(bytes).single())
    }

    @Test
    fun noFixAgeIsNull() {
        assertNull(BeaconParser().feed(packet(1, 0, 0.0, 0.0, 0, 0, 0xFFFF, 0)).single().ageMs)
    }

    @Test
    fun skipsBridgeBytesAndSurvivesSplitsAndCorruption() {
        val p = BeaconParser()
        val good1 = packet(1, 1, 10.0, 10.0, 255, 20, 5, 100)
        val bad = packet(2, 1, 20.0, 20.0, 255, 20, 5, 100).also { it[8] = (it[8] + 1).toByte() } // broken CRC
        val good2 = packet(3, 1, 30.0, 30.0, 255, 20, 5, 100)
        val noise = "OK\r\n".toByteArray() + byteArrayOf(0xA5.toByte(), 0x00) // incl. a false sync start
        val stream = noise + good1 + bad + noise + good2
        // Feed it in awkward chunks.
        val got = ArrayList<BeaconHeading>()
        var i = 0
        while (i < stream.size) {
            val n = minOf(7, stream.size - i)
            got += p.feed(stream.copyOfRange(i, i + n))
            i += n
        }
        assertEquals(listOf(1, 3), got.map { it.seq })
        assertEquals(1L, p.badCrc)
        assertTrue(p.bridgeBytes >= 2L * noise.size)
    }
}
