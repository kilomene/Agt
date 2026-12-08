package com.novainc.agt.deploy

import com.novainc.agt.core.Deployment

/**
 * Environment profiles (deploy platform, item 8): a deployment
 * carries named sets of environment values and runs under
 * exactly one of them at a time. The three standard names,
 * development, staging and production, are always available;
 * any other name becomes available once values are defined for
 * it on the deployment, so the shape admits more names later
 * without a schema change.
 *
 * Everything here is pure: the record transforms, the merge and
 * the restart decision are exercised directly in tests, and the
 * engine and the supervisor run exactly this code.
 *
 * Precedence, following the discipline the supervisor already
 * applies to vault secrets: the deployment record's env is the
 * base, the active profile's values go on top of it (the more
 * specific layer wins, exactly as vault values win over the
 * record env), and the supervisor then merges vault secrets
 * over the result, so a vault secret still wins over a profile
 * value of the same key. Profiles compose with the vault; they
 * never bypass it and never duplicate it: a profile holds plain
 * environment values, a secret still lives only in the owner's
 * vault and is injected by name at start as before.
 *
 * Profile values are treated with the secret redaction
 * discipline: they are stored on the record and passed into the
 * process environment, and nowhere else. No log line and no job
 * result this feature writes carries a value; the one log line
 * a switch writes is built by [switchNote] and carries the
 * profile name and the switch source only.
 */
object EnvProfiles {

    const val DEVELOPMENT = "development"
    const val STAGING = "staging"
    const val PRODUCTION = "production"

    /** The standard profile names, available on every
     * deployment whether or not values were ever stored for
     * them. An empty standard profile behaves as no profile. */
    val STANDARD_NAMES: List<String> = listOf(DEVELOPMENT, STAGING, PRODUCTION)

    /** The same name shape as the vault's: a short label of
     * letters, digits, dot, dash and underscore, never a path. */
    private val NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,63}""")

    fun isValidName(name: String): Boolean = NAME.matches(name)

    /** The profiles stored on a row, with the established Gson
     * tolerance: a row written before profiles existed reads
     * back null, which means no profiles defined. Stored
     * entries whose name could never be set through the API
     * are dropped on read, and blank keys inside a profile are
     * dropped with them, so a hand-edited or damaged row can
     * never smuggle an unusable profile into a merge. */
    fun storedProfiles(d: Deployment): Map<String, Map<String, String>> {
        val raw: Map<String, Map<String, String>>? = d.envProfiles
        if (raw == null) return emptyMap()
        val out = LinkedHashMap<String, Map<String, String>>()
        for ((name, values) in raw) {
            if (!isValidName(name)) continue
            out[name] = values.filterKeys { it.isNotBlank() }
        }
        return out
    }

    /** The active profile's name stored on a row: empty for no
     * profile, which is also what a pre-profile row reads as. */
    fun storedActiveProfile(d: Deployment): String {
        val raw: String? = d.activeProfile
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** When the last profile switch landed, epoch millis; 0
     * when no switch was ever recorded. */
    fun storedProfileSwitchedAt(d: Deployment): Long = d.profileSwitchedAt ?: 0L

    /** Who made the last profile switch (a verified signer id
     * or a local source name); empty when none was recorded. */
    fun storedProfileSwitchedBy(d: Deployment): String {
        val raw: String? = d.profileSwitchedBy
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** Every profile name this deployment can switch to: the
     * standard names first, then the custom names defined on
     * it, in stored order. */
    fun availableNames(d: Deployment): List<String> {
        val custom = storedProfiles(d).keys.filter { it !in STANDARD_NAMES }
        return STANDARD_NAMES + custom
    }

    /** True when [name] names a profile this deployment can
     * switch to: a standard name, or a custom name with values
     * defined on this deployment. Anything else is unknown, and
     * a switch to it is refused: a deployment can never be
     * pointed at values nobody defined. */
    fun isKnown(d: Deployment, name: String): Boolean =
        name in STANDARD_NAMES || storedProfiles(d).containsKey(name)

    /** The values of one profile by name: empty for a standard
     * profile that was never given values, for a name with no
     * stored values, and for no profile at all. */
    fun valuesOf(d: Deployment, name: String): Map<String, String> =
        if (name.isBlank()) emptyMap() else storedProfiles(d)[name] ?: emptyMap()

    /**
     * The environment a process for this deployment starts
     * with, before vault injection: the record env is the base
     * and the active profile's values go on top, so on a shared
     * key the profile wins, a profile only key is added, and a
     * record only key passes through untouched. No active
     * profile, or an active profile with no values, returns the
     * record env unchanged: profiles off is exactly the
     * pre-profile behaviour.
     */
    fun effectiveEnv(d: Deployment): Map<String, String> {
        val active = storedActiveProfile(d)
        if (active.isEmpty()) return d.env
        val values = valuesOf(d, active)
        if (values.isEmpty()) return d.env
        val merged = LinkedHashMap<String, String>(d.env)
        merged.putAll(values)
        return merged
    }

    /**
     * Define (or redefine) one profile's values on the record.
     * Pure: the caller saves the returned row. An empty value
     * set clears the profile: a standard name keeps existing (it
     * always does) with no values, a custom name stops existing,
     * and clearing the active profile's values leaves its name
     * active over an empty set, which behaves as no profile.
     * Blank keys are dropped. Throws IllegalArgumentException on
     * an invalid name.
     */
    fun define(
        d: Deployment, name: String, values: Map<String, String>
    ): Deployment {
        require(isValidName(name)) { "bad profile name: $name" }
        val profiles = storedProfiles(d).toMutableMap()
        val clean = values.filterKeys { it.isNotBlank() }
        if (clean.isEmpty()) profiles.remove(name) else profiles[name] = clean
        return d.copy(envProfiles = profiles)
    }

    /**
     * Switch the active profile. Pure: the caller saves the
     * returned row and re-applies the environment. A blank name
     * switches the profile off, back to the record env alone. A
     * name that is neither standard nor defined on this
     * deployment is unknown and refused with
     * IllegalArgumentException, as is a name that could never be
     * valid. Every accepted switch is recorded on the row: the
     * active name, the time and the source, so the timeline can
     * show the switch later.
     */
    fun switch(
        d: Deployment, name: String, now: Long, source: String
    ): Deployment {
        val target = name.trim()
        if (target.isNotEmpty()) {
            require(isValidName(target)) { "bad profile name: $target" }
            require(isKnown(d, target)) { "unknown profile: $target" }
        }
        return d.copy(
            activeProfile = if (target.isEmpty()) null else target,
            profileSwitchedAt = now,
            profileSwitchedBy = source
        )
    }

    /**
     * The restart decision a switch (or a redefinition of the
     * active profile) lands on: a running deployment restarts
     * onto the new values only when the environment it would
     * start with actually changed, so a switch between two
     * profiles with identical effect never churns a healthy
     * process; a stopped deployment never restarts here, it
     * records the switch and picks the values up on its next
     * start.
     */
    fun shouldRestart(
        wasRunning: Boolean, before: Deployment, after: Deployment
    ): Boolean =
        wasRunning && effectiveEnv(before) != effectiveEnv(after)

    /**
     * The one log line a switch writes, built here so the
     * redaction discipline is provable in tests: it carries the
     * profile name and the switch source, never a profile value.
     */
    fun switchNote(after: Deployment): String {
        val active = storedActiveProfile(after)
        val by = storedProfileSwitchedBy(after)
        return if (active.isEmpty()) {
            "environment profile switched off by $by"
        } else {
            "environment profile switched to $active by $by"
        }
    }
}
