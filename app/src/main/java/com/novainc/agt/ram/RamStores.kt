package com.novainc.agt.ram

import java.io.File

/**
 * Persistence seams for the RAM reliever. Protected marks,
 * settings, and the relief log each get a small interface
 * plus a plain file backed store in this package, so the
 * coordinator wires paths without this engine knowing the
 * host layout. Formats are line based and hand readable on
 * purpose. A corrupt line is skipped, never fatal, because
 * a relief log must not be able to crash the host it
 * protects. Writes go through a temp file and rename so a
 * kill mid write leaves the old file whole.
 */

/** Owner protected markings, persisted across restarts. */
interface ProtectedMarkStore {
    fun protectedIds(): Set<String>
    fun isProtected(loadId: String): Boolean
    fun setProtected(loadId: String, protected: Boolean)
}

/** Relief log persistence with a hard entry bound. */
interface ReliefLogStore {
    fun append(entry: ReliefLogEntry)
    fun appendAll(entries: List<ReliefLogEntry>)
    fun entries(): List<ReliefLogEntry>
    fun clear()
}

/** Settings persistence. Load returns defaults when absent. */
interface RamSettingsStore {
    fun load(): RamReliefSettings
    fun save(settings: RamReliefSettings)
}

private fun writeAtomically(file: File, text: String) {
    val parent = file.absoluteFile.parentFile
    if (parent != null && !parent.exists()) parent.mkdirs()
    val temp = File(parent, file.name + ".tmp")
    temp.writeText(text)
    if (!temp.renameTo(file)) {
        // Rename can refuse across filesystems or over an
        // existing file on some platforms. Fall back to a
        // direct write rather than losing the update.
        file.writeText(text)
        temp.delete()
    }
}

private fun cleanId(loadId: String): String {
    val cleaned = loadId.trim()
    require(cleaned.isNotEmpty()) { "load id must not be blank" }
    require(cleaned.none { it == '\n' || it == '\r' || it == '\t' }) {
        "load id must not contain line breaks or tabs"
    }
    return cleaned
}

/**
 * File backed protected marks. One load id per line.
 * Blank lines and lines starting with the hash mark are
 * ignored on read, so the owner can annotate the file.
 */
class FileProtectedMarkStore(private val file: File) :
    ProtectedMarkStore {

    // Stamp keyed cache, the same discipline as the core
    // store: modification time plus size. The relief
    // runner asks this store before every candidate stop
    // so a mark set mid pass still saves its load, and
    // the watchdog asks on every tick. While the file
    // stands still those asks are one stat check, and a
    // mark written by any road moves the stamp and is
    // read fresh on the next ask.
    private var cachedStamp: Pair<Long, Long>? = null
    private var cachedIds: Set<String> = emptySet()

    private fun stamp(): Pair<Long, Long>? =
        if (file.exists()) {
            file.lastModified() to file.length()
        } else {
            null
        }

    @Synchronized
    override fun protectedIds(): Set<String> {
        val stamp = stamp()
        if (stamp == null) {
            cachedStamp = null
            cachedIds = emptySet()
            return emptySet()
        }
        if (stamp == cachedStamp) return cachedIds
        val read = try {
            file.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
        } catch (fault: Exception) {
            return emptySet()
        }
        cachedStamp = stamp
        cachedIds = read
        return read
    }

    override fun isProtected(loadId: String): Boolean =
        loadId.trim() in protectedIds()

    @Synchronized
    override fun setProtected(loadId: String, protected: Boolean) {
        val id = cleanId(loadId)
        val current = protectedIds().toMutableSet()
        if (protected) current.add(id) else current.remove(id)
        val text = current.sorted().joinToString("\n")
            .let { if (it.isEmpty()) it else it + "\n" }
        writeAtomically(file, text)
        cachedStamp = stamp()
        cachedIds = current
    }
}

/** In memory protected marks, handy for tests and previews. */
class InMemoryProtectedMarkStore(
    initial: Set<String> = emptySet()
) : ProtectedMarkStore {
    private val ids = initial.toMutableSet()

    @Synchronized
    override fun protectedIds(): Set<String> = ids.toSet()

    @Synchronized
    override fun isProtected(loadId: String): Boolean = loadId in ids

    @Synchronized
    override fun setProtected(loadId: String, protected: Boolean) {
        val id = cleanId(loadId)
        if (protected) ids.add(id) else ids.remove(id)
    }
}

