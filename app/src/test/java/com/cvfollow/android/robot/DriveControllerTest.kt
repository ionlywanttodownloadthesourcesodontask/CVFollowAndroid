package com.cvfollow.android.robot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveControllerTest {

    /** Records every frame with the time it was written. */
    private class RecordingLink : RobotLink {
        override val name = "recording"
        val frames = mutableListOf<Pair<Long, ByteArray>>()
        var closed = false

        @Synchronized
        override fun write(data: ByteArray) {
            frames += System.nanoTime() to data.copyOf()
        }

        override fun close() {
            closed = true
        }

        @Synchronized
        fun snapshot() = frames.toList()
    }

    @Test
    fun streamsAtTwentyHertzIncludingZeros() {
        val link = RecordingLink()
        val c = DriveController(link)
        c.start()
        Thread.sleep(1_050)
        val frames = link.snapshot()
        c.close()

        // ~21 frames in 1.05 s at 20 Hz (first one at t=0); allow for test-machine jitter.
        assertTrue("got ${frames.size} frames", frames.size in 18..23)
        // Never a gap anywhere near the firmware's 250 ms watchdog.
        val maxGapMs = frames.zipWithNext { a, b -> (b.first - a.first) / 1e6 }.maxOrNull() ?: 0.0
        assertTrue("max gap $maxGapMs ms", maxGapMs < 150)
        // With no command set, every frame is a stop frame.
        frames.forEach { assertArrayEquals(RobotProtocol.encode(0f, 0f), it.second) }
    }

    @Test
    fun sendsCurrentCommandThenStopsOnClose() {
        val link = RecordingLink()
        val c = DriveController(link)
        c.start()
        c.setCommand(0.1f, -0.5f)
        Thread.sleep(200)
        c.close()
        val frames = link.snapshot()

        assertTrue(frames.any { it.second.contentEquals(RobotProtocol.encode(0.1f, -0.5f)) })
        // The last five frames are the explicit stop frames, and the link gets closed.
        frames.takeLast(5).forEach { assertArrayEquals(RobotProtocol.encode(0f, 0f), it.second) }
        assertTrue(link.closed)
    }

    @Test
    fun staleCommandBecomesStopWhenTimeoutSet() {
        val link = RecordingLink()
        val c = DriveController(link, commandTimeoutMs = 200)
        c.start()
        c.setCommand(0.2f, 0f)
        Thread.sleep(100)
        val early = link.snapshot().last().second
        Thread.sleep(300) // no new command for 400 ms > 200 ms timeout
        val late = link.snapshot().last().second
        val stats = c.stats.value
        c.close()
        assertArrayEquals(RobotProtocol.encode(0.2f, 0f), early)
        assertArrayEquals(RobotProtocol.encode(0f, 0f), late)
        assertTrue(stats.commandTimedOut)
    }

    @Test
    fun withoutTimeoutCommandIsHeld() {
        val link = RecordingLink()
        val c = DriveController(link)
        c.start()
        c.setCommand(0.2f, 0f)
        Thread.sleep(400)
        val last = link.snapshot().last().second
        c.close()
        assertArrayEquals(RobotProtocol.encode(0.2f, 0f), last)
    }

    @Test
    fun keepsSendingWhenWritesFail() {
        var attempts = 0
        val flaky = object : RobotLink {
            override val name = "flaky"
            override fun write(data: ByteArray) {
                attempts++
                throw java.io.IOException("unplugged")
            }
            override fun close() = Unit
        }
        val c = DriveController(flaky)
        c.start()
        Thread.sleep(300)
        val stats = c.stats.value
        c.close()
        assertTrue("attempts $attempts", attempts >= 4)
        assertEquals("unplugged", stats.lastError)
        assertEquals(0L, stats.framesSent)
    }
}
