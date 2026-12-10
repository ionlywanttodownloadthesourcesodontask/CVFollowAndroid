package com.cvfollow.android.robot

/**
 * Heading packets from the RP2040 audio beacon direction finder (same format as the user's
 * visualizer.py / link_packet.h). The Pico is also the USB-UART bridge to the robot base, so
 * the same serial stream carries heading packets (10 Hz) mixed with whatever the base sends.
 *
 *     A5 5A | type 01 | len 13 | seq u16, flags u8, heading u16 (0.01°), instant u16 (0.01°),
 *     quality u8 (/255), snr u8 (dB), age u16 (ms, FFFF = none), compute u16 (µs) | CRC-16
 *
 * Little-endian. CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF) over type, len and payload.
 */
data class BeaconHeading(
    val seq: Int,
    val flags: Int,
    /** Smoothed direction to the sound, degrees 0..360. */
    val headingDeg: Float,
    /** Latest raw measurement, degrees. */
    val instantDeg: Float,
    /** 0..1. */
    val quality: Float,
    val snrDb: Int,
    /** Time since the last fix, ms; null if there has never been one. */
    val ageMs: Int?,
    val computeUs: Int,
) {
    val hasFix get() = flags and HAS_FIX != 0
    val isNew get() = flags and NEW != 0
    val locked get() = flags and LOCKED != 0
    val micFault get() = flags and MIC_FAULT != 0

    companion object {
        const val HAS_FIX = 0x01
        const val NEW = 0x02
        const val LOCKED = 0x04
        const val MIC_FAULT = 0x08
    }
}

/** Pulls CRC-checked heading packets out of a byte stream; everything else counts as bridge bytes. */
class BeaconParser {
    private var buf = ByteArray(1024)
    private var len = 0

    /** Bytes that weren't part of a valid heading packet (e.g. from the robot base). */
    var bridgeBytes = 0L
        private set
    var badCrc = 0L
        private set
    var packets = 0L
        private set

    fun feed(data: ByteArray, count: Int = data.size): List<BeaconHeading> {
        if (len + count > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + count))
        System.arraycopy(data, 0, buf, len, count)
        len += count

        val out = ArrayList<BeaconHeading>()
        while (true) {
            val i = findSync()
            if (i < 0) {
                val keep = if (len > 0 && buf[len - 1] == SYNC0) 1 else 0 // maybe half a sync
                skip(len - keep)
                break
            }
            if (i > 0) skip(i)
            if (len < 4) break
            val type = buf[2].toInt() and 0xFF
            val plen = buf[3].toInt() and 0xFF
            if (type != TYPE_HEADING || plen != HEADING_LEN) { // not a header we know: don't wait for a bogus length
                skip(1)
                continue
            }
            val total = 4 + plen + 2
            if (len < total) break
            val crc = crc16(buf, 2, 4 + plen) // type, len and payload
            val got = u16(4 + plen)
            if (crc == got) {
                out += decode(4)
                packets++
                drop(total)
            } else {
                badCrc++
                skip(1) // not a real packet start
            }
        }
        return out
    }

    private fun findSync(): Int {
        for (i in 0 until len - 1) if (buf[i] == SYNC0 && buf[i + 1] == SYNC1) return i
        return -1
    }

    private fun skip(n: Int) {
        if (n <= 0) return
        bridgeBytes += n
        drop(n)
    }

    private fun drop(n: Int) {
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
    }

    private fun u8(at: Int) = buf[at].toInt() and 0xFF
    private fun u16(at: Int) = u8(at) or (u8(at + 1) shl 8)

    private fun decode(p: Int): BeaconHeading {
        val age = u16(p + 9)
        return BeaconHeading(
            seq = u16(p),
            flags = u8(p + 2),
            headingDeg = u16(p + 3) / 100f,
            instantDeg = u16(p + 5) / 100f,
            quality = u8(p + 7) / 255f,
            snrDb = u8(p + 8),
            ageMs = if (age == 0xFFFF) null else age,
            computeUs = u16(p + 11),
        )
    }

    companion object {
        /** Encodes a heading packet (for tests and the fake robot). */
        fun encode(h: BeaconHeading): ByteArray {
            val a = ByteArray(4 + HEADING_LEN + 2)
            fun put16(at: Int, v: Int) {
                a[at] = (v and 0xFF).toByte()
                a[at + 1] = ((v shr 8) and 0xFF).toByte()
            }
            a[0] = SYNC0
            a[1] = SYNC1
            a[2] = TYPE_HEADING.toByte()
            a[3] = HEADING_LEN.toByte()
            put16(4, h.seq)
            a[6] = h.flags.toByte()
            put16(7, Math.round(h.headingDeg * 100))
            put16(9, Math.round(h.instantDeg * 100))
            a[11] = Math.round(h.quality * 255).toByte()
            a[12] = h.snrDb.toByte()
            put16(13, h.ageMs ?: 0xFFFF)
            put16(15, h.computeUs)
            put16(17, crc16(a, 2, 4 + HEADING_LEN))
            return a
        }

        private const val SYNC0 = 0xA5.toByte()
        private const val SYNC1 = 0x5A.toByte()
        const val TYPE_HEADING = 0x01
        const val HEADING_LEN = 13

        /** CRC-16/CCITT-FALSE over data[from until to]. */
        fun crc16(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
            var crc = 0xFFFF
            for (i in from until to) {
                crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
                repeat(8) {
                    crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
                }
            }
            return crc
        }
    }
}
