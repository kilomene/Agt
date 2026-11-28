package com.novainc.agt.features

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/**
 * The local capability registry: the closed set of capabilities a
 * feature spec may invoke. v1 registers exactly two, both read-only,
 * both with SENSITIVE results:
 *
 * - watch.link: the live viewing link for an agent's Playwright watch
 *   session, resolved from the add-on's local state file.
 * - xfce.link: the live viewing link for an agent's XFCE desktop
 *   session, resolved from the add-on's local state files.
 *
 * A capability reads local state only. It never spawns a process,
 * never runs a shell command and never makes a network request, and
 * the existence of a state file is never treated as proof that a
 * session is alive: the Phase 0 liveness rules are applied exactly
 * (watch: bridge pid alive, and shell pid alive unless the session
 * is cdpOnly; xfce: the session runner pid alive).
 *
 * A sensitive result exists only in the returned value. Nothing in
 * this file logs, persists or otherwise copies it, and callers (the
 * executor, the screen) are bound by the same rule.
 */

/** Whether a Linux process id currently names a live process. */
fun interface PidAlive {
    fun alive(pid: Long): Boolean
}

/** Production liveness: /proc/<pid> exists. Same-uid processes only
 * are visible this way on Android, which is exactly the add-on set. */
object ProcPidAlive : PidAlive {
    override fun alive(pid: Long): Boolean =
        pid > 0 && File("/proc/$pid").exists()
}

/** The outcome of invoking one capability. */
sealed class CapabilityResult {
    /** A value to show the user. [sensitive] values are display-only:
     * never logged, telemetered, notified or persisted. */
    data class Value(val text: String, val sensitive: Boolean) : CapabilityResult()

    /** The capability cannot serve this request right now (no live
     * session, add-on missing, state unreadable). Not an error in the
     * capability itself. */
    data class Unavailable(val reason: String) : CapabilityResult()

    /** The request itself was refused (bad parameters). */
    data class Failure(val reason: String) : CapabilityResult()
}

/** One registered capability. */
interface Capability {
    val id: String

    /** The parameter schema the validator checks specs against. */
    val schema: CapabilitySchema

    /** Locally written description, shown by the UI. A spec can
     * never supply or override this text. */
    val description: String

    /** True when the result must be handled as sensitive. */
    val sensitiveResult: Boolean

    /** The add-on that must be installed for this capability, or
     * null when it needs none. */
    val requiredAddon: String?

    /** Resolve the capability. Local state only; never throws. */
    fun invoke(params: Map<String, String>): CapabilityResult
}

/**
 * Shared state-file reading for the link capabilities. Add-on state
 * is not signed (it is the add-on's own local bookkeeping), so every
 * read is defensive: a missing or malformed file, a missing field or
 * a malformed token all degrade to null, never to a guess.
 */
internal object AddonState {
    val WATCH_TOKEN = Regex("^[A-Za-z0-9]{1,64}$")
    val XFCE_TOKEN = Regex("^[A-Za-z0-9_-]{1,128}$")

    fun readJson(file: File): JsonObject? = try {
        if (!file.isFile) null
        else JsonParser.parseString(file.readText(Charsets.UTF_8))
            .takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }

    fun string(obj: JsonObject, key: String): String? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    fun long(obj: JsonObject, key: String): Long? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    fun bool(obj: JsonObject, key: String): Boolean =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
            ?.asBoolean ?: false
}

/**
 * watch.link: resolve the viewing link for one agent's watch
 * session from the Playwright add-on's state file
 * (state/watch-<agent>.json inside the add-on tree).
 *
 * Liveness is the Phase 0 rule, identical to the add-on's own
 * watch_live() and the gate's session_live(): the bridge pid must
 * be alive, and the shell pid must be alive unless the record is
 * cdpOnly. The link is composed from the fixed public host and the
 * record's token, never from a URL stored in the file.
 */
class WatchLinkCapability(
    private val addonsDir: File,
    private val pidAlive: PidAlive = ProcPidAlive
) : Capability {
    override val id = "watch.link"
    override val schema = CapabilitySchema(
        id, mapOf("agent" to ParamSchema("slug", required = true))
    )
    override val description =
        "Show the live watch link for an agent's browser session. " +
            "The link is sensitive: it appears only on this screen and is never stored."
    override val sensitiveResult = true
    override val requiredAddon = "playwright"

    override fun invoke(params: Map<String, String>): CapabilityResult {
        val agent = params["agent"]
            ?: return CapabilityResult.Failure("missing agent")
        if (!FeatureGrammar.SLUG.matches(agent)) {
            return CapabilityResult.Failure("agent is not a valid slug")
        }
        val stateDir = File(File(addonsDir, "playwright"), "state")
        val record = AddonState.readJson(File(stateDir, "watch-$agent.json"))
            ?: return CapabilityResult.Unavailable("no watch session for $agent")
        val token = AddonState.string(record, "token")
        if (token == null || !AddonState.WATCH_TOKEN.matches(token)) {
            return CapabilityResult.Unavailable("watch session record is incomplete")
        }
        val bridgePid = AddonState.long(record, "bridgePid")
            ?: return CapabilityResult.Unavailable("watch session record is incomplete")
        if (!pidAlive.alive(bridgePid)) {
            return CapabilityResult.Unavailable("watch session for $agent is not live")
        }
        if (!AddonState.bool(record, "cdpOnly")) {
            val shellPid = AddonState.long(record, "shellPid")
                ?: return CapabilityResult.Unavailable("watch session record is incomplete")
            if (!pidAlive.alive(shellPid)) {
                return CapabilityResult.Unavailable("watch session for $agent is not live")
            }
        }
        return CapabilityResult.Value("https://watch-agt.novamail.store/$token", sensitive = true)
    }
}

