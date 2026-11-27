package com.novainc.agt.features

import java.net.URI

/**
 * Strict construction and validation for url.open templates.
 *
 * HTTPS alone is not sufficient. The rules, checked at validation time
 * and again on the resolved URL at execution time:
 *
 * - The scheme is exactly "https" and the host is a literal in the
 *   template, fixed at authoring time. Field placeholders ({fieldId})
 *   may appear only in the path and query, never in the scheme, host
 *   or port, so a field value can never alter where the URL points.
 * - No userinfo (no credentials, no '@' in the authority), no
 *   fragment, and a port, if present, must be 1..65535.
 * - Substitution percent-encodes each field value for its component:
 *   everything except unreserved characters (A-Z a-z 0-9 - . _ ~) is
 *   encoded, so a value cannot introduce '/', '?', '#', '@', ':' or
 *   whitespace in any position that changes the URL's structure.
 * - After substitution the resolved URL is re-parsed and must still
 *   have scheme "https", the template's exact host, and no userinfo.
 *   When field values affect the URL, the confirmation sheet shows
 *   the resolved host (the executor's duty, fed by [Resolved.host]).
 */
object UrlTemplate {

    private val PLACEHOLDER = Regex("\\{([^{}]+)\\}")
    private const val UNRESERVED =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    data class Resolved(val url: String, val host: String)

    /** Placeholder field ids referenced by the template, in order. */
    fun placeholders(template: String): List<String> =
        PLACEHOLDER.findAll(template).map { it.groupValues[1] }.toList()

    /** True when any field value can affect the resolved URL. */
    fun usesFields(template: String): Boolean = PLACEHOLDER.containsMatchIn(template)

    /**
     * Validate a template's structure. Returns null when valid, or a
     * human-readable reason. Field-id existence is the validator's
     * concern; this checks shape and URL structure only.
     */
    fun validate(template: String): String? {
        if (template.isEmpty()) return "empty url template"
        if (template.any { it.isWhitespace() || it.isISOControl() }) {
            return "url template contains whitespace or control characters"
        }
        if (template.contains('#')) return "url template must not contain a fragment"
        val schemeEnd = template.indexOf("://")
        if (schemeEnd <= 0) return "url template is not an absolute url"
        if (template.substring(0, schemeEnd) != "https") {
            return "url template scheme is not https"
        }
        // Authority spans from after "://" to the first '/', '?' or end.
        val authStart = schemeEnd + 3
        var authEnd = template.length
        for (i in authStart until template.length) {
            if (template[i] == '/' || template[i] == '?') {
                authEnd = i
                break
            }
        }
        val authority = template.substring(authStart, authEnd)
        if (authority.isEmpty()) return "url template has no host"
        if (authority.contains('{') || authority.contains('}')) {
            return "placeholders are not allowed in the url authority"
        }
        if (authority.contains('@')) return "url template must not contain userinfo"
        for (m in PLACEHOLDER.findAll(template)) {
            if (!FeatureGrammar.SLUG.matches(m.groupValues[1])) {
                return "invalid placeholder name: ${m.groupValues[1]}"
            }
        }
        if (template.contains('{') || template.contains('}')) {
            // Any brace left after well-formed placeholders is malformed.
            val stripped = PLACEHOLDER.replace(template, "")
            if (stripped.contains('{') || stripped.contains('}')) {
                return "malformed placeholder in url template"
            }
        }
        val probe = PLACEHOLDER.replace(template, "p")
        val uri = try {
            URI(probe)
        } catch (e: Exception) {
            return "url template does not parse: ${e.message}"
        }
        if (uri.scheme != "https") return "url template scheme is not https"
        if (uri.host == null) return "url template host is not a valid dns name or ip"
        if (uri.userInfo != null) return "url template must not contain userinfo"
        if (uri.port != -1 && (uri.port < 1 || uri.port > 65535)) {
            return "url template port out of range"
        }
        if (uri.fragment != null) return "url template must not contain a fragment"
        return null
    }

    /** The template's literal host, or null when the template is invalid. */
    fun hostOf(template: String): String? {
        if (validate(template) != null) return null
        val probe = PLACEHOLDER.replace(template, "p")
        return try {
            URI(probe).host
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Substitute field values into a valid template and re-verify the
     * resolved URL. Returns null when a value is missing or the
     * resolved URL fails the execution-time checks.
     */
    fun resolve(template: String, values: Map<String, String>): Resolved? {
        val host = hostOf(template) ?: return null
        var failed = false
        val resolved = PLACEHOLDER.replace(template) { m ->
            val v = values[m.groupValues[1]]
            if (v == null) {
                failed = true
                ""
            } else {
                percentEncode(v)
            }
        }
        if (failed) return null
        val uri = try {
            URI(resolved)
        } catch (e: Exception) {
            return null
        }
        if (uri.scheme != "https") return null
        if (uri.host != host) return null
        if (uri.userInfo != null) return null
        if (uri.fragment != null) return null
        return Resolved(resolved, host)
    }

    /** Percent-encode every byte outside the unreserved set (UTF-8). */
    fun percentEncode(value: String): String {
        val sb = StringBuilder()
        for (b in value.toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xFF).toChar()
            if (UNRESERVED.indexOf(c) >= 0) {
                sb.append(c)
            } else {
                sb.append('%')
                sb.append("%02X".format(b.toInt() and 0xFF))
            }
        }
        return sb.toString()
    }
}
