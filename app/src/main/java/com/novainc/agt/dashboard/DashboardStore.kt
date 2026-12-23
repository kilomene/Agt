package com.novainc.agt.dashboard

import com.google.gson.Gson
import java.io.File
import java.security.SecureRandom

/**
 * One live dashboard session, as stored: the SHA-256 hex of
 * the session token (never the token), when it was issued
 * and when it ends, and the SHA-256 hex of the session's
 * CSRF token (never that token either), minted with the
 * session at sign in. The CSRF hash is empty on records
 * written before the field existed; such a session cannot
 * present a matching token, so its state changing posts
 * are refused until it signs in again. A session whose
 * expiry has passed is dead whether or not anything has
 * pruned it yet; the store prunes on read so the file never
 * grows stale rows forever.
 */
data class DashboardSessionRecord(
    val tokenHash: String = "",
    val createdAt: Long = 0L,
    val expiresAt: Long = 0L,
    val csrfHash: String = ""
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
    val sessions: List<DashboardSessionRecord>? = null,
    // The most recent completed update all run (dashboard
    // redesign, sections build): when it started, when it
    // finished, and its per item outcomes, in the walk's own
    // vocabulary. All null until a run has completed through
    // the dashboard; the update_all job does not write here,
    // its results ride its job results as before.
    val updateRunStartedAt: Long? = null,
    val updateRunFinishedAt: Long? = null,
    val updateRunItems: List<StoredUpdateItem>? = null,
    // The dashboard's layout choice (dashboard redesign,
    // settings build): "sidebar" or "topbar". Null on files
    // written before the choice existed, which reads as the
    // sidebar, the layout the dashboard shipped with.
    val layout: String? = null,
    // The Overview's chosen metric cards (settings build):
    // the card keys the owner left switched on. Null means
    // no choice was ever saved, which reads as every card.
    val overviewWidgets: List<String>? = null,
    // The sign in page proofs (dashboard web app build):
    // the hashes of the anonymous double submit tokens the
    // sign in page has minted and not yet consumed, each
    // with its expiry. Before this build the proof lived
    // only in the comparison of a cookie against a form
    // field, and the token itself was minted fresh on every
    // serve with nothing recorded anywhere, so a proof pair
    // split by an app death (the page served by one process,
    // the post answered by its replacement) could never be
    // judged against anything durable. Recording the hash
    // here, in the same file as the sessions, makes a minted
    // proof survive an app restart exactly the way a session
    // does: the restarted server can still tell a proof it
    // issued from one it did not. Only hashes are stored,
    // never a token. Null on files written before the field
    // existed, which reads as no proofs outstanding.
    val anonProofs: List<DashboardAnonProof>? = null,
    // The first run setup code (dashboard setup build): the
    // one code the app holds while no password is set. The
    // phone's own Settings screen shows it and the owner
    // types it into the website's setup page once to set
    // the first password there. Null until the first read
    // generates it, and null again the moment any password
    // is set: setting a password wipes it in the same write,
    // whichever path set the password. It is a secret of the
    // same order as the password record beside it: it is
    // never logged, never carried by telemetry and never
    // returned by a job; the only place it is ever shown is
    // the phone's own screen.
    val setupCode: String? = null
)

/** One outstanding sign in page proof, as stored: the
 * SHA-256 hex of the anonymous token (never the token) and
 * the moment it stops being accepted. */
data class DashboardAnonProof(
    val tokenHash: String = "",
    val expiresAt: Long = 0L
)

/** One item of a stored update run. Nullable fields for the
 * Gson reason, read through DashboardSettingsAccess. */
data class StoredUpdateItem(
    val type: String? = null,
    val name: String? = null,
    val outcome: String? = null,
    val reason: String? = null,
    val detail: String? = null
)

/** The tolerant reads of [DashboardSettings]: the one place
 * the null discipline lives, the same pattern as
 * DeploymentEngine.storedSlug and EnvProfiles.storedProfiles. */
object DashboardSettingsAccess {
    const val THEME_DARK = "dark"
    const val THEME_LIGHT = "light"

    /** The OLED theme (settings build): true black behind
     * the same gold dress, for screens that light pixel by
     * pixel. */
    const val THEME_OLED = "oled"

