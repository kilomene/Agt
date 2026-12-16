package com.novainc.agt.agent

import com.novainc.agt.core.Deployment

/**
 * Owner ruling 2026 12 16: an admitted agent sees its own
 * deployments and its own log completely, including secret values
 * it placed there itself. It never sees another agent deployment
 * or log. Main admin sees all. Verified signer decides, payload
 * naming grants nothing.
 */
object AgentLogAccess {
    fun visible(
        callerAgentId: String,
        callerRole: String,
        deployments: List<Deployment>
    ): List<Deployment> = deployments.filter {
        it.deletedAt == null &&
            AgentOwnership.canAccess(callerAgentId, callerRole, it)
    }

    data class Page(
        val text: String,
        val offset: Int,
        val totalChars: Int,
        val nextOffset: Int
    )

    /**
     * Live tail follow semantics for the signed job road: return
     * the last lines complete and unredacted, with nextOffset at
     * the end of the log, so the owner polls offset for new live
     * lines only. Same ownership gate as the complete read.
     */
    fun tail(text: String, lines: Int): Page {
        if (lines <= 0) return page(text, 0, 0)
        var seen = 0
        var start = text.length
        while (start > 0) {
            start--
            if (text[start] == '\n') {
                seen++
                if (seen > lines) { start++; break }
            }
        }
        if (seen <= lines) start = 0
        return Page(text.substring(start), start, text.length, -1)
    }

    /** Complete by default. Offset and limit only page the same
     * complete text, never redact or drop lines. */
    fun page(text: String, offset: Int, limit: Int): Page {
        val start = offset.coerceIn(0, text.length)
        val end = if (limit <= 0) text.length
            else minOf(text.length, start + limit)
        return Page(
            text = text.substring(start, end),
            offset = start,
            totalChars = text.length,
            nextOffset = if (end < text.length) end else -1
        )
    }
}
