package com.novainc.agt.features

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader

/** A document that strict parsing refuses: malformed JSON, a duplicate
 * key at any level, or a number that is not an integer in range. */
class StrictJsonException(message: String) : Exception(message)

/**
 * Strict JSON parsing for feature specs, built on Gson's streaming
 * reader. Plain Gson parsing is not safe for signed documents: it
 * silently keeps the last of duplicate keys and accepts floats and
 * exponent forms whose canonical rendering is not stable. This parser
 * rejects, with [StrictJsonException]:
 *
 * - malformed JSON and trailing content after the root value;
 * - duplicate keys in any object, at any depth;
 * - any number that is not a plain integer literal (no fraction, no
 *   exponent, no leading zeros) or whose absolute value exceeds 2^53;
 * - nesting deeper than [MAX_DEPTH].
 *
 * Accepted numbers are stored as Long primitives, so the canonical
 * form (see [FeatureVerifier]) renders them exactly.
 */
object StrictJson {
    private const val MAX_DEPTH = 100
    private val INT_LITERAL = Regex("^-?(0|[1-9][0-9]*)$")

    fun parse(text: String): JsonElement {
        try {
            val reader = JsonReader(StringReader(text))
            reader.isLenient = false
            val el = readValue(reader, 0)
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw StrictJsonException("trailing content after root value")
            }
            return el
        } catch (e: StrictJsonException) {
            throw e
        } catch (e: Exception) {
            // Gson's own parse failures are strict rejections too.
            throw StrictJsonException("malformed json: ${e.message}")
        }
    }

    /** Parse and require a JSON object at the root, as specs demand. */
    fun parseObject(text: String): JsonObject {
        val el = parse(text)
        if (!el.isJsonObject) throw StrictJsonException("root is not an object")
        return el.asJsonObject
    }

    private fun readValue(reader: JsonReader, depth: Int): JsonElement {
        if (depth > MAX_DEPTH) throw StrictJsonException("nesting too deep")
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                val obj = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (obj.has(key)) {
                        throw StrictJsonException("duplicate key: $key")
                    }
                    obj.add(key, readValue(reader, depth + 1))
                }
                reader.endObject()
                obj
            }
            JsonToken.BEGIN_ARRAY -> {
                val arr = JsonArray()
                reader.beginArray()
                while (reader.hasNext()) {
                    arr.add(readValue(reader, depth + 1))
                }
                reader.endArray()
                arr
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> JsonPrimitive(parseInteger(reader.nextString()))
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                JsonNull.INSTANCE
            }
            else -> throw StrictJsonException("unexpected token: ${reader.peek()}")
        }
    }

    private fun parseInteger(literal: String): Long {
        if (!INT_LITERAL.matches(literal)) {
            throw StrictJsonException("non-integer number: $literal")
        }
        val v = literal.toLongOrNull()
            ?: throw StrictJsonException("integer out of range: $literal")
        if (v > FeatureGrammar.MAX_ABS_INT || v < -FeatureGrammar.MAX_ABS_INT) {
            throw StrictJsonException("integer beyond 2^53: $literal")
        }
        return v
    }
}
