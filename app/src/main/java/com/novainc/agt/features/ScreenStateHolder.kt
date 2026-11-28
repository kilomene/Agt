package com.novainc.agt.features

/**
 * The per-screen UI state holder for feature screens and shell
 * screens (P1.4, P2.4). Pure Kotlin, no Compose, so the state
 * lifecycle is unit testable.
 *
 * State is keyed by (ownerId, specVersion), where ownerId is the
 * feature id or "screen:<id>". [bind] is called whenever the
 * screen observes its owner: when the key differs from the key the
 * current state was built for, field values are rebuilt from the
 * new owner's field initials and the sensitive value, the pending
 * prepared action and the message are cleared. When the key is
 * unchanged, in-progress typing is preserved exactly.
 *
 * There is deliberately no isEmpty shortcut: field initialization
 * is a function of screen identity, never of whether the previous
 * screen happened to leave values behind, so a field id that
 * collides across two screens can never carry a value across.
 *
 * [onOwnerDisabled] clears the sensitive value and the pending
 * action the moment the owner becomes invisible or disabled.
 * Nothing here is restored implicitly afterwards: after a disable
 * and re-enable, no sensitive value or pending confirmation is
 * shown until the user taps again and a new action is prepared.
 *
 * Nothing in this holder is persisted, logged or telemetered.
 */
class ScreenStateHolder {

    /** The owner the current state was built for, or null. */
    var ownerId: String? = null
        private set

    /** The spec version the current state was built for. */
    var specVersion: Long = Long.MIN_VALUE
        private set

    var fieldValues: Map<String, String> = emptyMap()
        private set

    /** A sensitive capability result, display only. */
    var sensitive: String? = null

    /** The immutable action awaiting confirmation, if any. */
    var pending: ActionExecutor.PreparedAction? = null

    var message: String? = null
    var messageIsError: Boolean = false

    /**
     * Bind the holder to (ownerId, specVersion). Returns true when
     * the key changed and the state was rebuilt from
     * [fieldInitials]; false when the key is unchanged and the
     * current state (including in-progress typing) is preserved.
     */
    fun bind(
        ownerId: String,
        specVersion: Long,
        fieldInitials: Map<String, String>
    ): Boolean {
        if (this.ownerId == ownerId && this.specVersion == specVersion) {
            return false
        }
        this.ownerId = ownerId
        this.specVersion = specVersion
        fieldValues = fieldInitials.toMap()
        sensitive = null
        pending = null
        message = null
        messageIsError = false
        return true
    }

    /** Record one field edit. */
    fun setField(id: String, value: String) {
        fieldValues = fieldValues + (id to value)
    }

    /** Replace all field values (the screens mirror their Compose
     * state through this after a rebuild or an edit). */
    fun setFieldValues(values: Map<String, String>) {
        fieldValues = values.toMap()
    }

    /**
     * The owner just became invisible or disabled: the sensitive
     * value and any pending confirmation die immediately. Field
     * values are left in place but unreachable, because the next
     * [bind] for a visible owner either rebuilds on a key change
     * or, for the same key, still finds sensitive and pending
     * already cleared here.
     */
    fun onOwnerDisabled() {
        sensitive = null
        pending = null
    }

    /** Clear the message only (for example after it is shown). */
    fun clearMessage() {
        message = null
        messageIsError = false
    }
}
