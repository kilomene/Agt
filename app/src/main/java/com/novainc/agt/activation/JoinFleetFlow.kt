package com.novainc.agt.activation

/**
 * Pure Join fleet guided flow decisions.
 *
 * Cartoon order is the contract. Scan one is face to face:
 * fleet phone shows its code and mother scans it. Scan two
 * is face to face the other way: mother shows enrollment
 * code and fleet phone scans it. Only after enrollment is
 * stored does the fleet phone ask out through normal
 * internet. Phoenix then creates that phone own tunnel, DNS
 * record and Firebase key, sealed answer returns, and only
 * then cloudflared opens the tunnel. Tunnel is the result
 * of joining, never the road needed to scan or ask.
 *
 * Button order on a Universal phone with no own hostname
 * never depends on the local peers list. A mother can know
 * the fleet phone while the fleet phone local list is still
 * empty, and swapping buttons for that reason sent the
 * owner in a loop. Order stays 1 then 2 every time.
 */
object JoinFleetFlow {

    enum class Action {
        SHOW_MY_CODE_TO_MOTHER,
        SCAN_ENROLLMENT_FROM_MOTHER,
        SCAN_FLEET_PHONE_CODE,
        SHOW_MY_CODE,
        SCAN_PEER_CODE
    }

    data class HomePlan(
        val title: String,
        val primaryAction: Action,
        val primaryLabel: String,
        val secondaryAction: Action,
        val secondaryLabel: String,
        val tertiaryAction: Action? = null,
        val tertiaryLabel: String? = null
    )

    const val SHOW_NEXT_LABEL =
        "Mother scanned it. Scan mother code now"

    fun homePlan(
        motherFlavor: Boolean,
        enrolled: Boolean,
        ownHostnamePresent: Boolean,
        hasFamilyPeer: Boolean
    ): HomePlan {
        // hasFamilyPeer is accepted on purpose and ignored
        // for order. Local peer knowledge must never swap
        // the two scans on the joining phone.
        if (motherFlavor || ownHostnamePresent) {
            return HomePlan(
                title = if (motherFlavor) {
                    "Mother phone. Two scans in order"
                } else {
                    "This phone is in the fleet"
                },
                primaryAction = Action.SCAN_FLEET_PHONE_CODE,
                primaryLabel = "1 Scan fleet phone code",
                secondaryAction = Action.SHOW_MY_CODE,
                secondaryLabel = "Show my code"
            )
        }
        return HomePlan(
            title = if (enrolled) {
                "Enrollment stored on this phone"
            } else {
                "Join this phone to the fleet. " +
                    "Two scans in order"
            },
            primaryAction = Action.SHOW_MY_CODE_TO_MOTHER,
            primaryLabel = "1 Show my code to mother",
            secondaryAction =
                Action.SCAN_ENROLLMENT_FROM_MOTHER,
            secondaryLabel =
                "2 Scan enrollment code from mother",
            tertiaryAction = Action.SCAN_PEER_CODE,
            tertiaryLabel = "Scan a peer code"
        )
    }

    /**
     * Next action after a Universal phone shows its code.
     * Mother flavor and a phone already in the fleet never
     * offer scan enrollment as their own next step.
     */
    fun showNextAction(
        motherFlavor: Boolean,
        ownHostnamePresent: Boolean
    ): Action? =
        if (motherFlavor || ownHostnamePresent) {
            null
        } else {
            Action.SCAN_ENROLLMENT_FROM_MOTHER
        }

    fun refusedRetryLabel(enrollRetry: Boolean): String =
        if (enrollRetry) {
            "Scan fresh mother code"
        } else {
            "Scan again"
        }

    /**
     * Readback proof after accept writes settings. Every
     * field must match exactly and the stale job pointer
     * must be cleared before anyone may say enrollment is
     * stored.
     */
    fun enrollmentStoredReadback(
        expectedInvite: String,
        expectedMotherFingerprint: String,
        storedInvite: String?,
        storedMotherFingerprint: String?,
        storedState: String?,
        storedJobId: String?,
        storedNonce: String?
    ): Boolean =
        storedInvite == expectedInvite &&
            storedMotherFingerprint ==
            expectedMotherFingerprint &&
            storedState == "enrolled" &&
            storedJobId.isNullOrBlank() &&
            storedNonce.isNullOrBlank()

    fun shouldShowRetry(
        enrolled: Boolean,
        stateName: String,
        jobId: String?
    ): Boolean =
        enrolled || stateName == "ERROR" ||
            !jobId.isNullOrBlank()
}