    /** The midnight theme (settings build): a deep blue
     * black dark theme in the same dress. */
    const val THEME_MIDNIGHT = "midnight"

    /** Every color theme name the dashboard knows. */
    val THEMES = setOf(THEME_DARK, THEME_LIGHT, THEME_OLED, THEME_MIDNIGHT)

    const val LAYOUT_SIDEBAR = "sidebar"
    const val LAYOUT_TOPBAR = "topbar"

    /** The Overview metric card keys a widget choice may
     * name, in the order the Overview renders them. */
    val WIDGET_KEYS = listOf(
        "cpu", "temperature", "network", "battery", "memory", "storage"
    )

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
        if (s.theme != null && s.theme in THEMES) s.theme else THEME_DARK

    /** The stored sessions, empty when the field is absent. */
    fun storedSessions(s: DashboardSettings): List<DashboardSessionRecord> =
        s.sessions ?: emptyList()

    /** The stored sign in proofs, empty when the field is
     * absent. */
    fun storedAnonProofs(s: DashboardSettings): List<DashboardAnonProof> =
        s.anonProofs ?: emptyList()

    /** The stored setup code, or null when none is held:
     * never generated yet, or already wiped by a password
     * set. An empty string reads as none. */
    fun storedSetupCode(s: DashboardSettings): String? =
        s.setupCode?.takeIf { it.isNotEmpty() }

    /** The stored update run, or null when none has been
     * recorded (or the record is incomplete, in which case
     * the Updates page says no run rather than guessing). */
    fun storedUpdateRun(s: DashboardSettings): UpdateRunView? {
        val started = s.updateRunStartedAt?.takeIf { it > 0 } ?: return null
        val finished = s.updateRunFinishedAt?.takeIf { it > 0 } ?: return null
        val items = s.updateRunItems ?: return null
        return UpdateRunView(
            startedAt = started,
            finishedAt = finished,
            items = items.map {
                com.novainc.agt.installs.UpdateItemResult(
                    type = it.type ?: "",
                    name = it.name ?: "",
                    outcome = it.outcome ?: "",
                    reason = it.reason ?: "",
                    detail = it.detail ?: ""
                )
            }
        )
    }
}

/**
 * The first run setup code's shape and generation
 * (dashboard setup build). The code is [LENGTH] characters
 * drawn from [ALPHABET] with a secure random source: every
 * character of the alphabet is one that cannot be mistaken
 * for another at a glance, so 0 and O, 1 and I, and the
 * lowercase l never appear in it. The owner reads the code
 * off the phone's screen and types it into the website, so
 * legibility is the whole point of the alphabet; at 32
 * characters to choose from, an 8 character code still
 * carries 40 bits, and the setup post is rate limited like
 * sign in, so the code is never the weak side of the door.
 */