private fun escapeField(value: String): String = value
    .replace("\\", "\\\\")
    .replace("\t", "\\t")
    .replace("\n", "\\n")
    .replace("\r", "\\r")

private fun unescapeField(value: String): String {
    val out = StringBuilder()
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '\\' && index + 1 < value.length) {
            when (value[index + 1]) {
                't' -> out.append('\t')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                '\\' -> out.append('\\')
                else -> out.append(value[index + 1])
            }
            index += 2
        } else {
            out.append(ch)
            index += 1
        }
    }
    return out.toString()
}

private fun encodeEntry(entry: ReliefLogEntry): String = listOf(
    entry.atMs.toString(),
    entry.trigger.name,
    entry.action.name,
    escapeField(entry.loadId ?: ""),
    escapeField(entry.loadName ?: ""),
    entry.unusedMs?.toString() ?: "",
    escapeField(entry.detail),
    entry.memoryBeforeBytes?.toString() ?: "",
    entry.memoryAfterBytes?.toString() ?: "",
    entry.measuredDiffBytes?.toString() ?: ""
).joinToString("\t")

private fun decodeEntry(line: String): ReliefLogEntry? {
    val parts = line.split("\t")
    if (parts.size != 10) return null
    return try {
        ReliefLogEntry(
            atMs = parts[0].toLong(),
            trigger = ReliefTrigger.valueOf(parts[1]),
            action = ReliefAction.valueOf(parts[2]),
            loadId = unescapeField(parts[3]).ifEmpty { null },
            loadName = unescapeField(parts[4]).ifEmpty { null },
            unusedMs = parts[5].toLongOrNull(),
            detail = unescapeField(parts[6]),
            memoryBeforeBytes = parts[7].toLongOrNull(),
            memoryAfterBytes = parts[8].toLongOrNull(),
            measuredDiffBytes = parts[9].toLongOrNull()
        )
    } catch (fault: Exception) {
        null
    }
}

/**
 * File backed relief log, bounded to the newest entries.
 * The bound is enforced on every append, so the file can
 * never grow without limit on a phone that runs for months.
 */
class FileReliefLogStore(
    private val file: File,
    val maxEntries: Int = RamDefaults.MAX_LOG_ENTRIES
) : ReliefLogStore {

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    @Synchronized
    override fun entries(): List<ReliefLogEntry> {
        if (!file.exists()) return emptyList()
        return try {
            file.readLines()
                .filter { it.isNotBlank() }
                .mapNotNull { decodeEntry(it) }
                .takeLast(maxEntries)
        } catch (fault: Exception) {
            emptyList()
        }
    }

    @Synchronized
    override fun append(entry: ReliefLogEntry) {
        appendAll(listOf(entry))
    }

    @Synchronized
    override fun appendAll(entries: List<ReliefLogEntry>) {
        if (entries.isEmpty()) return
        val kept = (entries() + entries).takeLast(maxEntries)
        val text = kept.joinToString("\n") { encodeEntry(it) } + "\n"
        writeAtomically(file, text)
    }

    @Synchronized
    override fun clear() {
        writeAtomically(file, "")
    }
}

/** In memory relief log with the same bound. */
class InMemoryReliefLogStore(
    val maxEntries: Int = RamDefaults.MAX_LOG_ENTRIES
) : ReliefLogStore {
    private val kept = mutableListOf<ReliefLogEntry>()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    @Synchronized
    override fun append(entry: ReliefLogEntry) {
        appendAll(listOf(entry))
    }

    @Synchronized
    override fun appendAll(entries: List<ReliefLogEntry>) {
        kept.addAll(entries)
        while (kept.size > maxEntries) kept.removeAt(0)
    }

    @Synchronized
    override fun entries(): List<ReliefLogEntry> = kept.toList()

    @Synchronized
    override fun clear() {
        kept.clear()
    }
}

/**
 * File backed settings as plain key and value lines.
 * Unknown keys are ignored and missing keys fall back to
 * the named defaults, so older and newer builds can share
 * the file. Values read back pass through the normalized
 * clamp, so a hand edited file cannot break the engine.
 */
class FileRamSettingsStore(private val file: File) : RamSettingsStore {