/**
 * xfce.link: resolve the viewing link for one agent's XFCE desktop
 * session from the XFCE add-on's state (state/by-agent/<agent>.json
 * naming the token, state/sessions/<token>.json holding the record).
 *
 * Liveness is the Phase 0 rule, the add-on's own record_for() plus
 * pid check: the session record must exist and its pid (the session
 * runner's own pid) must be alive. The link is composed from the
 * fixed public host and the token.
 */
class XfceLinkCapability(
    private val addonsDir: File,
    private val pidAlive: PidAlive = ProcPidAlive
) : Capability {
    override val id = "xfce.link"
    override val schema = CapabilitySchema(
        id, mapOf("agent" to ParamSchema("slug", required = true))
    )
    override val description =
        "Show the live viewing link for an agent's desktop session. " +
            "The link is sensitive: it appears only on this screen and is never stored."
    override val sensitiveResult = true
    override val requiredAddon = "xfce"

    override fun invoke(params: Map<String, String>): CapabilityResult {
        val agent = params["agent"]
            ?: return CapabilityResult.Failure("missing agent")
        if (!FeatureGrammar.SLUG.matches(agent)) {
            return CapabilityResult.Failure("agent is not a valid slug")
        }
        val stateDir = File(File(addonsDir, "xfce"), "state")
        val byAgent = AddonState.readJson(File(File(stateDir, "by-agent"), "$agent.json"))
            ?: return CapabilityResult.Unavailable("no desktop session for $agent")
        val token = AddonState.string(byAgent, "token")
        if (token == null || !AddonState.XFCE_TOKEN.matches(token)) {
            return CapabilityResult.Unavailable("desktop session record is incomplete")
        }
        val record = AddonState.readJson(File(File(stateDir, "sessions"), "$token.json"))
            ?: return CapabilityResult.Unavailable("no desktop session for $agent")
        val pid = AddonState.long(record, "pid")
            ?: return CapabilityResult.Unavailable("desktop session record is incomplete")
        if (!pidAlive.alive(pid)) {
            return CapabilityResult.Unavailable("desktop session for $agent is not live")
        }
        return CapabilityResult.Value("https://x-agt.novamail.store/$token", sensitive = true)
    }
}

/**
 * The registry itself: the closed v1 set, and the [CapabilitySchemas]
 * the validator checks specs against, so a spec naming anything
 * outside this set fails Tier 1 as an unknown capability.
 */
class CapabilityRegistry(
    capabilities: List<Capability>,
    private val addonInstalled: (String) -> Boolean = { true }
) : CapabilitySchemas {

    private val byId: Map<String, Capability> = capabilities.associateBy { it.id }

    override fun schemaFor(id: String): CapabilitySchema? = byId[id]?.schema

    /** The registered capability, or null when the id is unknown. */
    fun capability(id: String): Capability? = byId[id]

    /** The locally written description for a capability id. */
    fun description(id: String): String? = byId[id]?.description

    /**
     * Invoke a capability with already-resolved string parameters.
     * The registry re-checks the parameters against the schema (the
     * executor's resolution is not trusted blindly), refuses when a
     * required add-on is absent, and never throws.
     */
    fun invoke(id: String, params: Map<String, String>): CapabilityResult {
        val cap = byId[id] ?: return CapabilityResult.Failure("unknown capability: $id")
        val addon = cap.requiredAddon
        if (addon != null && !addonInstalled(addon)) {
            return CapabilityResult.Unavailable("add-on not installed: $addon")
        }
        for ((name, ps) in cap.schema.params) {
            val v = params[name]
            if (v == null) {
                if (ps.required) return CapabilityResult.Failure("missing param: $name")
            } else if (ps.kind == "slug" && !FeatureGrammar.SLUG.matches(v)) {
                return CapabilityResult.Failure("param $name is not a valid slug")
            }
        }
        return try {
            cap.invoke(params)
        } catch (e: Exception) {
            CapabilityResult.Failure("capability failed: ${e.message ?: "unknown error"}")
        }
    }

    companion object {
        /** The v1 registry: exactly watch.link and xfce.link. */
        fun v1(addonsDir: File, pidAlive: PidAlive = ProcPidAlive): CapabilityRegistry =
            CapabilityRegistry(
                listOf(
                    WatchLinkCapability(addonsDir, pidAlive),
                    XfceLinkCapability(addonsDir, pidAlive)
                )
            )

        /** v1 with an explicit add-on-installed check (production
         * passes the AddonStore registry read). */
        fun v1(
            addonsDir: File,
            pidAlive: PidAlive = ProcPidAlive,
            addonInstalled: (String) -> Boolean
        ): CapabilityRegistry = CapabilityRegistry(
            listOf(
                WatchLinkCapability(addonsDir, pidAlive),
                XfceLinkCapability(addonsDir, pidAlive)
            ),
            addonInstalled
        )

        /**
         * v2: the v1 set plus exit.info, the app's own exit record
         * (ExitInfo.kt). Added by the one registry-extending build
         * the owner approved on 2026-11-28; from that build on,
         * production wiring uses v2 and the Exit Watch feature is
         * delivered and controlled purely by specs, like every
         * other feature. v1 remains untouched above.
         */
        fun v2(
            addonsDir: File,
            filesDir: File,
            pidAlive: PidAlive = ProcPidAlive,
            addonInstalled: (String) -> Boolean
        ): CapabilityRegistry = CapabilityRegistry(
            listOf(
                WatchLinkCapability(addonsDir, pidAlive),
                XfceLinkCapability(addonsDir, pidAlive),
                ExitInfoCapability(ExitInfoStore(filesDir))
            ),
            addonInstalled
        )
    }
}
