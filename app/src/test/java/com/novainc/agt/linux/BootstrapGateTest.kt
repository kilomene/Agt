package com.novainc.agt.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

class BootstrapGateTest {
    @Test
    fun armv7RequiredPathsNameShellLoaderAndHomeTools() {
        val required = NativeLinux.requiredPathsForAbi("armeabi-v7a")
        assertTrue("bin/bash" in required)
        assertTrue("usr/bin/bash" in required)
        assertTrue("lib/ld-musl-armhf.so.1" in required)
        // Without the faccessat preload road the first
        // external command kills musl bash in PATH lookup,
        // so a pack missing it is not shell ready.
        assertTrue("lib/libagtaccessfix.so" in required)
        assertTrue("bin/pkg" in required)
        assertTrue("tmp" in required)
    }

    @Test
    fun executablePathsCoverUsrBinAndHelpers() {
        assertTrue(NativeLinux.isExecutableBootstrapPath("bin/bash"))
        assertTrue(NativeLinux.isExecutableBootstrapPath("usr/bin/bash"))
        assertTrue(
            NativeLinux.isExecutableBootstrapPath(
                "usr/libexec/git-core/git-remote-https"
            )
        )
        assertTrue(
            NativeLinux.isExecutableBootstrapPath(
                "usr/lib/apt/methods/https"
            )
        )
        assertTrue(!NativeLinux.isExecutableBootstrapPath("etc/profile"))
    }

    private class DeadProcess : ShellProcess {
        override val inputStream: InputStream =
            ByteArrayInputStream(ByteArray(0))
        override val outputStream: OutputStream =
            ByteArrayOutputStream()
        override fun resize(rows: Int, cols: Int) {}
        override fun waitFor(): Int = 127
        override fun destroy() {}
    }

    @Test
    fun shellKeeperStopsAfterBoundedFastFailures() {
        val starts = AtomicInteger(0)
        val session = ShellSession(
            starter = {
                starts.incrementAndGet()
                DeadProcess()
            },
            maxFastDeaths = 3,
            backoffBaseMs = 1L
        )
        val deadline = System.currentTimeMillis() + 5_000
        while (!session.isFailed() &&
            System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        try {
            assertTrue(session.isFailed())
            assertEquals(3, starts.get())
            assertTrue(
                session.snapshot().contains("No restart loop")
            )
            assertTrue(
                session.snapshot().contains("Repair Linux")
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun shellStarterFailureNamesMissingPathAndStops() {
        val starts = AtomicInteger(0)
        val session = ShellSession(
            starter = {
                starts.incrementAndGet()
                throw IllegalStateException(
                    "Linux shell not ready, missing " +
                        "/data/data/com.novainc.agt/files/usr/bin/bash"
                )
            },
            maxFastDeaths = 2,
            backoffBaseMs = 1L
        )
        val deadline = System.currentTimeMillis() + 5_000
        while (!session.isFailed() &&
            System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        try {
            assertTrue(session.isFailed())
            assertEquals(2, starts.get())
            assertTrue(
                session.snapshot().contains("files/usr/bin/bash")
            )
        } finally {
            session.close()
        }
    }
}
