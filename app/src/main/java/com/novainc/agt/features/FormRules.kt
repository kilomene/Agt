package com.novainc.agt.features

/**
 * Form validation (GRAMMAR-GEN2 section 6): one pure function the
 * renderer uses to show per-field errors live and the executor
 * uses to gate a form.submit at prepare time, so what the user
 * sees and what executes can never disagree. Returns a map of
 * field id to error text; empty means the form is valid.
 */
object FormRules {

    fun validate(
        form: FormNode,
        values: Map<String, String>
    ): Map<String, String> {
        val errors = mutableMapOf<String, String>()
        for (field in ActionWalk.fieldsIn(form.children)) {
            val error = validateField(field, values[field.id] ?: "")
            if (error != null) errors[field.id] = error
        }
        return errors
    }

    fun validateField(field: FeatureNode.Field, raw: String): String? {
        val extras = field.extras
        val value = raw.trim()
        fun fail(default: String): String = extras?.errorText ?: default
        if (extras?.required == true && value.isEmpty()) {
            return fail("${field.label} is required")
        }
        if (value.isEmpty()) return null
        if (extras != null) {
            if (extras.minLen != null && value.length < extras.minLen) {
                return fail("${field.label} is too short")
            }
            if (extras.maxLen != null && value.length > extras.maxLen) {
                return fail("${field.label} is too long")
            }
            if (extras.pattern != null) {
                val regex = try {
                    Regex(extras.pattern)
                } catch (e: Exception) {
                    null
                }
                if (regex != null && !regex.matches(value)) {
                    return fail("${field.label} has the wrong shape")
                }
            }
            if (extras.options.isNotEmpty() &&
                field.kind in setOf("select", "radio") &&
                value !in extras.options
            ) {
                return fail("${field.label} is not one of the choices")
            }
            if (extras.options.isNotEmpty() && field.kind == "multiSelect") {
                val chosen = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (chosen.any { it !in extras.options }) {
                    return fail("${field.label} has a choice that does not exist")
                }
            }
        }
        if (field.kind in setOf("number", "slider", "stepper")) {
            val number = value.toDoubleOrNull()
                ?: return fail("${field.label} must be a number")
            if (extras?.min != null && number < extras.min) {
                return fail("${field.label} is below its minimum")
            }
            if (extras?.max != null && number > extras.max) {
                return fail("${field.label} is above its maximum")
            }
        }
        if (field.kind == "slug" && !FeatureGrammar.SLUG.matches(value)) {
            return fail("${field.label} must be a slug")
        }
        if (field.kind == "envRows") {
            // Grammar generation 4: the value is a JSON object of
            // strings. Bounds: at most 64 rows, keys are
            // environment names of at most 64 chars, values at
            // most 2048 chars, and a duplicate key in the raw
            // text is an error, never a silent overwrite.
            val obj = try {
                com.google.gson.JsonParser.parseString(value).asJsonObject
            } catch (e: Exception) {
                return fail("${field.label} is not a valid environment")
            }
            if (obj.size() > 64) {
                return fail("${field.label} has too many rows")
            }
            val keyPattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
            val rawKeys = Regex("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:")
                .findAll(value).map { it.groupValues[1] }.toList()
            if (rawKeys.size != obj.size()) {
                return fail("${field.label} has a duplicate key")
            }
            for ((key, entry) in obj.entrySet()) {
                if (!keyPattern.matches(key) || key.length > 64) {
                    return fail("${field.label} has a bad variable name: $key")
                }
                if (!entry.isJsonPrimitive || !entry.asJsonPrimitive.isString) {
                    return fail("${field.label} values must be text")
                }
                if (entry.asString.length > 2048) {
                    return fail("${field.label} has a value that is too long")
                }
            }
        }
        return null
    }
}

/**
 * The pure list-order logic shared by the native Deploy list and
 * spec list nodes (GRAMMAR-GEN2 section 8). A stored order is a
 * plain list of row ids; [applied] renders the current ids in
 * stored order with unknown ids appended in their natural order,
 * and the mutations return the new stored order (always the full
 * applied list, so it stays stable as rows come and go).
 */
object OrderLogic {

    fun applied(order: List<String>, ids: List<String>): List<String> {
        val present = ids.toSet()
        val head = order.filter { it in present }.distinct()
        val seen = head.toSet()
        return head + ids.filter { it !in seen }
    }

    fun moved(
        order: List<String>,
        ids: List<String>,
        id: String,
        direction: Int
    ): List<String> {
        val current = applied(order, ids).toMutableList()
        val index = current.indexOf(id)
        if (index < 0) return current
        val target = index + direction
        if (target !in current.indices) return current
        val item = current.removeAt(index)
        current.add(target, item)
        return current
    }

    fun dragged(
        order: List<String>,
        ids: List<String>,
        fromIndex: Int,
        toIndex: Int
    ): List<String> {
        val current = applied(order, ids).toMutableList()
        if (fromIndex !in current.indices || toIndex !in current.indices) {
            return current
        }
        if (fromIndex == toIndex) return current
        val item = current.removeAt(fromIndex)
        current.add(toIndex, item)
        return current
    }
}
