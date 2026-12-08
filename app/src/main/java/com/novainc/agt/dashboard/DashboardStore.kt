package com.novainc.agt.dashboard

import com.google.gson.Gson
import java.io.File

/**
 * One live dashboard session, as stored: the SHA-256 hex of
 * the session token (never the token), when it was issued
 * and when it ends. A session whose expiry has passed is
 * dead whether or not anything has pruned it yet; the store
 * prunes on read so the file never grows stale rows forever.
 */
data class DashboardSessionRecord(
    val tokenHash: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L
)

/**
 * The dashboard settings record (deploy platform, items 15
 * to 17): the password chain's stored output, the theme
 * choice, and the live sessions. Every field is nullable for
 * the established Gson reason: Gson does not apply Kotlin
 * defaults when it reads a file written before a field
 * existed, so a missing field arrives as null and every read
 * goes through [DashboardSettingsAccess], which supplies the
 * honest default for each one.
 */
data class DashboardSettings(
    // The password chain's output (PasswordChain.Record, in
    // pieces): the Base64 salt, the iteration count the
    // password was set under, and the Base64 final digest.
    // All three null until a password is set, which is the
    // dashboard's locked state: there is no default password
    // and no open mode. The raw password is never here.
    val passwordSalt: String? = null,
    val passwordIterations: Int? = null,
    val passwordHash: String? = null,
    // The theme choice: "dark" (the AGT standard) or "light".
    // Anything else, including null, reads as dark.
    val theme: String? = null,
    // The live sessions, oldest first. Null on files written
    // before sessions existed.
    val sessions: List<DashboardSessionRecord>? = null
)

/** The tolerant reads of [DashboardSettings]: the one place
 * the null discipline lives, the same pattern as
 * DeploymentEngine.storedSlug and EnvProfiles.storedProfiles. */
object DashboardSettingsAccess {
    const val THEME_DARK = "dark"
    const val THEME_LIGHT = "light"

    /** The stored password record, or null when no password
     * has been set (or the stored pieces are incomplete, in
     * which case the dashboard stays locked rather than
     * guessing at a partial record). */
    fun storedPassword(s: DashboardSettings): PasswordChain.Record? {
        val salt = s.passwordSalt?.takeIf { it.isNotEmpty() } ?: return null
        val hash = s.passwordHash?.takeIf { it.isNotEmpty() } ?: return null
        val iterations = s.passwordIterations?.takeIf { it > 0 } ?: return null
        return PasswordChain.Record(salt, iterations, hash)
    }

    /** The theme every page renders under: light only when
     * the record says light, dark otherwise. */
    fun storedTheme(s: DashboardSettings): String =
        if (s.theme == THEME_LIGHT) THEME_LIGHT else THEME_DARK

    /** The stored sessions, empty when the field is absent. */
    fun storedSessions(s: DashboardSettings): List<DashboardSessionRecord> =
        s.sessions ?: emptyList()
}

/**
 * The dashboard's own state file, on the phone, beside the
 * app's other state (files/agt/dashboard.json). Plain JSON
 * through Gson, like every other AGT store. All reads and
 * writes take the one lock, and every change goes through
 * [update], the load-modify-save discipline AgtStore
 * established after its lost-update race: a bare load plus
 * save from two threads could drop a session or a theme
 * change, so no caller does that here either.
 */
class DashboardStore(private val file: File) {

    private val gson = Gson()
    private val lock = Any()

    fun load(): DashboardSettings = synchronized(lock) { loadLocked() }

    private fun loadLocked(): DashboardSettings {
        if (!file.exists()) return DashboardSettings()
        return try {
            gson.fromJson(file.readText(), DashboardSettings::class.java)
                ?: DashboardSettings()
        } catch (e: Exception) {
            // A damaged settings file reads as a fresh one:
            // locked, dark, no sessions. The dashboard fails
            // closed, never open.
            DashboardSettings()
        }
    }

    /** Apply one change atomically and persist it. A
     * transform that returns its input unchanged writes
     * nothing. Returns the settings as persisted. */
    fun update(transform: (DashboardSettings) -> DashboardSettings): DashboardSettings =
        synchronized(lock) {
            val current = loadLocked()
            val updated = transform(current)
            if (updated !== current) {
                file.parentFile?.mkdirs()
                file.writeText(gson.toJson(updated))
            }
            updated
        }

    // ---- the password chain ----

    /** The stored password record, or null while no password
     * is set (the locked state). */
    fun passwordRecord(): PasswordChain.Record? =
        DashboardSettingsAccess.storedPassword(load())

    /** Keep the output of one run of the chain. The raw
     * password never reaches this class: the caller runs
     * PasswordChain.create and hands over only its record. */
    fun setPasswordRecord(record: PasswordChain.Record) {
        update { s ->
            s.copy(
                passwordSalt = record.saltB64,
                passwordIterations = record.iterations,
                passwordHash = record.hashB64
            )
        }
    }

    /** Set the dashboard password: the raw password arrives
     * once, runs through the chain here, and only the
     * chain's output is kept. This is the one entry point
     * the dashboard_password job calls. */
    fun setPassword(rawPassword: String) {
        setPasswordRecord(PasswordChain.create(rawPassword))
    }

    // ---- theme ----

    fun theme(): String = DashboardSettingsAccess.storedTheme(load())

    /** Record a theme choice. Only the two known names land;
     * anything else is refused and the current choice stands. */
    fun setTheme(name: String): Boolean {
        if (name != DashboardSettingsAccess.THEME_DARK &&
            name != DashboardSettingsAccess.THEME_LIGHT
        ) {
            return false
        }
        update { s -> s.copy(theme = name) }
        return true
    }

    // ---- sessions ----

    /** Issue one session: the record of a token hash, its
     * issue time and its expiry. Expired sessions are pruned
     * in the same write, so sign in is also the sweeper. */
    fun addSession(tokenHash: String, createdAt: Long, expiresAt: Long) {
        update { s ->
            val live = DashboardSettingsAccess.storedSessions(s)
                .filter { it.expiresAt > createdAt }
            s.copy(sessions = live + DashboardSessionRecord(tokenHash, createdAt, expiresAt))
        }
    }

    /** The live session for one token hash at [nowMs], or
     * null. Reading prunes the dead: a lookup that finds only
     * expired rows writes the file back without them. */
    fun findSession(tokenHash: String, nowMs: Long): DashboardSessionRecord? {
        val settings = load()
        val sessions = DashboardSettingsAccess.storedSessions(settings)
        val live = sessions.filter { it.expiresAt > nowMs }
        if (live.size != sessions.size) {
            update { s ->
                s.copy(
                    sessions = DashboardSettingsAccess.storedSessions(s)
                        .filter { it.expiresAt > nowMs }
                )
            }
        }
        return live.firstOrNull { it.tokenHash == tokenHash }
    }

    /** Destroy one session (sign out). True when a session
     * was actually removed. */
    fun removeSession(tokenHash: String): Boolean {
        var removed = false
        update { s ->
            val sessions = DashboardSettingsAccess.storedSessions(s)
            val kept = sessions.filter { it.tokenHash != tokenHash }
            removed = kept.size != sessions.size
            if (removed) s.copy(sessions = kept) else s
        }
        return removed
    }
}
