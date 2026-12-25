package com.novainc.agt.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/**
 * The bootstrap merge against the catalog: a BusyBox applet
 * symlink in the staging tree must never clobber a real
 * catalog binary the dpkg database owns (GNU tar, gzip, grep,
 * sed, coreutils, each Replaces: busybox), while a fresh
 * prefix with no dpkg database takes every applet link, and
 * unowned bootstrap files still update on upgrade. The merge
 * under test is the production one; only the link and chmod
 * seams are swapped for JVM equivalents off device.
 */
class NativeLinuxMergeTest {

    private val roots = mutableListOf<File>()

    private fun tempRoot(): File {
        val dir = Files.createTempDirectory("agt-bootstrap-merge").toFile()
        roots += dir
        return dir
    }

    private fun write(root: File, rel: String, text: String): File {
        val file = File(root, rel)
        file.parentFile?.mkdirs()
        file.writeText(text)
        return file
    }

    private fun link(root: File, rel: String, target: String) {
        val file = File(root, rel)
        file.parentFile?.mkdirs()
        Files.createSymbolicLink(file.toPath(), Paths.get(target))
    }

    /** A staging tree shaped like the shipped bootstrap: real
     * busybox and bash, applet symlinks for the tool names a
     * catalog package may have replaced, one unowned config. */
    private fun staging(root: File): File {
        val staging = File(root, "staging")
        write(staging, "bin/busybox", "BUSYBOX\n")
        write(staging, "bin/bash", "BASH-NEW\n")
        write(staging, "libexec/rmt", "RMT-APPLET-ERA\n")
        write(staging, "etc/profile", "PROFILE-NEW\n")
        for (applet in listOf(
            "tar", "gzip", "grep", "sed", "ls", "cat", "cp", "mv",
            "awk", "half"
        )) {
            link(staging, "bin/$applet", "busybox")
        }
        return staging
    }

    private fun merge(staging: File, prefix: File) {
        NativeLinux.mergeBootstrapIntoPrefix(
            staging, prefix,
            createLink = { target, file ->
                Files.createSymbolicLink(file.toPath(), Paths.get(target))
            },
            makeExecutable = { }
        )
    }

    private fun stanza(name: String, status: String): String =
        "Package: $name\nVersion: 1.0\nStatus: $status\n"

