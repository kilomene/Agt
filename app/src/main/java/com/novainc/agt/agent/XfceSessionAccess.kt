package com.novainc.agt.agent

import com.novainc.agt.core.AgentKey

/**
 * Scoped XFCE viewer access. An admitted agent reads only its own
 * permanent viewer link and session status, the main agent reads
 * any agent, and a payload naming another agent grants nothing.
 * Identity comes from the verified signer, never the payload.
 */
object XfceSessionAccess {
    data class Decision(val agent: String?, val error: String?)

    fun decide(signerId: String, role: String, requested: String): Decision {
        val target = requested.ifEmpty { signerId }
        if (target.isEmpty()) return Decision(null, "unknown agent")
        if (role == AgentKey.ROLE_MAIN) return Decision(target, null)
        if (signerId.isEmpty()) return Decision(null, "unknown agent")
        if (target != signerId) {
            return Decision(null, "xfce session is scoped to your own agent")
        }
        return Decision(target, null)
    }
}