object DashboardSetupCode {
    const val LENGTH = 8
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    /** One fresh code. The random source is the caller's,
     * so the store's tests can pin the draw. */
    fun generate(random: SecureRandom): String {
        val out = StringBuilder(LENGTH)
        repeat(LENGTH) {
            out.append(ALPHABET[random.nextInt(ALPHABET.length)])
        }
        return out.toString()
    }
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
class DashboardStore(
    private val file: File,
    private val random: SecureRandom = SecureRandom()
) {

    private val gson = Gson()
    private val lock = Any()
    private var cacheStamp: String = ""
    private var cache: DashboardSettings? = null

    private fun stamp(): String =
        if (file.isFile) {
            file.lastModified().toString() + ":" +
                file.length().toString()
        } else {
            "none"
        }

    private fun copySettings(
        settings: DashboardSettings
    ): DashboardSettings = settings.copy(
        sessions = settings.sessions?.toList(),
        updateRunItems = settings.updateRunItems?.toList(),
        overviewWidgets = settings.overviewWidgets?.toList(),
        anonProofs = settings.anonProofs?.toList()
    )

    fun load(): DashboardSettings = synchronized(lock) { loadLocked() }

    private fun loadLocked(): DashboardSettings {
        val stamp = stamp()
        val cached = cache
        if (cached != null && cacheStamp == stamp) {
            return copySettings(cached)
        }
        val loaded = if (!file.exists()) {
            DashboardSettings()
        } else {
            try {
                gson.fromJson(
                    file.readText(),
                    DashboardSettings::class.java
                ) ?: DashboardSettings()
            } catch (e: Exception) {
                // A damaged settings file reads as a fresh
                // one: locked, dark, no sessions. The
                // dashboard fails closed, never open.
                DashboardSettings()
            }
        }
        if (stamp() == stamp) {
            cache = copySettings(loaded)
            cacheStamp = stamp
        }
        return loaded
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
                cache = copySettings(updated)
                cacheStamp = stamp()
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
     * PasswordChain.create and hands over only its record.
     * Setting a password also wipes the setup code in the
     * same write, whichever path set it (the website's
     * setup page or the dashboard_password job): the first
     * run state is over the moment a password exists, and
     * the code never outlives it. */
    fun setPasswordRecord(record: PasswordChain.Record) {
        update { s ->
            s.copy(
                passwordSalt = record.saltB64,
                passwordIterations = record.iterations,
                passwordHash = record.hashB64,
                setupCode = null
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

    // ---- the first run setup code ----

    /** The setup code the store currently holds, or null:
     * no password is set is the only state that has one, so
     * a set password reads null here whatever the file
     * carries. A pure read: it never generates, so the
     * website's setup post compares against exactly the
     * code the phone has already shown, and a code nobody
     * has displayed yet matches nothing. */
    fun storedSetupCode(): String? {
        val settings = load()
        if (DashboardSettingsAccess.storedPassword(settings) != null) {
            return null
        }
        return DashboardSettingsAccess.storedSetupCode(settings)
    }

    /** The setup code for the phone's own Settings screen:
     * the stored code, generated and persisted on first
     * read, so the code the owner sees is the code the
     * store holds, the same on every later read and across
     * restarts, until a password set wipes it. Null once a
     * password is set. The generation runs inside the
     * store's one lock, through [update], so two first
     * reads racing can never mint two codes. */
    fun setupCode(): String? {
        var result: String? = null
        update { s ->
            when {
                DashboardSettingsAccess.storedPassword(s) != null -> {
                    result = null
                    s
                }
                DashboardSettingsAccess.storedSetupCode(s) != null -> {
                    result = DashboardSettingsAccess.storedSetupCode(s)
                    s
                }
                else -> {
                    val fresh = DashboardSetupCode.generate(random)
                    result = fresh
                    s.copy(setupCode = fresh)
                }
            }
        }
        return result
    }

    // ---- theme ----

    fun theme(): String = DashboardSettingsAccess.storedTheme(load())

    /** Record a theme choice. Only the known theme names
     * land; anything else is refused and the current choice
     * stands. */
    fun setTheme(name: String): Boolean {
        if (name !in DashboardSettingsAccess.THEMES) return false
        update { s -> s.copy(theme = name) }
        return true
    }

    /** The layout choice: the sidebar unless the record
     * honestly carries the top bar. */
    fun layout(): String {
        val stored = load().layout
        return if (stored == DashboardSettingsAccess.LAYOUT_TOPBAR) {
            DashboardSettingsAccess.LAYOUT_TOPBAR
        } else {
            DashboardSettingsAccess.LAYOUT_SIDEBAR
        }
    }

    /** Record a layout choice. Only the two known names
     * land. */
    fun setLayout(name: String): Boolean {
        if (name != DashboardSettingsAccess.LAYOUT_SIDEBAR &&
            name != DashboardSettingsAccess.LAYOUT_TOPBAR
        ) {
            return false
        }
        update { s -> s.copy(layout = name) }
        return true
    }

    /** The Overview's chosen metric cards, or null when no
     * choice was ever saved (every card shows). A saved
     * choice reads back filtered to the known keys, in
     * render order; an empty saved choice is a real choice
     * and reads back empty. */
    fun overviewWidgets(): List<String>? {
        val stored = load().overviewWidgets ?: return null
        return DashboardSettingsAccess.WIDGET_KEYS.filter { it in stored }
    }

    /** Record the Overview widget choice, keeping only the
     * known card keys. */
    fun setOverviewWidgets(keys: List<String>) {
        val clean = DashboardSettingsAccess.WIDGET_KEYS.filter { it in keys }
        update { s -> s.copy(overviewWidgets = clean) }
    }

    // ---- sessions ----

    /** Issue one session: the record of a token hash, its
     * issue time and its expiry, and the hash of the CSRF
     * token minted with it. Expired sessions are pruned
     * in the same write, so sign in is also the sweeper. */
    fun addSession(
        tokenHash: String,
        createdAt: Long,
        expiresAt: Long,
        csrfHash: String = ""
    ) {
        update { s ->
            val live = DashboardSettingsAccess.storedSessions(s)
                .filter { it.expiresAt > createdAt }
            s.copy(
                sessions = live + DashboardSessionRecord(
                    tokenHash, createdAt, expiresAt, csrfHash
                )
            )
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

    /** The live sessions at [nowMs], oldest first, for the
     * Settings page. Reading prunes the dead, like
     * findSession does. */
    fun liveSessions(nowMs: Long): List<DashboardSessionRecord> {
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
        return live
    }

    /** Destroy every live session except [keepTokenHash]
     * (sign out everywhere else). Returns the token hashes
     * actually removed, so the caller can close those
     * sessions' terminal shells with them. */
    fun removeOtherSessions(
        keepTokenHash: String, nowMs: Long
    ): List<String> {
        var removed = emptyList<String>()
        update { s ->
            val sessions = DashboardSettingsAccess.storedSessions(s)
            val live = sessions.filter { it.expiresAt > nowMs }
            removed = live.filter { it.tokenHash != keepTokenHash }
                .map { it.tokenHash }
            val kept = live.filter { it.tokenHash == keepTokenHash }
            if (kept.size != sessions.size) s.copy(sessions = kept) else s
        }
        return removed
    }

    // ---- the sign in page proofs ----

    /** Record one minted sign in proof by its token hash,
     * pruning expired proofs in the same write. The record
     * lives in the settings file, so a proof minted before
     * an app restart is still recognised after it. */
    fun addAnonProof(tokenHash: String, expiresAt: Long, nowMs: Long) {
        update { s ->
            val live = DashboardSettingsAccess.storedAnonProofs(s)
                .filter { it.expiresAt > nowMs }
            s.copy(anonProofs = live + DashboardAnonProof(tokenHash, expiresAt))
        }
    }

    /** Whether [tokenHash] names a live recorded proof at
     * [nowMs]. Reading prunes the dead, like findSession. */
    fun hasAnonProof(tokenHash: String, nowMs: Long): Boolean {
        val settings = load()
        val proofs = DashboardSettingsAccess.storedAnonProofs(settings)
        val live = proofs.filter { it.expiresAt > nowMs }
        if (live.size != proofs.size) {
            update { s ->
                s.copy(
                    anonProofs = DashboardSettingsAccess.storedAnonProofs(s)
                        .filter { it.expiresAt > nowMs }
                )
            }
        }
        return live.any { it.tokenHash == tokenHash }
    }

    /** Consume one proof (a successful sign in): it can
     * never be presented again. */
    fun removeAnonProof(tokenHash: String) {
        update { s ->
            val proofs = DashboardSettingsAccess.storedAnonProofs(s)
            val kept = proofs.filter { it.tokenHash != tokenHash }
            if (kept.size != proofs.size) s.copy(anonProofs = kept) else s
        }
    }

    // ---- the update run record ----

    /** The most recent completed update all run recorded
     * through the dashboard, or null. */
    fun updateRun(): UpdateRunView? =
        DashboardSettingsAccess.storedUpdateRun(load())

    /** Record one completed update all run, replacing the
     * previous record whole. */
    fun setUpdateRun(
        startedAt: Long,
        finishedAt: Long,
        items: List<com.novainc.agt.installs.UpdateItemResult>
    ) {
        update { s ->
            s.copy(
                updateRunStartedAt = startedAt,
                updateRunFinishedAt = finishedAt,
                updateRunItems = items.map {
                    StoredUpdateItem(
                        type = it.type,
                        name = it.name,
                        outcome = it.outcome,
                        reason = it.reason,
                        detail = it.detail
                    )
                }
            )
        }
    }
}