    @Test
    fun freshPrefixTakesEveryBusyBoxAppletLink() {
        val root = tempRoot()
        try {
            val prefix = File(root, "usr")
            merge(staging(root), prefix)
            for (applet in listOf("tar", "gzip", "grep", "sed", "ls", "cat", "cp")) {
                val file = File(prefix, "bin/$applet")
                assertTrue(
                    "fresh bin/$applet is a busybox link",
                    Files.isSymbolicLink(file.toPath()) &&
                        Files.readSymbolicLink(file.toPath()).toString() == "busybox"
                )
            }
            assertEquals("BASH-NEW\n", File(prefix, "bin/bash").readText())
            assertEquals("BUSYBOX\n", File(prefix, "bin/busybox").readText())
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun upgradeNeverClobbersDpkgOwnedCatalogBinaries() {
        val root = tempRoot()
        try {
            val prefix = File(root, "usr")
            // The installed catalog: real GNU binaries standing
            // where the bootstrap carries applet symlinks.
            val gnu = listOf("tar", "gzip", "grep", "sed", "ls", "cat", "cp")
            for (name in gnu) write(prefix, "bin/$name", "GNU-$name\n")
            write(prefix, "libexec/rmt", "GNU-rmt\n")
            write(prefix, "bin/half", "HALF-CONFIGURED\n")
            write(prefix, "bin/bash", "BASH-OLD\n")
            write(prefix, "etc/profile", "PROFILE-OLD\n")
            // The dpkg database, in every list shape the two
            // writers produce: pkg relative, real dpkg rooted,
            // ./ rooted and usr/ rooted. coreutils also owns
            // bin/mv, whose file is missing from disk. oldtool
            // was removed and owns nothing any more. halftool
            // stands half configured after an interrupted
            // transaction and still owns its file.
            val dpkg = File(prefix, "var/lib/dpkg")
            write(
                dpkg, "status",
                stanza("tar", "install ok installed") + "\n" +
                    stanza("gzip", "install ok installed") + "\n" +
                    stanza("grep", "install ok installed") + "\n" +
                    stanza("sed", "install ok installed") + "\n" +
                    stanza("coreutils", "install ok installed") + "\n" +
                    stanza("halftool", "install ok half-configured") + "\n" +
                    stanza("oldtool", "deinstall ok config-files")
            )
            write(dpkg, "info/tar.list", "bin/tar\nlibexec/rmt\n")
            write(dpkg, "info/gzip.list", "/bin/gzip\n")
            write(dpkg, "info/grep.list", "./bin/grep\n")
            write(dpkg, "info/sed.list", "usr/bin/sed\n")
            write(
                dpkg, "info/coreutils.list",
                "bin/\nbin/ls\nbin/cat\nbin/cp\nbin/mv\n"
            )
            write(dpkg, "info/halftool.list", "bin/half\n")
            write(dpkg, "info/oldtool.list", "bin/awk\n")
            val statusBefore = File(dpkg, "status").readText()

            merge(staging(root), prefix)

            for (name in gnu) {
                val file = File(prefix, "bin/$name")
                assertFalse(
                    "bin/$name must not become a busybox link",
                    Files.isSymbolicLink(file.toPath())
                )
                assertEquals("GNU-$name\n", file.readText())
            }
            assertEquals("GNU-rmt\n", File(prefix, "libexec/rmt").readText())
            assertEquals(
                "HALF-CONFIGURED\n", File(prefix, "bin/half").readText()
            )
            // Owned but missing: the bootstrap must not
            // impersonate the catalog package with an applet
            // link while dpkg records coreutils installed.
            assertFalse(
                "missing owned bin/mv stays missing for pkg to heal",
                File(prefix, "bin/mv").exists() ||
                    Files.isSymbolicLink(File(prefix, "bin/mv").toPath())
            )
            // Removed package: its old path is unowned again,
            // so the applet link lands.
            val awk = File(prefix, "bin/awk")
            assertTrue(
                "bin/awk applet link lands after removal",
                Files.isSymbolicLink(awk.toPath()) &&
                    Files.readSymbolicLink(awk.toPath()).toString() == "busybox"
            )
            // Unowned bootstrap files still update on upgrade,
            // and the dpkg database itself is untouched.
            assertEquals("BASH-NEW\n", File(prefix, "bin/bash").readText())
            assertEquals("PROFILE-NEW\n", File(prefix, "etc/profile").readText())
            assertEquals("BUSYBOX\n", File(prefix, "bin/busybox").readText())
            assertEquals(statusBefore, File(dpkg, "status").readText())
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun dpkgOwnedPathsReadsOnlyLivePackages() {
        val root = tempRoot()
        try {
            val prefix = File(root, "usr")
            assertTrue(NativeLinux.dpkgOwnedPaths(prefix).isEmpty())
            val dpkg = File(prefix, "var/lib/dpkg")
            write(
                dpkg, "status",
                stanza("tar", "install ok installed") + "\n" +
                    stanza("gone", "purge ok not-installed")
            )
            write(dpkg, "info/tar.list", "bin/tar\n")
            write(dpkg, "info/gone.list", "bin/gone\n")
            assertEquals(
                setOf("bin/tar"), NativeLinux.dpkgOwnedPaths(prefix)
            )
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }

    /** Armv7 pack shape from the Infinix 1.7.43 failure:
     * compat directory symlinks lib/apt, lib/python3.12
     * and lib/node_modules point into usr/lib, and the
     * real tree carries .agt-real helpers under
     * usr/lib/apt. The old merge walked through the
     * links, tried to write lib/apt/.agt-real through a
     * dangling symlink before usr/lib/apt merged, and
     * died ENOENT at 92 percent every retry. */
    private fun armv7Staging(root: File): File {
        val staging = File(root, "staging")
        write(staging, "bin/bash", "SHIM\n")
        write(staging, "lib/ld-musl-armhf.so.1", "LOADER\n")
        write(
            staging,
            "usr/lib/apt/.agt-real/apt-extracttemplates",
            "REAL-EXTRACT\n"
        )
        write(
            staging, "usr/lib/apt/apt-extracttemplates",
            "SHIM-EXTRACT\n"
        )
        write(
            staging, "usr/lib/apt/methods/https", "SHIM-HTTPS\n"
        )
        write(
            staging,
            "usr/lib/apt/methods/.agt-real/https", "REAL-HTTPS\n"
        )
        write(staging, "usr/lib/python3.12/__init__.py", "PY\n")
        write(
            staging,
            "usr/lib/node_modules/npm/bin/npm-cli.js", "NPM\n"
        )
        write(
            staging,
            "usr/libexec/git-core/git-remote-https", "SHIM-GIT\n"
        )
        link(
            staging,
            "usr/libexec/git-core/.agt-real/git-remote-https",
            "../../libexec/git-core/git-remote-https"
        )
        link(staging, "lib/apt", "../usr/lib/apt")
        link(staging, "lib/python3.12", "../usr/lib/python3.12")
        link(staging, "lib/node_modules", "../usr/lib/node_modules")
        return staging
    }

    @Test
    fun armv7CompatDirLinksMergeOnceUnderRealPaths() {
        val root = tempRoot()
        try {
            val staging = armv7Staging(root)
            // The walk itself must never descend a
            // symlinked directory.
            val walked = NativeLinux.bootstrapTreeEntries(staging)
                .map { it.relativeTo(staging).path }
            assertFalse(walked.any { it.startsWith("lib/apt/") })
            assertFalse(
                walked.any { it.startsWith("lib/python3.12/") }
            )
            assertFalse(
                walked.any { it.startsWith("lib/node_modules/") }
            )
            assertTrue(walked.contains("lib/apt"))
            val prefix = File(root, "usr")
            merge(staging, prefix)
            assertEquals(
                "REAL-EXTRACT\n",
                File(
                    prefix,
                    "usr/lib/apt/.agt-real/apt-extracttemplates"
                ).readText()
            )
            assertEquals(
                "SHIM-EXTRACT\n",
                File(prefix, "usr/lib/apt/apt-extracttemplates")
                    .readText()
            )
            assertEquals(
                "REAL-HTTPS\n",
                File(prefix, "usr/lib/apt/methods/.agt-real/https")
                    .readText()
            )
            assertEquals(
                "PY\n",
                File(prefix, "usr/lib/python3.12/__init__.py")
                    .readText()
            )
            assertEquals(
                "NPM\n",
                File(
                    prefix,
                    "usr/lib/node_modules/npm/bin/npm-cli.js"
                ).readText()
            )
            // Compat links stand and resolve into the
            // merged real tree.
            for ((linkPath, target) in listOf(
                "lib/apt" to "../usr/lib/apt",
                "lib/python3.12" to "../usr/lib/python3.12",
                "lib/node_modules" to "../usr/lib/node_modules"
            )) {
                val file = File(prefix, linkPath)
                assertTrue(
                    "$linkPath is a compat link",
                    Files.isSymbolicLink(file.toPath()) &&
                        Files.readSymbolicLink(file.toPath())
                            .toString() == target &&
                        file.isDirectory
                )
            }
            // Idempotent: merging again over the finished
            // prefix changes nothing and never throws.
            merge(staging, prefix)
            assertEquals(
                "REAL-EXTRACT\n",
                File(
                    prefix,
                    "usr/lib/apt/.agt-real/apt-extracttemplates"
                ).readText()
            )
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }

    @Test
    fun partialPrefixWithDanglingCompatLinksHeals() {
        val root = tempRoot()
        try {
            val staging = armv7Staging(root)
            val prefix = File(root, "usr")
            // The 92 percent partial shape: compat links
            // landed, usr tree mostly missing, one real
            // file already merged, a stale .agt-new left
            // behind by the failed write.
            link(prefix, "lib/apt", "../usr/lib/apt")
            link(prefix, "lib/python3.12", "../usr/lib/python3.12")
            write(prefix, "bin/bash", "SHIM\n")
            write(
                prefix,
                "usr/lib/apt/.agt-real/apt-helper.agt-new",
                "STALE\n"
            )
            merge(staging, prefix)
            assertEquals(
                "REAL-EXTRACT\n",
                File(
                    prefix,
                    "usr/lib/apt/.agt-real/apt-extracttemplates"
                ).readText()
            )
            assertTrue(File(prefix, "lib/apt").isDirectory)
            assertEquals(
                "PY\n",
                File(prefix, "lib/python3.12/__init__.py")
                    .readText()
            )
            // Repair merge again: still clean.
            merge(staging, prefix)
            assertEquals(
                "NPM\n",
                File(
                    prefix,
                    "lib/node_modules/npm/bin/npm-cli.js"
                ).readText()
            )
        } finally {
            roots.forEach { it.deleteRecursively() }
        }
    }
}
