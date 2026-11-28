package com.novainc.agt.features

import com.google.gson.Gson
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A monitor banner waiting to be shown on a screen. */
data class MonitorBanner(
    val monitorId: String,
    val text: String,
    val screenId: String?,
    val at: Long
)

/**
 * Declarative monitors (GRAMMAR-GEN2 section 7): the service
 * evaluates the active spec's armed monitors against the data
 * layer on its existing cadence. A monitor fires on an edge: its
 * condition (any source row matching the filter whose field
 * compares true) going from false to true raises the banner and,
 * when the monitor asks for it, a local notification through the
 * [notify] callback. A level that stays true does not re-fire.
 *
 * Armed state and last-match state persist in one atomic file,
 * keyed to the spec version: a spec change prunes armed monitors
 * the new spec no longer defines and resets every edge, the same
 * discipline as screen state (P1.4). Evaluation is a pure read of
 * the data layer; a monitor can never execute an action.
 */
class MonitorRunner(
    dir: File,
    private val dataEnv: DataEnv,
    private val notify: (title: String, text: String) -> Unit
) {
    private val stateFile = File(dir, "monitor-state.json")
    private val gson = Gson()
    private val lock = Any()

    private data class State(
        val specVersion: Long = -1,
        val armed: List<String> = emptyList(),
        val lastMatch: Map<String, Boolean> = emptyMap()
    )

    private var state: State = load()

    private val _banner = MutableStateFlow<MonitorBanner?>(null)

    /** The pending banner, observed by the shell. Raised on an
     * edge, cleared by the UI once shown or by a newer edge. */
    val banner: StateFlow<MonitorBanner?> = _banner.asStateFlow()

    fun isArmed(monitorId: String): Boolean = synchronized(lock) {
        monitorId in state.armed
    }

    /** Arm or disarm one monitor by id. The id must exist in the
     * active spec; the caller (the executor's monitor toggle)
     * passes only validated ids, and arming an unknown id is a
     * no-op with an honest message. */
    fun toggle(
        monitorId: String,
        arm: Boolean,
        knownIds: Set<String>
    ): String {
        if (monitorId !in knownIds) return "No monitor named $monitorId in the active spec"
        synchronized(lock) {
            val armed = state.armed.toMutableSet()
            if (arm) armed.add(monitorId) else armed.remove(monitorId)
            val last = state.lastMatch.toMutableMap()
            if (!arm) last.remove(monitorId)
            state = state.copy(armed = armed.toList(), lastMatch = last)
            save(state)
        }
        return if (arm) "Monitor $monitorId is on" else "Monitor $monitorId is off"
    }

    fun clearBanner() {
        _banner.value = null
    }

    /** One evaluation pass against [spec]. Called by the service
     * on its sync cadence; cheap reads only. */
    fun evaluate(spec: ValidatedSpec) {
        val defs = spec.gen2?.monitors ?: emptyList()
        synchronized(lock) {
            if (state.specVersion != spec.specVersion) {
                val known = defs.map { it.id }.toSet()
                state = State(
                    specVersion = spec.specVersion,
                    armed = state.armed.filter { it in known },
                    lastMatch = emptyMap()
                )
                save(state)
            }
        }
        if (defs.isEmpty()) return
        val scope = EvalScope()
        val edges = mutableListOf<MonitorDef>()
        synchronized(lock) {
            val last = state.lastMatch.toMutableMap()
            var changed = false
            for (def in defs) {
                if (def.id !in state.armed) continue
                val now = matches(def, scope)
                val was = last[def.id] ?: false
                if (now != was) {
                    last[def.id] = now
                    changed = true
                    if (now) edges.add(def)
                }
            }
            if (changed) {
                state = state.copy(lastMatch = last)
                save(state)
            }
        }
        for (def in edges) {
            _banner.value = MonitorBanner(
                monitorId = def.id,
                text = def.banner,
                screenId = def.screenId,
                at = System.currentTimeMillis()
            )
            if (def.notify) {
                try {
                    notify("AGT monitor", def.banner)
                } catch (e: Exception) {
                    // A failed notification never fails evaluation;
                    // the banner still lands in the app.
                }
            }
        }
    }

    private fun matches(def: MonitorDef, scope: EvalScope): Boolean {
        val query = Query(source = def.source, filter = def.filter)
        val rows = try {
            dataEnv.rows(query)
        } catch (e: Exception) {
            return false
        }
        val cond = FilterCond(def.field, def.op, def.value)
        return rows.any { row ->
            QueryEngine.matchesCond(row, cond, scope, dataEnv)
        }
    }

    private fun load(): State {
        if (!stateFile.exists()) return State()
        return try {
            gson.fromJson(stateFile.readText(), State::class.java) ?: State()
        } catch (e: Exception) {
            State()
        }
    }

    private fun save(toSave: State) {
        stateFile.parentFile?.mkdirs()
        val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
        tmp.outputStream().use { out ->
            out.write(gson.toJson(toSave).toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(stateFile)) {
            tmp.delete()
            throw IllegalStateException("monitor state write failed")
        }
    }
}
