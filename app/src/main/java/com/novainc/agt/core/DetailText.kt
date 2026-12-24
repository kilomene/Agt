package com.novainc.agt.core

/**
 * Owner facing detail text hygiene, pure and unit tested.
 *
 * Leg details are built by joining per binary check
 * details, and two checks can carry the same sentence.
 * Joined raw, the home screen showed the not shipped
 * paragraph twice back to back. Dedupe drops identical
 * sentences, keeping first occurrence order, and caps the
 * length so one leg detail can never flood the card.
 */
object DetailText {

    const val MAX_LENGTH = 240

    private val WHITESPACE = Regex("\\s+")
    private val SENTENCE_BREAK = Regex("\\s*;\\s*|(?<=\\.)\\s+")

    /** Identical sentences once, length capped. */
    fun dedupe(text: String, maxLength: Int = MAX_LENGTH): String {
        val normalized = text.replace(WHITESPACE, " ").trim()
        if (normalized.isEmpty()) return ""
        val unique = LinkedHashMap<String, String>()
        for (segment in normalized.split(SENTENCE_BREAK)) {
            val sentence = segment.trim().trimEnd('.', ';').trim()
            if (sentence.isEmpty()) continue
            val key = sentence.lowercase()
            if (!unique.containsKey(key)) unique[key] = sentence
        }
        if (unique.isEmpty()) return ""
        return cap(unique.values.joinToString(". ") + ".", maxLength)
    }

    /** Hard length cap with an ellipsis marker. */
    fun cap(text: String, maxLength: Int = MAX_LENGTH): String {
        if (maxLength <= 0 || text.length <= maxLength) return text
        if (maxLength == 1) return "…"
        return text.take(maxLength - 1).trimEnd() + "…"
    }
}
