package com.novainc.agt.activation

/**
 * Live provisioning stage words for the owner screens.
 *
 * This file is pure Kotlin so stage names, safe error words
 * and retry choices can be tested without an Android phone.
 * It never carries a token, invite, password, private key or
 * raw server body. A failure is named by stage plus either
 * an HTTP code or a safe error class word.
 */
object ProvisioningProgress {

    enum class Stage(val label: String) {
        DORMANT_NO_ENROLLMENT("Dormant. No enrollment stored"),
        ENROLLMENT_STORED("Enrollment stored"),
        BUILD_CONFIGURATION("Build configuration"),
        CREDENTIAL_KEY("Credential key"),
        CREDENTIAL_KEY_READY("Credential key ready"),
        CREDENTIAL_KEY_FAILED("Credential key failed"),
        SIGNING_REQUEST("Signing request"),
        INTAKE_HOST_ENSURE("Intake host ensure"),
        JOB_INSERT("Job insert"),
        JOB_FILED("Job filed"),
        POLLING("Polling provisioner"),
        ANSWER_VERIFY("Answer verify"),
        BUNDLE_APPLIED("Bundle applied"),
        ACTIVE("Active"),
        MOTHER_READY("Mother ready")
    }

    data class Snapshot(
        val stage: Stage = Stage.DORMANT_NO_ENROLLMENT,
        val detail: String = "",
        val lastError: String? = null,
        val jobId: String? = null,
        val pollingStatus: String? = null
    ) {
        val shortJobId: String?
            get() = jobId?.takeIf { it.isNotBlank() }?.take(8)
    }

    enum class RetryAction {
        RESUME_PENDING_JOB,
        FILE_NEW_REQUEST,
        ALREADY_RUNNING,
        NO_ENROLLMENT,
        LOOP_NOT_STARTED
    }

    /**
     * Retry never cancels work that may already have filed a
     * job. A stored pending pointer resumes that same job. A
     * live registering or polling loop is left alone. Only a
     * stopped or error loop with enrollment stored starts a
     * fresh round.
     */
    fun retryAction(
        hasEnrollment: Boolean,
        pendingJobId: String?,
        pendingNonce: String?,
        loopStarted: Boolean,
        loopActive: Boolean,
        stateName: String
    ): RetryAction {
        if (!loopStarted) return RetryAction.LOOP_NOT_STARTED
        val hasPending = !pendingJobId.isNullOrBlank() &&
            !pendingNonce.isNullOrBlank()
        if (loopActive &&
            (stateName == "REGISTERING" || stateName == "PENDING")
        ) {
            return RetryAction.ALREADY_RUNNING
        }
        if (hasPending) return RetryAction.RESUME_PENDING_JOB
        if (!hasEnrollment) return RetryAction.NO_ENROLLMENT
        return RetryAction.FILE_NEW_REQUEST
    }

    /**
     * Safe failure words. Only an HTTP code already named in
     * the fixed intake error shape is copied. Every other
     * failure uses the exception class name with unsafe
     * characters removed. The raw message is never shown.
     */
    fun safeError(stage: Stage, error: Throwable): String {
        val httpCode = Regex(
            "^fleet service HTTP ([0-9]{3})$"
        ).matchEntire(error.message?.trim().orEmpty())
            ?.groupValues?.get(1)
        val safeClass = error.javaClass.simpleName
            .filter { it.isLetterOrDigit() || it == '_' }
            .ifBlank { "UnknownError" }
        return if (httpCode != null) {
            "${stage.label} failed with HTTP $httpCode."
        } else {
            "${stage.label} failed with $safeClass."
        }
    }

    fun namedError(stage: Stage, safeName: String): String {
        val clean = safeName
            .filter { it.isLetterOrDigit() || it == '_' }
            .ifBlank { "UnknownError" }
        return "${stage.label} failed with $clean."
    }

    fun statusText(stateName: String, snapshot: Snapshot): String {
        val lines = mutableListOf<String>()
        lines += "State: ${plainState(stateName)}"
        lines += "Stage: ${snapshot.stage.label}"
        snapshot.shortJobId?.let { lines += "Job: $it" }
        snapshot.pollingStatus
            ?.takeIf { it.isNotBlank() }
            ?.let { lines += "Polling status: ${plainStatus(it)}" }
        snapshot.detail
            .takeIf { it.isNotBlank() }
            ?.let { lines += it }
        snapshot.lastError
            ?.takeIf { it.isNotBlank() }
            ?.let { lines += "Last error: $it" }
        return lines.joinToString("\n")
    }

    private fun plainState(stateName: String): String =
        when (stateName) {
            "DORMANT" -> "Dormant"
            "REGISTERING" -> "Registering"
            "PENDING" -> "Pending"
            "ACTIVE" -> "Active"
            "ERROR" -> "Error"
            else -> stateName
                .lowercase()
                .replaceFirstChar { it.uppercaseChar() }
        }

    private fun plainStatus(status: String): String =
        status.filter { it.isLetterOrDigit() || it == ' ' }
            .trim()
            .ifBlank { "unknown" }
}
