package com.novainc.agt.core

import java.io.File

/**
 * Per-agent filesystem namespace (remediation P0.2): each agent id
 * maps to its own root under files/agt/agents/<sanitized agent>/
 * with home, tmp, downloads and logs subdirectories. Writable state
 * for one agent never lives inside another agent's root. The shared
 * bootstrap prefix and add-on binaries stay shared read-only code;
 * they are not part of a workspace.
 *
 * Pure File logic with no Android dependency, so path resolution,
 * sanitization and separation are unit-testable off-device.
 */
class AgentWorkspace(private val agtRoot: File) {

    /** The directories of one agent's workspace. */
    data class Dirs(
        val root: File,
        val home: File,
        val tmp: File,
        val downloads: File,
        val logs: File
    )

    fun agentsRoot(): File = File(agtRoot, "agents")

    /** The workspace root for one agent, without creating it. */
    fun rootFor(agentId: String): File =
        File(agentsRoot(), sanitizeAgentId(agentId))

    /** The full directory set for one agent. Creates the
     * directories unless [create] is false (tests and pure path
     * comparisons pass false). */
    fun dirsFor(agentId: String, create: Boolean = true): Dirs {
        val root = rootFor(agentId)
        val dirs = Dirs(
            root = root,
            home = File(root, "home"),
            tmp = File(root, "tmp"),
            downloads = File(root, "downloads"),
            logs = File(root, "logs")
        )
        if (create) {
            dirs.home.mkdirs()
            dirs.tmp.mkdirs()
            dirs.downloads.mkdirs()
            dirs.logs.mkdirs()
        }
        return dirs
    }

    companion object {
        /**
         * Fold an agent id into one safe path segment: letters,
         * digits, dash and underscore survive, every other character
         * (separators, dots, whitespace, anything hostile) folds to
         * an underscore, leading dots are stripped, and an empty or
         * all-hostile id falls back to a fixed placeholder. The
         * result can never contain a separator or a dot-dot segment,
         * so it can never escape the agents root.
         */
        fun sanitizeAgentId(agentId: String): String {
            val folded = agentId.map { c ->
                if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_'
            }.joinToString("")
            val cleaned = folded.trim('_', '.').replace("..", "_")
            return cleaned.ifEmpty { "agent" }.take(64)
        }

        /**
         * Resolve a requested working directory inside a workspace
         * root, or return null when it escapes. A relative request
         * is taken relative to the root; an absolute request must
         * already be inside the root. The legacy guest path "/root"
         * names the root itself. Canonical paths are compared, so
         * dot-dot segments and separators cannot sneak past.
         */
        fun resolveInside(root: File, requested: String?): File? {
            val rootCanonical = root.canonicalFile
            if (requested.isNullOrEmpty() || requested == "/root") {
                return rootCanonical
            }
            val candidate = if (File(requested).isAbsolute) {
                File(requested).canonicalFile
            } else {
                File(rootCanonical, requested).canonicalFile
            }
            return if (candidate.path == rootCanonical.path ||
                candidate.path.startsWith(rootCanonical.path + File.separator)
            ) {
                candidate
            } else {
                null
            }
        }
    }
}
