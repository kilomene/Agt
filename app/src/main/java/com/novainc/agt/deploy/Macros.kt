package com.novainc.agt.deploy

/**
 * One desktop macro pad button (deploy platform, item 31): a
 * name, an icon from the app's own icon vocabulary, and one
 * shell command the button runs in the app's native Linux
 * layer. The record is the button's whole definition; a run's
 * output never lands here, it lands in the macro's run log
 * (see MacroStore).
 *
 * The nullable fields are the established Gson discipline:
 * Gson does not apply Kotlin defaults when it reads a file
 * written before a field existed, so a missing field arrives
 * as null and every read goes through [Macros], which supplies
 * the honest default for each one, exactly as InstanceGroup
 * reads go through InstanceGroups.
 */
data class Macro(
    val id: String,
    val name: String,
    // The icon's name in the spec icon vocabulary (the
    // IconKind names AgtRuntime hands the feature validator).
    // Null on a row written before the icon was recorded;
    // every read goes through Macros.storedIcon.
    val icon: String? = Macros.DEFAULT_ICON,
    // The one shell command the button runs. Null on a damaged
    // or pre-command row; every read goes through
    // Macros.storedCommand.
    val command: String? = "",
    // Who defined this macro: the verified signer of the
    // macro_define job, or empty for a macro defined on the
    // phone itself (the phone owner). The ownership gate for
    // macro_run and macro_list reads it through
    // Macros.storedCreatedBy, with the same Gson tolerance as
    // Deployment.owner.
    val createdBy: String? = "",
    val createdAt: Long = System.currentTimeMillis(),
    // The last define that landed on this name: when it
    // landed. Null on a row that was defined once and never
    // redefined; every read goes through
    // Macros.storedUpdatedAt.
    val updatedAt: Long? = null
)

/**
 * Macro record logic (deploy platform, item 31): the name,
 * icon and command discipline, the tolerant stored-row reads
 * and the define transform. Everything here is pure, the
 * InstanceGroups pattern: the macro store, the macro service
 * and the job plane run exactly this code, and tests exercise
 * it directly.
 */
object Macros {

    /** The same name shape as instance groups, environment
     * profiles and vault secrets: a short label of letters,
     * digits, dot, dash and underscore, never a path. A macro
     * is addressed by name on the job plane, so the name is
     * also the pad's label discipline. */
    private val NAME = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,63}""")

    fun isValidName(name: String): Boolean = NAME.matches(name)

    /** The longest command a macro may carry. A macro is one
     * button press, not a script file: a command longer than
     * this is a program, and programs arrive as deployments,
     * not as pad buttons. */
    const val MAX_COMMAND_LENGTH = 4096

    /** The icon a macro with no recorded (or an unknown) icon
     * reads as: the same default the spec icon lookup falls
     * back to (iconFor's Squares), never a failure. */
    const val DEFAULT_ICON = "Squares"

    /**
     * The closed icon vocabulary: the built in icon names of
     * the spec icon set, the same names AgtRuntime hands the
     * feature validator as its iconNames (IconKind.entries).
     * Kept here as data, the RuntimeCatalog discipline, so the
     * pure record logic and its tests never drag the Compose
     * renderer onto their classpath; the list is IconKind's
     * exactly and grows only when IconKind does.
     */
    val KNOWN_ICONS: Set<String> = setOf(
        "Bolt", "Cloud", "Database", "Shield", "Pulse", "Battery",
        "Storage", "Memory", "Clock", "Console", "Bell", "Flame",
        "Home", "Layers", "Squares", "Lock", "Refresh", "Grid",
        "Plus", "Download", "Cpu", "Thermometer", "Signal", "Send",
        "Chat", "Robot", "Globe", "Gamepad", "Coin", "Gauge",
        "Search", "Key", "Gear", "ChevronLeft", "ChevronRight",
        "ChevronUp", "ChevronDown", "Check", "Upload", "Branch",
        "Play", "Server", "Square", "Close", "Menu",
        "Folder", "File", "FileText", "FilePdf", "Image", "Code",
        "Archive", "Monitor", "Phone"
    )

    fun isKnownIcon(icon: String): Boolean = icon in KNOWN_ICONS

    /**
     * The define discipline, checked in this order so the
     * refusal names the first thing wrong: the name's shape,
     * the icon's membership in the vocabulary, the command's
     * presence and length. Returns the refusal string, or null
     * when the definition may land. The strings are the job
     * plane's own, in the voice of the other record jobs.
     */
    fun validationError(name: String, icon: String, command: String): String? {
        if (!isValidName(name)) return "bad macro name"
        if (!isKnownIcon(icon)) return "unknown icon"
        if (command.isBlank()) return "command missing"
        if (command.length > MAX_COMMAND_LENGTH) return "command too long"
        return null
    }

    /** The icon stored on a row: the recorded name when it is
     * one of the vocabulary, the default otherwise, so a row
     * written by a build with a different icon set still
     * renders as a button and never fails a read. */
    fun storedIcon(m: Macro): String {
        val raw: String? = m.icon
        return if (raw != null && isKnownIcon(raw)) raw else DEFAULT_ICON
    }

    /** The command stored on a row, empty when none was
     * recorded (a macro with no command refuses at define time,
     * so an empty stored command means a damaged row, and a
     * run of it fails plainly rather than running nothing
     * silently). */
    fun storedCommand(m: Macro): String {
        val raw: String? = m.command
        return raw ?: ""
    }

    /** Who defined the macro, with the same Gson tolerance as
     * Deployment.owner: null or blank means the phone owner. */
    fun storedCreatedBy(m: Macro): String {
        val raw: String? = m.createdBy
        return if (raw.isNullOrBlank()) "" else raw
    }

    /** When the last define landed, epoch millis; 0 when none
     * was ever recorded. */
    fun storedUpdatedAt(m: Macro): Long = m.updatedAt ?: 0L

    /**
     * The define transform over an existing row of the same
     * name: the new icon and command land, the id, the
     * original creator and the creation time stand, and the
     * update stamp moves. Pure: the caller saves the returned
     * row.
     */
    fun redefined(m: Macro, icon: String, command: String, now: Long): Macro =
        m.copy(icon = icon, command = command, updatedAt = now)
}
