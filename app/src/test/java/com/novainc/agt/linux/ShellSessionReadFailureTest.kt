package com.novainc.agt.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Infinix armv7 shape in miniature: the shell starts,
 * then dies by signal on its first external command, so the
 * pty master read fails EIO instead of returning end of
 * stream. The keeper must report that as a shell exit with
 * its signal, never as a start failure, and must still raise
 * the replacement shell. Before this, the transcript said
 * shell could not start read failed EIO and the SIGSYS code
 * was thrown away, which hid the root for a whole round.
 */
class ShellSessionReadFailureTest {

    private class SignalKilledProcess : ShellProcess {
        val destroys = AtomicInteger(0)
        override val inputStream: InputStream = object : InputStream() {
            override fun read(): Int =
                throw IOException("read failed: EIO (Input/output error)")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                throw IOException("read failed: EIO (Input/output error)")
        }
        override val outputStream: OutputStream = ByteArrayOutputStream()
        override fun waitFor(): Int = -31
        override fun destroy() {
            destroys.incrementAndGet()
        }
    }

    private class LivingProcess : ShellProcess {
        private val sessionReads = PipedInputStream(65_536)
        private val shellWrites = PipedOutputStream(sessionReads)
        private val done = CountDownLatch(1)
        override val inputStream: InputStream = sessionReads
        override val outputStream: OutputStream = ByteArrayOutputStream()
        override fun waitFor(): Int {
            done.await()
            return 0
        }
        override fun destroy() {
            try { shellWrites.close() } catch (e: Exception) { }
            done.countDown()
        }
    }

    @Test
    fun readEioAfterSignalDeathReportsExitNotStartFailure() {
        val killed = SignalKilledProcess()
        val processes = CopyOnWriteArrayList<ShellProcess>()
        val session = ShellSession(
            maxFastDeaths = 5,
            backoffBaseMs = 1L
        ) {
            if (processes.isEmpty()) {
                killed.also { processes += it }
            } else {
                LivingProcess().also { processes += it }
            }
        }
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (processes.size < 2 &&
                System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals("keeper raised a replacement shell", 2, processes.size)
            val transcript = session.snapshot()
            assertTrue(
                transcript,
                transcript.contains("this shell exited (code -31, signal 31")
            )
            assertTrue(transcript, transcript.contains("read failed: EIO"))
            assertFalse(
                transcript,
                transcript.contains("shell could not start")
            )
            assertEquals(1, killed.destroys.get())
        } finally {
            session.close()
        }
    }
}