    @Synchronized
    override fun load(): RamReliefSettings {
        val defaults = RamReliefSettings()
        if (!file.exists()) return defaults
        val values = try {
            file.readLines()
                .mapNotNull { line ->
                    val cut = line.indexOf('=')
                    if (cut <= 0) {
                        null
                    } else {
                        line.substring(0, cut).trim() to
                            line.substring(cut + 1).trim()
                    }
                }
                .toMap()
        } catch (fault: Exception) {
            return defaults
        }
        return RamReliefSettings.normalized(
            autoEnabled = values["autoEnabled"]
                ?.toBooleanStrictOrNull() ?: defaults.autoEnabled,
            idleWindowMs = values["idleWindowMs"]
                ?.toLongOrNull() ?: defaults.idleWindowMs,
            browserIdleWindowMs = values["browserIdleWindowMs"]
                ?.toLongOrNull() ?: defaults.browserIdleWindowMs,
            screenOffGraceMs = values["screenOffGraceMs"]
                ?.toLongOrNull() ?: defaults.screenOffGraceMs,
            pressureThresholdPercent =
                values["pressureThresholdPercent"]
                    ?.toIntOrNull()
                    ?: defaults.pressureThresholdPercent,
            maxShedPerPass = values["maxShedPerPass"]
                ?.toIntOrNull() ?: defaults.maxShedPerPass
        )
    }

    @Synchronized
    override fun save(settings: RamReliefSettings) {
        val text = listOf(
            "autoEnabled=${settings.autoEnabled}",
            "idleWindowMs=${settings.idleWindowMs}",
            "browserIdleWindowMs=${settings.browserIdleWindowMs}",
            "screenOffGraceMs=${settings.screenOffGraceMs}",
            "pressureThresholdPercent=" +
                settings.pressureThresholdPercent,
            "maxShedPerPass=${settings.maxShedPerPass}"
        ).joinToString("\n") + "\n"
        writeAtomically(file, text)
    }
}

/**
 * File backed circuit breaker state as plain key and value
 * lines. A missing or empty file reads clear, which is the
 * first run state. A file with content that cannot be read
 * back as a trip stamp reads as tripped with no known trip
 * time, because unreadable breaker state is doubtful and
 * doubt holds automatic relief. Only a clean manual run
 * writes it clear again. The abort reason is escaped with
 * the same field escaping the relief log uses.
 */
class FileCircuitBreakerStore(private val file: File) :
    CircuitBreakerStore {

    @Synchronized
    override fun load(): CircuitBreakerState {
        if (!file.exists()) return CircuitBreakerState()
        val lines = try {
            file.readLines().filter { it.isNotBlank() }
        } catch (fault: Exception) {
            return unreadable()
        }
        if (lines.isEmpty()) return CircuitBreakerState()
        val values = lines.mapNotNull { line ->
            val cut = line.indexOf('=')
            if (cut <= 0) {
                null
            } else {
                line.substring(0, cut).trim() to
                    line.substring(cut + 1).trim()
            }
        }.toMap()
        val stampText = values["trippedAtMs"]
        if (stampText.isNullOrEmpty()) {
            return if (values.isEmpty()) {
                unreadable()
            } else {
                CircuitBreakerState()
            }
        }
        val stamp = stampText.toLongOrNull() ?: return unreadable()
        val trigger = values["abortTrigger"]?.let { name ->
            try {
                ReliefTrigger.valueOf(name)
            } catch (fault: Exception) {
                null
            }
        }
        return CircuitBreakerState(
            trippedAtMs = stamp,
            abortReason = unescapeField(values["abortReason"] ?: ""),
            abortTrigger = trigger
        )
    }

    @Synchronized
    override fun save(state: CircuitBreakerState) {
        val text = listOf(
            "trippedAtMs=${state.trippedAtMs?.toString() ?: ""}",
            "abortTrigger=${state.abortTrigger?.name ?: ""}",
            "abortReason=${escapeField(state.abortReason)}"
        ).joinToString("\n") + "\n"
        writeAtomically(file, text)
    }

    private fun unreadable(): CircuitBreakerState =
        CircuitBreakerState(
            trippedAtMs = Long.MAX_VALUE,
            abortReason = "breaker state file unreadable"
        )
}

/** In memory circuit breaker state, handy for tests. */
class InMemoryCircuitBreakerStore(
    initial: CircuitBreakerState = CircuitBreakerState()
) : CircuitBreakerStore {
    private var current: CircuitBreakerState = initial

    @Synchronized
    override fun load(): CircuitBreakerState = current

    @Synchronized
    override fun save(state: CircuitBreakerState) {
        current = state
    }
}
