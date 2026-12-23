package com.novainc.agt.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections

class BoundedPumpTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class ThrowingStream(private val failure: IOException) : InputStream() {
        private var sent = false
        override fun read(): Int = throw failure
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!sent) {
                sent = true
                val text = "first line\nsecond line\n".toByteArray()
                val n = minOf(len, text.size)
                System.arraycopy(text, 0, b, off, n)
                return n
            }
            throw failure
        }
    }

    @Test
    fun interruptedStreamEndsPumpQuietlyAndKeepsLines() {
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val result = BoundedPump.pumpLines(
            ThrowingStream(InterruptedIOException("stream closed under reader"))
        ) { lines.add(it) }
        assertEquals(listOf("first line", "second line"), lines.toList())
        assertTrue(result.streamFailed)
        assertEquals(2L, result.lines)
    }

    @Test
    fun closedStreamEndsPumpQuietly() {
        val input = PipedInputStream()
        val output = PipedOutputStream(input)
        output.write("hello\n".toByteArray())
        output.flush()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val thread = BoundedPump.guardedThread("test pump") {
            BoundedPump.pumpLines(input) { lines.add(it) }
        }
        Thread.sleep(150)
        input.close()
        output.close()
        thread.join(3_000)
        assertFalse(thread.isAlive)
        assertEquals(listOf("hello"), lines.toList())
    }

    @Test
    fun handlerFailureLosesOnlyThatLine() {
        val lines = mutableListOf<String>()
        val result = BoundedPump.pumpLines(
            ByteArrayInputStream("one\ntwo\nthree\n".toByteArray())
        ) { line ->
            if (line == "two") throw IllegalStateException("handler fault")
            lines.add(line)
        }
        assertEquals(listOf("one", "three"), lines)
        assertEquals(1L, result.handlerFailures)
        assertFalse(result.streamFailed)
    }

    @Test
    fun endlessLineIsCappedAndReaderSurvives() {
        val text = "x".repeat(100_000) + "\nafter\n"
        val lines = mutableListOf<String>()
        val result = BoundedPump.pumpLines(
            ByteArrayInputStream(text.toByteArray()), maxLineChars = 1_000
        ) { lines.add(it) }
        assertEquals(2, lines.size)
        assertEquals(1_000, lines[0].length)
        assertEquals("after", lines[1])
        assertEquals(1L, result.truncatedLines)
    }

    @Test
    fun spanPumpKeepsCarriageAndTailMeaning() {
        val lines = mutableListOf<String>()
        val result = BoundedPump.pumpLines(
            ByteArrayInputStream(
                "one\r\ntwo\rthree\n\r\nlast".toByteArray()
            ),
            maxLineChars = 4
        ) { lines.add(it) }
        assertEquals(
            listOf("one", "twot", "", "last"), lines
        )
        assertEquals(1L, result.truncatedLines)
        assertEquals(4L, result.lines)
    }

    @Test
    fun captureBufferCapsAndCountsDropped() {
        val buffer = BoundedPump.BoundedTextBuffer(capChars = 10)
        buffer.appendLine("12345")
        buffer.appendLine("67890")
        buffer.appendLine("overflow")
        assertTrue(buffer.snapshot().length <= 10)
        assertTrue(buffer.droppedChars() > 0L)
    }

    @Test
    fun guardedThreadSurvivesThrowingBody() {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val thread = BoundedPump.guardedThread(
            "test guarded",
            onFailure = { seen.add(it.message ?: "") }
        ) {
            throw InterruptedIOException("reader died")
        }
        thread.join(3_000)
        assertFalse(thread.isAlive)
        assertEquals(listOf("reader died"), seen.toList())
    }

    @Test
    fun rotatingSinkEnforcesCap() {
        val file = File(tmp.root, "child.log")
        val sink = RotatingLogSink(file, capBytes = 200L)
        repeat(100) { sink.writeLine("line number $it with some words") }
        sink.close()
        assertTrue(sink.rotationCount() > 0L)
        assertTrue(file.length() <= 260L)
        assertTrue(File(tmp.root, "child.log.1").exists())
    }

    @Test
    fun parentParsingAndDescendantsArePureAndExact() {
        assertEquals(42L, ProcessGuard.parseParentPid("99 (cloud flared) S 42 1 2"))
        assertEquals(null, ProcessGuard.parseParentPid("garbage"))
        val parents = mapOf(10L to 1L, 11L to 10L, 12L to 11L, 13L to 10L, 20L to 1L)
        assertEquals(
            setOf(11L, 12L, 13L),
            ProcessGuard.descendantsOf(10L, parents).toSet()
        )
        assertTrue(ProcessGuard.descendantsOf(0L, parents).isEmpty())
    }

    @Test
    fun destroyWithProofEndsRealChildAndProvesIt() {
        val proc = ProcessBuilder("sh", "-c", "sleep 30").start()
        Thread.sleep(150)
        assertTrue(proc.isAlive)
        val proof = ProcessGuard.destroyWithProof(
            proc, graceMs = 2_000L, forcibleWaitMs = 2_000L
        ) { pid ->
            try {
                ProcessBuilder("kill", "-9", pid.toString()).start().waitFor()
            } catch (e: Exception) {
            }
        }
        assertTrue(proof.dead)
        assertFalse(proc.isAlive)
    }

    @Test
    fun destroyedChildStreamCloseSurvivesPump() {
        val proc = ProcessBuilder(
            "sh", "-c", "echo ready; sleep 30"
        ).redirectErrorStream(true).start()
        val lines = Collections.synchronizedList(mutableListOf<String>())
        val thread = BoundedPump.guardedThread("test child pump") {
            BoundedPump.pumpLines(proc.inputStream) { lines.add(it) }
        }
        val deadline = System.currentTimeMillis() + 3_000
        while (lines.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(listOf("ready"), lines.toList())
        val proof = ProcessGuard.destroyWithProof(proc, graceMs = 2_000L) { pid ->
            try {
                ProcessBuilder("kill", "-9", pid.toString()).start().waitFor()
            } catch (e: Exception) {
            }
        }
        thread.join(3_000)
        assertTrue(proof.dead)
        assertFalse(thread.isAlive)
    }
}
