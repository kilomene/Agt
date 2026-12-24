package com.novainc.agt.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Terminal resize wiring at the session seam, the road both
 * surfaces ride: the app console's onSizeChanged and tab
 * switch, and the dashboard page's /api/terminal/resize, both
 * land in ShellSession.resize, which must forward the size,
 * clamped, to the living process (the native pty process
 * forwards it to NativePty.setWindowSize and the kernel
 * TIOCSWINSZ), and must remember it so a keeper restart
 * raises the replacement shell at the same size instead of
 * the 40x120 birth size.
 */
class ShellSessionResizeTest {

    private class FakeProcess : ShellProcess {
        private val sessionReads = PipedInputStream(65_536)
        private val shellWrites = PipedOutputStream(sessionReads)
        private val done = CountDownLatch(1)

        val resizes = CopyOnWriteArrayList<Pair<Int, Int>>()

        override val inputStream: InputStream = sessionReads
        override val outputStream: OutputStream = ByteArrayOutputStream()

        override fun resize(rows: Int, cols: Int) {
            resizes += rows to cols
        }

        override fun waitFor(): Int {
            done.await()
            return 0
        }

        /** The shell exits: its output closes and wait returns,
         * exactly what the keeper watches for. */
        fun die() {
            try { shellWrites.close() } catch (e: Exception) { }
            done.countDown()
        }

        override fun destroy() = die()
    }

    @Test
    fun resizeForwardsClampedToTheLivingProcess() {
        val processes = CopyOnWriteArrayList<FakeProcess>()
        val session = ShellSession {
            FakeProcess().also { processes += it }
        }
        try {
            session.resize(33, 111)
            session.resize(1, 1)
            session.resize(9_999, 9_999)
            assertEquals(
                listOf(33 to 111, 5 to 20, 500 to 1000),
                processes[0].resizes.toList()
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun resizeIsRememberedAcrossAKeeperRestart() {
        val processes = CopyOnWriteArrayList<FakeProcess>()
        val session = ShellSession {
            FakeProcess().also { processes += it }
        }
        try {
            session.resize(44, 132)
            assertEquals(listOf(44 to 132), processes[0].resizes.toList())
            processes[0].die()
            // The keeper backs off a second after a fast death,
            // then raises the replacement and reapplies the size.
            val deadline = System.currentTimeMillis() + 10_000
            while (processes.size < 2 &&
                System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("keeper raised a replacement shell", processes.size >= 2)
            val resizeDeadline = System.currentTimeMillis() + 5_000
            while (processes[1].resizes.isEmpty() &&
                System.currentTimeMillis() < resizeDeadline) {
                Thread.sleep(50)
            }
            assertEquals(listOf(44 to 132), processes[1].resizes.toList())
        } finally {
            session.close()
        }
    }
}
