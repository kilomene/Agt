package com.novainc.agt.dashboard

import com.novainc.agt.linux.ShellProcess
import com.novainc.agt.linux.ShellSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch

/**
 * The live console seam (dashboard web app build): raw
 * input reaches the shell untouched, and the transcript
 * streams back out by offset, with a resync when the
 * offset no longer lines up. The fake process echoes every
 * line it receives, the way a pty echoes typed input, so
 * what sendInput writes is what the transcript gains.
 */
class DashboardTerminalStreamTest {

    private class EchoProcess : ShellProcess {
        private val shellReads = PipedInputStream(8192)
        private val toShell = PipedOutputStream(shellReads)
        private val sessionReads = PipedInputStream(8192)
        private val shellWrites = PipedOutputStream(sessionReads)
        private val done = CountDownLatch(1)

        override val inputStream: InputStream = sessionReads
        override val outputStream: OutputStream = toShell

        private val thread = Thread({
            try {
                val reader = shellReads.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    shellWrites.write((line + "\n").toByteArray(Charsets.UTF_8))
                    shellWrites.flush()
                }
            } catch (e: Exception) {
                // The pipes close with the session.
            } finally {
                done.countDown()
            }
        }, "fake-echo-shell")

        init {
            thread.isDaemon = true
            thread.start()
        }

        override fun waitFor(): Int {
            done.await()
            return 0
        }

        override fun destroy() {
            try { toShell.close() } catch (e: Exception) { }
            try { shellWrites.close() } catch (e: Exception) { }
        }
    }

    private fun terminals(): SessionTerminals =
        SessionTerminals(shellFactory = { ShellSession { EchoProcess() } })

    private fun awaitText(terminals: SessionTerminals, key: String, want: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (terminals.transcriptSince(key, 0).text.contains(want)) return
            Thread.sleep(25)
        }
    }

    @Test
    fun sendInputReachesTheShellAndStreamsBack() {
        val terminals = terminals()
        try {
            assertFalse(terminals.isRunning("s1"))
            val view = terminals.sendInput("s1", "uptime\n")
            assertTrue(view.running)
            assertTrue(terminals.isRunning("s1"))

            awaitText(terminals, "s1", "uptime")
            val chunk = terminals.transcriptSince("s1", 0)
            assertTrue(chunk.running)
            assertFalse(chunk.resync)
            assertTrue(chunk.text.contains("uptime"))
            assertEquals(chunk.text.length, chunk.nextOffset)

            val delta = terminals.transcriptSince("s1", chunk.nextOffset)
            assertEquals("", delta.text)
            assertEquals(chunk.nextOffset, delta.nextOffset)
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun staleOffsetResyncsWithTheWholeTranscript() {
        val terminals = terminals()
        try {
            terminals.sendInput("s1", "ls\n")
            awaitText(terminals, "s1", "ls")
            val chunk = terminals.transcriptSince("s1", 999_999)
            assertTrue(chunk.resync)
            assertTrue(chunk.text.contains("ls"))
            assertEquals(chunk.text.length, chunk.nextOffset)
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun noShellAnswersAnEmptyChunk() {
        val terminals = terminals()
        try {
            val chunk = terminals.transcriptSince("nobody", 0)
            assertFalse(chunk.running)
            assertEquals("", chunk.text)
            assertFalse(chunk.resync)
            val shifted = terminals.transcriptSince("nobody", 12)
            assertTrue(shifted.resync)
        } finally {
            terminals.closeAll()
        }
    }

    @Test
    fun oversizedInputIsRefusedBeforeTheShell() {
        val terminals = terminals()
        try {
            val view = terminals.sendInput(
                "s1", "x".repeat(SessionTerminals.MAX_INPUT_CHARS + 1)
            )
            assertTrue(view.notice?.contains("was not sent") == true)
            // Nothing reached the shell: the transcript
            // stays empty.
            assertEquals("", terminals.transcriptSince("s1", 0).text)
        } finally {
            terminals.closeAll()
        }
    }
}
