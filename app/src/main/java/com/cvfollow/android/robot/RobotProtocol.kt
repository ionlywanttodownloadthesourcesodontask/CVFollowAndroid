package com.cvfollow.android.robot

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The robot base's UART command frame (same as the PC test script test_drive.py):
 *
 *     [0xAA][v: float32 LE][w: float32 LE][CRC8/SMBUS over the first 9 bytes]
 *
 * v = forward speed in m/s, w = turn rate in rad/s. The firmware stops the motors if no valid
 * frame arrives for 250 ms, so frames must be streamed continuously, including zeros.
 */
object RobotProtocol {
    const val START_BYTE: Byte = 0xAA.toByte()
    const val FRAME_SIZE = 10
    const val DEFAULT_BAUD = 115_200
    const val SEND_RATE_HZ = 20.0
    const val FIRMWARE_WATCHDOG_MS = 250

    /** CRC-8/SMBUS: polynomial 0x07, initial value 0, no reflection, no final XOR. */
    fun crc8(data: ByteArray, length: Int = data.size): Int {
        var c = 0
        for (i in 0 until length) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) {
                c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
            }
        }
        return c
    }

    fun encode(v: Float, w: Float): ByteArray {
        val b = ByteBuffer.allocate(FRAME_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        b.put(START_BYTE).putFloat(v).putFloat(w)
        val frame = b.array()
        frame[9] = crc8(frame, 9).toByte()
        return frame
    }

    fun toHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
