package com.novainc.agt.activation

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.novainc.agt.BuildConfig
import com.novainc.agt.agent.DeviceIdentity
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtSettings
import com.novainc.agt.core.AgtStore
import com.novainc.agt.core.BuildGuard
import com.novainc.agt.legs.FirebaseLeg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * The automatic provisioning loop: this node registering and
 * renewing itself with the Phoenix provisioner.
 *
 * Nobody enters a secret on any phone. The owner step is scan
 * and approve only: the mother phone scans the joining phone
 * code, confirms family trust, and shows back a one time
 * enrollment code bound to that phone. The joining phone
 * scans it, confirms the mother fingerprint, and from there
 * everything is automatic. This client signs a provisioning
 * request with the fleet identity, leaves it as a job for the
 * provisioner host row in the Supabase jobs intake, and polls
 * that same job until Phoenix answers. Phoenix links this
 * node own Cloudflare tunnel and DNS record, Cloudflare
 * carrying Tunnel and DNS only with no Worker in the road,
 * mints this node own Firebase key, and seals both secrets to
 * the P256 credential key this phone generated once. The
 * answer is Phoenix signed, and nothing is stored until the
 * signature, the seal and every field check pass. Renewal is
 * the same signed request, so the Firebase key refreshes
 * itself for the life of the node.
 *
 * The pending job id and request nonce persist in settings
 * the moment the job lands, so a restart resumes polling the
 * same job instead of filing a duplicate request. The loop
 * always starts. With no enrollment stored it stays dormant
 * and says plainly to scan an enrollment code. When the
 * fleet service cannot be reached it retries on its own and
 * says so plainly, while deployments already running on this
 * phone keep running through its own tunnel. The loop never
 * logs a token value, and a refused answer stores nothing.
 */
class NodeActivationClient(
    private val store: AgtStore,
    private val identity: DeviceIdentity,
    private val deviceId: () -> String,
    private val onBundle: (NodeActivation.Answer) -> Unit
) {
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(
        NodeActivation.State.DORMANT
    )
    val state: StateFlow<NodeActivation.State> = _state

    private val _detail = MutableStateFlow(DORMANT_DETAIL)
    val detail: StateFlow<String> = _detail

    private val _progress = MutableStateFlow(
        ProvisioningProgress.Snapshot(detail = DORMANT_DETAIL)
    )
    val progress: StateFlow<ProvisioningProgress.Snapshot> =
        _progress

    private var loop: Job? = null
    private var loopScope: CoroutineScope? = null

    /** The mother public key this phone pinned at enrollment,
     * or, on a phone enrolled before that field existed, the
     * inviter key inside the stored invite. Used only to pin
     * which mother a later enrollment code may come from.
     * Provisioning answers verify against the baked Phoenix
     * trust key, never against this. */
    private fun storedMotherPublicKey(
        settings: AgtSettings
    ): String? {
        settings.activationMotherPublicKey
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val invite = settings.activationInvite ?: return null
        return try {
            JsonParser.parseString(invite).asJsonObject
                .get("inviterPublicKey")
                ?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    /** True when automatic provisioning can run or already
     * stands: this phone is the mother, it already holds its
     * own fleet place, or an enrollment is stored and the
     * provisioner road is open. False names the one owner
     * step left, scan an enrollment code. No secret entry
     * stands behind this either way. */
    fun gateReady(): Boolean = gateReady(store.loadSettings())

    private fun gateReady(settings: AgtSettings): Boolean {
        if (motherSelf(settings)) return true
        val active = !settings.nodeFamilyId.isNullOrBlank() &&
            NodeActivation.isNodeHostname(settings.nodeTunnelHostname)
        return active ||
            !settings.activationInvite.isNullOrBlank() ||
            !settings.fleetProvisionJobId.isNullOrBlank() ||
            settings.activationState == "enrolled" ||
            settings.activationState == "pending" ||
            settings.activationState == "active"
    }

    /** This phone stands as the mother and does not register
     * itself as a fleet member: the owner flavor phone, or a
     * phone carrying the legacy mother role marker. A mother
     * that already holds a fleet place of its own still
     * renews below like any fleet phone. */
    private fun motherSelf(settings: AgtSettings): Boolean =
        BuildConfig.FLAVOR_NAME == BuildGuard.FLAVOR_REDMI10C ||
            settings.motherGateEnabled == true

    fun fingerprint(): String =
        NodeActivation.fingerprint(identity.publicKeyBytes())

    private fun setProgress(
        stage: ProvisioningProgress.Stage,
        detail: String,
        state: NodeActivation.State? = null,
        lastError: String? = _progress.value.lastError,
        jobId: String? = _progress.value.jobId,
        pollingStatus: String? = _progress.value.pollingStatus
    ) {
        if (state != null) _state.value = state
        _detail.value = detail
        _progress.value = ProvisioningProgress.Snapshot(
            stage = stage,
            detail = detail,
            lastError = lastError,
            jobId = jobId,
            pollingStatus = pollingStatus
        )
    }

    private fun failProgress(
        stage: ProvisioningProgress.Stage,
        detail: String,
        lastError: String,
        jobId: String? = _progress.value.jobId,
        pollingStatus: String? = _progress.value.pollingStatus
    ) {
        setProgress(
            stage = stage,
            detail = detail,
            state = NodeActivation.State.ERROR,
            lastError = lastError,
            jobId = jobId,
            pollingStatus = pollingStatus
        )
    }

    /**
     * Owner retry from Join fleet. A pending pointer resumes
     * the same job. A live registering or polling round is
     * left alone, so retry cannot cancel an insert whose job
     * pointer has not landed yet and cannot file a duplicate.
     */
    fun retryNow(): Boolean {
        val settings = store.loadSettings()
        val pendingJobId = settings.fleetProvisionJobId
            ?.takeIf { it.isNotBlank() }
        val pendingNonce = settings.fleetProvisionNonce
            ?.takeIf { it.isNotBlank() }
        val hasEnrollment =
            !settings.activationInvite.isNullOrBlank() ||
                settings.activationState == "enrolled" ||
                settings.activationState == "pending"
        val scopeActive = loopScope?.let { scope ->
            scope.coroutineContext[Job]?.isActive ?: true
        } ?: false
        val action = ProvisioningProgress.retryAction(
            hasEnrollment = hasEnrollment,
            pendingJobId = pendingJobId,
            pendingNonce = pendingNonce,
            loopStarted = scopeActive,
            loopActive = loop?.isActive == true,
            stateName = _state.value.name
        )
        return when (action) {
            ProvisioningProgress.RetryAction.ALREADY_RUNNING -> true
            ProvisioningProgress.RetryAction.LOOP_NOT_STARTED -> {
                failProgress(
                    stage = if (hasEnrollment) {
                        ProvisioningProgress.Stage.ENROLLMENT_STORED
                    } else {
                        ProvisioningProgress.Stage
                            .DORMANT_NO_ENROLLMENT
                    },
                    detail = "Retry could not start because " +
                        "the provisioning loop is not running " +
                        "in this app process. Close and reopen " +
                        "AGT, then open Join fleet again. No " +
                        "secret needs to be entered.",
                    lastError = ProvisioningProgress.namedError(
                        ProvisioningProgress.Stage.ENROLLMENT_STORED,
                        "LoopNotStarted"
                    ),
                    jobId = pendingJobId,
                    pollingStatus = null
                )
                false
            }
            ProvisioningProgress.RetryAction.NO_ENROLLMENT -> {
                setProgress(
                    stage = ProvisioningProgress.Stage
                        .DORMANT_NO_ENROLLMENT,
                    detail = DORMANT_DETAIL,
                    state = NodeActivation.State.DORMANT,
                    jobId = null,
                    pollingStatus = null
                )
                false
            }
            ProvisioningProgress.RetryAction.RESUME_PENDING_JOB -> {
                setProgress(
                    stage = ProvisioningProgress.Stage.POLLING,
                    detail = "Retry requested. This phone " +
                        "will resume the same provisioning " +
                        "job and will not file a duplicate.",
                    state = NodeActivation.State.PENDING,
                    jobId = pendingJobId,
                    pollingStatus = "checking"
                )
                loopScope?.let { start(it) }
                true
            }
            ProvisioningProgress.RetryAction.FILE_NEW_REQUEST -> {
                setProgress(
                    stage = ProvisioningProgress.Stage
                        .ENROLLMENT_STORED,
                    detail = "Retry requested. Enrollment " +
                        "is stored and automatic provisioning " +
                        "is starting again. No secret needs " +
                        "to be entered.",
                    state = NodeActivation.State.REGISTERING,
                    jobId = null,
                    pollingStatus = null
                )
                loopScope?.let { start(it) }
                true
            }
        }
    }

    /** Start the loop. It always starts: dormant with a plain
     * scan an enrollment code detail until enrollment is
     * stored, retrying plainly while the fleet service is
     * unreachable, and renewing on its own once this phone
     * stands in the fleet. */
    fun start(scope: CoroutineScope) {
        loopScope = scope
        loop?.cancel()
        loop = scope.launch(Dispatchers.IO) {
            var failureMs = NodeActivation.FAILURE_FIRST_MS
            while (isActive) {
                val sleepMs = try {
                    val outcome = runOnce()
                    failureMs = NodeActivation.FAILURE_FIRST_MS
                    outcome
                } catch (e: Exception) {
                    val failedStage = when (
                        _progress.value.stage
                    ) {
                        ProvisioningProgress.Stage.CREDENTIAL_KEY ->
                            ProvisioningProgress.Stage
                                .CREDENTIAL_KEY_FAILED
                        else -> _progress.value.stage
                    }
                    val safeError = ProvisioningProgress
                        .safeError(failedStage, e)
                    failProgress(
                        stage = failedStage,
                        detail = "Automatic provisioning " +
                            "stopped at ${failedStage.label}. " +
                            "$safeError This phone keeps " +
                            "retrying on its own, and " +
                            "deployments already running here " +
                            "keep running through its own " +
                            "tunnel. Tap Retry provisioning " +
                            "now in Join fleet to try at once. " +
                            "No secret needs to be entered.",
                        lastError = safeError
                    )
                    val wait = failureMs
                    failureMs = NodeActivation.nextFailureMs(failureMs)
                    wait
                }
                delay(sleepMs)
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    /** One provisioning or renewal round. Returns how long the
     * loop may sleep before the next round. Throws only on
     * transport failure, which the loop turns into backoff. */
    fun runOnce(): Long {
        val settings = store.loadSettings()
        val nowMs = System.currentTimeMillis()
        val expiryMs = settings.firebaseToken
            .takeIf { it.isNotBlank() }
            ?.let { FirebaseLeg.tokenExpiryMs(it) }
        val alreadyActive = !settings.nodeFamilyId.isNullOrBlank() &&
            NodeActivation.isNodeHostname(settings.nodeTunnelHostname)
        val needKey = NodeActivation.firebaseNeedsRenewal(
            settings.firebaseToken, expiryMs, nowMs
        )
        val needTunnel = NodeActivation.needsTunnelToken(
            settings.nodeTunnelToken, settings.nodeTunnelHostname
        )
        if (alreadyActive && !needKey && !needTunnel) {
            setProgress(
                stage = ProvisioningProgress.Stage.ACTIVE,
                detail = activeDetail(settings.nodeTunnelHostname),
                state = NodeActivation.State.ACTIVE,
                lastError = null,
                jobId = null,
                pollingStatus = null
            )
            val expiresAtSec = (expiryMs ?: nowMs) / 1000
            return NodeActivation.activeSleepMs(expiresAtSec, nowMs)
        }

        if (motherSelf(settings) && !alreadyActive) {
            // The mother stands separate with its own tunnel
            // and address and never registers itself. Adding a
            // fleet phone is scan and approve only, and the
            // Phoenix provisioner does the rest automatically.
            // The loop stays awake on a slow check so a
            // settings change is picked up without a restart.
            setProgress(
                stage = ProvisioningProgress.Stage.MOTHER_READY,
                detail = MOTHER_READY_DETAIL,
                state = NodeActivation.State.ACTIVE,
                lastError = null,
                jobId = null,
                pollingStatus = null
            )
            return NodeActivation.PENDING_POLL_MS
        }

        val pendingJobId = settings.fleetProvisionJobId
            ?.takeIf { it.isNotBlank() }
        val pendingNonce = settings.fleetProvisionNonce
            ?.takeIf { it.isNotBlank() }
        val inviteJson = canonicalInviteJson(settings.activationInvite)
        val enrolled = inviteJson != null ||
            settings.activationState == "enrolled" ||
            settings.activationState == "pending" ||
            settings.activationState == "active"
        if (!alreadyActive && !enrolled && pendingJobId == null) {
            // Nothing enrolled yet, so there is nothing the
            // provisioner may issue to this phone. Stay dormant
            // and name the one owner step. Nothing is sent.
            setProgress(
                stage = ProvisioningProgress.Stage
                    .DORMANT_NO_ENROLLMENT,
                detail = DORMANT_DETAIL,
                state = NodeActivation.State.DORMANT,
                jobId = null,
                pollingStatus = null
            )
            return NodeActivation.PENDING_POLL_MS
        }

        setProgress(
            stage = ProvisioningProgress.Stage.ENROLLMENT_STORED,
            detail = "Enrollment is stored on this phone. " +
                "Automatic provisioning is starting. This " +
                "phone will get its own Cloudflare tunnel " +
                "and DNS record and its own Firebase key, " +
                "sealed to this phone alone. No secret " +
                "needs to be entered.",
            state = NodeActivation.State.REGISTERING,
            jobId = pendingJobId,
            pollingStatus = null
        )

        if (AgtConfig.SUPABASE_ANON_KEY.isBlank()) {
            val stage = ProvisioningProgress.Stage
                .BUILD_CONFIGURATION
            val safeError = ProvisioningProgress.namedError(
                stage,
                "MissingIntakeKey"
            )
            failProgress(
                stage = stage,
                detail = "Automatic provisioning stopped " +
                    "at ${stage.label}. $safeError This " +
                    "build cannot reach the fleet service. " +
                    "Deployments already running here keep " +
                    "running. No secret needs to be entered.",
                lastError = safeError,
                jobId = pendingJobId,
                pollingStatus = null
            )
            return NodeActivation.PENDING_POLL_MS
        }

        setProgress(
            stage = ProvisioningProgress.Stage.CREDENTIAL_KEY,
            detail = "Enrollment is stored. This phone is " +
                "preparing its own credential key so the " +
                "provisioning answer can be sealed to this " +
                "phone alone.",
            state = NodeActivation.State.REGISTERING,
            jobId = pendingJobId,
            pollingStatus = null
        )
        val credential = ensureCredentialKey(settings)
        setProgress(
            stage = ProvisioningProgress.Stage
                .CREDENTIAL_KEY_READY,
            detail = "Credential key is ready on this " +
                "phone. Automatic provisioning can now " +
                "sign its request and open the sealed " +
                "answer. No secret needs to be entered.",
            state = NodeActivation.State.REGISTERING,
            jobId = pendingJobId,
            pollingStatus = null
        )

        if (pendingJobId != null && pendingNonce != null) {
            setProgress(
                stage = ProvisioningProgress.Stage.POLLING,
                detail = "A provisioning job is already " +
                    "filed for this phone. This phone will " +
                    "resume that same job and will not file " +
                    "a duplicate.",
                state = NodeActivation.State.PENDING,
                jobId = pendingJobId,
                pollingStatus = "checking"
            )
            // Resume the same job. A restart, a network gap or
            // a long provisioner queue never files a duplicate
            // request while this pointer stands.
            return pollProvisionJob(
                jobId = pendingJobId,
                nonce = pendingNonce,
                settings = settings,
                credential = credential,
                inviteJson = inviteJson,
                needTunnel = needTunnel
            )
        }

        setProgress(
            stage = ProvisioningProgress.Stage.SIGNING_REQUEST,
            detail = "Credential key is ready. This phone " +
                "is signing its own provisioning request. " +
                "The request asks Phoenix for this phone " +
                "own Cloudflare tunnel and DNS record and " +
                "its own Firebase key.",
            state = NodeActivation.State.REGISTERING,
            jobId = null,
            pollingStatus = null
        )
        val nonce = freshNonce()
        val request = FleetProvisioning.Request(
            kind = if (alreadyActive) "renew" else "activate",
            deviceId = deviceId(),
            fingerprint = fingerprint(),
            publicKeyB64 = NodeActivation.encode64(identity.publicKeyBytes()),
            credentialPublicKeyB64 = credential.publicSpkiB64,
            nonce = nonce,
            issuedAtSec = nowMs / 1000,
            needTunnelToken = needTunnel,
            motherFingerprint = settings.activationMotherFingerprint
                ?.takeIf { it.isNotBlank() }
                ?: inviteInviterFingerprint(inviteJson)
                ?: "-",
            inviteJson = inviteJson
        )
        val signature = identity.sign(
            request.canonical().toByteArray(Charsets.UTF_8)
        )
        val jobId = insertProvisionJob(
            request,
            NodeActivation.encode64(signature)
        )
        setProgress(
            stage = ProvisioningProgress.Stage.JOB_FILED,
            detail = "Provisioning job filed. This phone " +
                "is saving the job pointer before polling, " +
                "so a restart resumes this same job and " +
                "does not file a duplicate.",
            state = NodeActivation.State.PENDING,
            lastError = null,
            jobId = jobId,
            pollingStatus = "checking"
        )
        // Persist the pending pointer before polling, so any
        // death from here resumes this exact job and nonce.
        store.updateSettings { current ->
            current.copy(
                fleetProvisionJobId = jobId,
                fleetProvisionNonce = nonce
            )
        }
        setProgress(
            stage = ProvisioningProgress.Stage.POLLING,
            detail = "Provisioning job filed and saved. " +
                "This phone is polling Phoenix for its own " +
                "Cloudflare tunnel, DNS record and Firebase " +
                "key, sealed to this phone alone.",
            state = NodeActivation.State.PENDING,
            lastError = null,
            jobId = jobId,
            pollingStatus = "checking"
        )
        return pollProvisionJob(
            jobId = jobId,
            nonce = nonce,
            settings = settings,
            credential = credential,
            inviteJson = inviteJson,
            needTunnel = needTunnel
        )
    }

    /** Poll one provisioning job every two seconds for about
     * a hundred seconds inside this round. Queued or claimed
     * reads as automatic provisioning running. Failed clears
     * the pending pointer and says why in plain words. Done
     * verifies and opens the sealed answer, and only then
     * hands the bundle to the runtime. */
    private fun pollProvisionJob(
        jobId: String,
        nonce: String,
        settings: AgtSettings,
        credential: FleetProvisioning.CredentialKey,
        inviteJson: String?,
        needTunnel: Boolean
    ): Long {
        val deadlineMs = System.currentTimeMillis() +
            FleetProvisioning.POLL_WINDOW_MS
        while (true) {
            setProgress(
                stage = ProvisioningProgress.Stage.POLLING,
                detail = "Provisioning job is filed. This " +
                    "phone is checking Phoenix for its own " +
                    "Cloudflare tunnel, DNS record and " +
                    "Firebase key, sealed to this phone alone.",
                state = NodeActivation.State.PENDING,
                jobId = jobId,
                pollingStatus = "checking"
            )
            val row = fetchJob(jobId)
            val status = row?.get("status")
                ?.takeIf { it.isJsonPrimitive }?.asString
            when (
                FleetProvisioning.pendingAction(jobId, nonce, status)
            ) {
                FleetProvisioning.PendingAction.POLL_SAME_JOB -> {
                    setProgress(
                        stage = ProvisioningProgress.Stage.POLLING,
                        detail = PROVISIONING_DETAIL,
                        state = NodeActivation.State.PENDING,
                        lastError = null,
                        jobId = jobId,
                        pollingStatus = status ?: "unknown"
                    )
                    if (System.currentTimeMillis() +
                        FleetProvisioning.POLL_INTERVAL_MS > deadlineMs
                    ) {
                        // Still queued after the window. Sleep
                        // briefly, then resume polling this same
                        // job from the persisted pointer.
                        return RESUME_POLL_MS
                    }
                    Thread.sleep(FleetProvisioning.POLL_INTERVAL_MS)
                }
                FleetProvisioning.PendingAction.CLEAR_STALE -> {
                    clearPending()
                    val stage = ProvisioningProgress.Stage.POLLING
                    val safeError = ProvisioningProgress
                        .namedError(stage, "JobNotFound")
                    failProgress(
                        stage = stage,
                        detail = "Automatic provisioning " +
                            "stopped at ${stage.label}. " +
                            "$safeError The filed job could " +
                            "not be found, so this phone will " +
                            "file a fresh request on its own. " +
                            "Nothing was stored and no secret " +
                            "needs to be entered.",
                        lastError = safeError,
                        jobId = jobId,
                        pollingStatus = status ?: "missing"
                    )
                    return NodeActivation.FAILURE_FIRST_MS
                }
                FleetProvisioning.PendingAction.CLEAR_FAILED -> {
                    val error = row?.get("result")
                        ?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("error")
                        ?.takeIf { it.isJsonPrimitive }?.asString
                        ?.filter { it.code in 32..126 }?.trim()
                        ?.take(160)
                    val inviteDead = error != null &&
                        (error.contains("invite", ignoreCase = true) ||
                            error.contains("enroll", ignoreCase = true) ||
                            error.contains("expired", ignoreCase = true))
                    clearPending(clearInvite = inviteDead)
                    val stage = ProvisioningProgress.Stage.POLLING
                    val safeError = ProvisioningProgress
                        .namedError(
                            stage,
                            if (inviteDead) {
                                "EnrollmentExpired"
                            } else {
                                "ProvisionerRefused"
                            }
                        )
                    failProgress(
                        stage = stage,
                        detail = "Automatic provisioning " +
                            "stopped at ${stage.label}. " +
                            "$safeError Nothing was stored." +
                            if (inviteDead) {
                                " Scan a fresh enrollment code " +
                                    "from the mother phone in " +
                                    "Join fleet. That scan and " +
                                    "approval is the only step."
                            } else {
                                " This phone will try again on " +
                                    "its own. Tap Retry " +
                                    "provisioning now in Join " +
                                    "fleet to try at once. No " +
                                    "secret needs to be entered."
                            },
                        lastError = safeError,
                        jobId = jobId,
                        pollingStatus = status ?: "failed"
                    )
                    return if (inviteDead) {
                        NodeActivation.PENDING_POLL_MS
                    } else {
                        NodeActivation.FAILURE_FIRST_MS
                    }
                }
                FleetProvisioning.PendingAction.OPEN_RESULT -> {
                    setProgress(
                        stage = ProvisioningProgress.Stage
                            .ANSWER_VERIFY,
                        detail = "Phoenix answered. This " +
                            "phone is verifying the signed " +
                            "answer and opening the sealed " +
                            "bundle with its own credential " +
                            "key. Nothing is stored until " +
                            "every check passes.",
                        state = NodeActivation.State.PENDING,
                        lastError = null,
                        jobId = jobId,
                        pollingStatus = status ?: "done"
                    )
                    val result = row?.get("result")
                        ?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.let { parseResult(it) }
                    if (result == null) {
                        clearPending()
                        val stage = ProvisioningProgress.Stage
                            .ANSWER_VERIFY
                        val safeError = ProvisioningProgress
                            .namedError(stage, "AnswerUnreadable")
                        failProgress(
                            stage = stage,
                            detail = "Automatic provisioning " +
                                "stopped at ${stage.label}. " +
                                "$safeError Nothing was " +
                                "stored. This phone will file " +
                                "a fresh request on its own.",
                            lastError = safeError,
                            jobId = jobId,
                            pollingStatus = status ?: "done"
                        )
                        return NodeActivation.FAILURE_FIRST_MS
                    }
                    val verdict = FleetProvisioning.verifyAndOpen(
                        result = result,
                        phoenixPublicKeyB64 =
                            AgtConfig.PHOENIX_PUBLIC_KEY,
                        credentialPrivatePkcs8B64 =
                            credential.privatePkcs8B64,
                        ownDeviceId = deviceId(),
                        ownFingerprint = fingerprint(),
                        requestNonce = nonce,
                        expectedFamilyId = inviteFamilyId(inviteJson)
                            ?: settings.nodeFamilyId,
                        needTunnelToken = needTunnel,
                        nowMs = System.currentTimeMillis()
                    )
                    return when (verdict) {
                        is FleetProvisioning.Verdict.Refused -> {
                            clearPending()
                            val stage = ProvisioningProgress
                                .Stage.ANSWER_VERIFY
                            val safeError = ProvisioningProgress
                                .namedError(stage, "AnswerRefused")
                            failProgress(
                                stage = stage,
                                detail = "Automatic " +
                                    "provisioning stopped at " +
                                    "${stage.label}. $safeError " +
                                    verdict.message +
                                    " This phone will file a " +
                                    "fresh automatic request on " +
                                    "its own.",
                                lastError = safeError,
                                jobId = jobId,
                                pollingStatus = status ?: "done"
                            )
                            NodeActivation.FAILURE_FIRST_MS
                        }
                        is FleetProvisioning.Verdict.Accepted -> {
                            val accepted = verdict.answer
                            clearPending()
                            recordSpentInviteNonce(
                                settings.activationInvite
                            )
                            setProgress(
                                stage = ProvisioningProgress
                                    .Stage.BUNDLE_APPLIED,
                                detail = "Provisioning answer " +
                                    "verified. This phone is " +
                                    "applying its own Cloudflare " +
                                    "tunnel, DNS address and " +
                                    "Firebase key from the sealed " +
                                    "bundle.",
                                state = NodeActivation.State.PENDING,
                                lastError = null,
                                jobId = jobId,
                                pollingStatus = status ?: "done"
                            )
                            onBundle(accepted)
                            setProgress(
                                stage = ProvisioningProgress
                                    .Stage.ACTIVE,
                                detail = activeDetail(
                                    accepted.hostname
                                ),
                                state = NodeActivation.State.ACTIVE,
                                lastError = null,
                                jobId = null,
                                pollingStatus = null
                            )
                            NodeActivation.activeSleepMs(
                                accepted.firebaseExpiresAtSec,
                                System.currentTimeMillis()
                            )
                        }
                    }
                }
                FleetProvisioning.PendingAction.INSERT_NEW -> {
                    // Unreachable: a job id and nonce are in
                    // hand here. Treat it as a stale pointer so
                    // the next round files one clean request.
                    clearPending()
                    val stage = ProvisioningProgress.Stage.POLLING
                    val safeError = ProvisioningProgress
                        .namedError(stage, "StaleJobPointer")
                    failProgress(
                        stage = stage,
                        detail = "Automatic provisioning " +
                            "stopped at ${stage.label}. " +
                            "$safeError This phone will file " +
                            "one clean request on its own. " +
                            "Nothing was stored.",
                        lastError = safeError,
                        jobId = jobId,
                        pollingStatus = status ?: "unknown"
                    )
                    return NodeActivation.FAILURE_FIRST_MS
                }
            }
        }
    }

    /** This phone credential key, generated once and kept.
     * A stored pair that no longer parses is replaced before
     * anything is sent, so the provisioner never seals an
     * answer to a public key this phone cannot open. */
    private fun ensureCredentialKey(
        settings: AgtSettings
    ): FleetProvisioning.CredentialKey {
        if (FleetProvisioning.isUsableCredentialKey(
                settings.fleetCredentialPrivateKey,
                settings.fleetCredentialPublicKey
            )
        ) {
            return FleetProvisioning.CredentialKey(
                privatePkcs8B64 = settings.fleetCredentialPrivateKey!!,
                publicSpkiB64 = settings.fleetCredentialPublicKey!!
            )
        }
        val fresh = FleetProvisioning.generateCredentialKey()
        store.updateSettings { current ->
            current.copy(
                fleetCredentialPrivateKey = fresh.privatePkcs8B64,
                fleetCredentialPublicKey = fresh.publicSpkiB64
            )
        }
        return fresh
    }

    private fun clearPending(clearInvite: Boolean = false) {
        try {
            store.updateSettings { current ->
                current.copy(
                    fleetProvisionJobId = null,
                    fleetProvisionNonce = null,
                    activationInvite = if (clearInvite) {
                        null
                    } else {
                        current.activationInvite
                    },
                    activationState = if (clearInvite) {
                        null
                    } else {
                        current.activationState
                    }
                )
            }
        } catch (e: Exception) {
        }
    }

    /** File one signed provisioning request in the jobs
     * intake, addressed to the provisioner host row. Both
     * host rows are ensured by device id first: this phone
     * own row, and the provisioner row Phoenix claims from.
     * Returns the job id to poll. */
    private fun insertProvisionJob(
        request: FleetProvisioning.Request,
        signatureB64: String
    ): String {
        setProgress(
            stage = ProvisioningProgress.Stage
                .INTAKE_HOST_ENSURE,
            detail = "Request signed. This phone is " +
                "ensuring its own intake host row before " +
                "filing the provisioning job. Cloudflare " +
                "and Firebase stay Waiting until Phoenix " +
                "answers that job.",
            state = NodeActivation.State.REGISTERING,
            jobId = null,
            pollingStatus = null
        )
        ensureHost(
            deviceId = request.deviceId,
            name = "AGT host ${request.deviceId}",
            publicKey = identity.publicKeyBase64()
        )
        setProgress(
            stage = ProvisioningProgress.Stage
                .INTAKE_HOST_ENSURE,
            detail = "This phone intake host row is " +
                "ready. This phone is ensuring the Phoenix " +
                "provisioner intake row before filing the " +
                "provisioning job.",
            state = NodeActivation.State.REGISTERING,
            jobId = null,
            pollingStatus = null
        )
        val provisionerHostId = ensureHost(
            deviceId = FleetProvisioning.PROVISIONER_DEVICE_ID,
            name = "AGT fleet provisioner",
            publicKey = null
        )
        setProgress(
            stage = ProvisioningProgress.Stage.JOB_INSERT,
            detail = "Intake host rows are ready. This " +
                "phone is filing its signed provisioning " +
                "job for Phoenix. Phoenix then creates " +
                "this phone own Cloudflare tunnel and DNS " +
                "record and mints its own Firebase key.",
            state = NodeActivation.State.REGISTERING,
            jobId = null,
            pollingStatus = null
        )
        val body = JsonObject().apply {
            addProperty("host_id", provisionerHostId)
            addProperty("kind", FleetProvisioning.JOB_KIND)
            add("payload", request.payload())
            addProperty("signature", signatureB64)
        }
        val text = supabase(
            path = "/rest/v1/jobs",
            method = "POST",
            body = body,
            prefer = "return=representation"
        )
        val rows = JsonParser.parseString(text).asJsonArray
        if (rows.size() == 0) {
            throw IllegalStateException("provisioning job insert returned no row")
        }
        return rows[0].asJsonObject.get("id").asString
    }

    /** Ensure one hosts row by device id and return its id.
     * An existing row is looked up and returned untouched, so
     * the provisioner row keeps whatever Phoenix maintains on
     * it and this phone row keeps its telemetry. Only a
     * missing row is inserted, with merge duplicates as the
     * race guard. */
    private fun ensureHost(
        deviceId: String,
        name: String,
        publicKey: String?
    ): String {
        if (DEVICE_ID.matches(deviceId)) {
            val found = supabase(
                path = "/rest/v1/hosts?device_id=eq.$deviceId" +
                    "&select=id",
                method = "GET",
                body = null,
                prefer = null
            )
            val rows = JsonParser.parseString(found).asJsonArray
            if (rows.size() > 0) {
                return rows[0].asJsonObject.get("id").asString
            }
        }
        val body = JsonObject().apply {
            addProperty("device_id", deviceId)
            addProperty("name", name)
            if (publicKey != null) addProperty("public_key", publicKey)
        }
        val text = supabase(
            path = "/rest/v1/hosts?on_conflict=device_id",
            method = "POST",
            body = body,
            prefer = "resolution=merge-duplicates,return=representation"
        )
        val rows = JsonParser.parseString(text).asJsonArray
        if (rows.size() == 0) {
            throw IllegalStateException("host ensure returned no row")
        }
        return rows[0].asJsonObject.get("id").asString
    }

    /** One job row by id, status and result only. Null when
     * the row is gone or the stored id is not a plain id, so
     * the caller clears the stale pointer and files fresh. */
    private fun fetchJob(jobId: String): JsonObject? {
        if (!JOB_ID.matches(jobId)) return null
        val text = supabase(
            path = "/rest/v1/jobs?id=eq.$jobId&select=status,result",
            method = "GET",
            body = null,
            prefer = null
        )
        val rows = JsonParser.parseString(text).asJsonArray
        if (rows.size() == 0) return null
        return rows[0].asJsonObject
    }

    /** One PostgREST call with the baked anon key. There is
     * no settings entry and no owner entered key: the anon
     * key ships from CI and row policies scope what it may
     * do. A failure throws with the status code only, never
     * an echoed body, and the loop turns it into backoff. */
    private fun supabase(
        path: String,
        method: String,
        body: JsonObject?,
        prefer: String?
    ): String {
        val key = AgtConfig.SUPABASE_ANON_KEY
        val builder = Request.Builder()
            .url(AgtConfig.SUPABASE_URL + path)
            .header("apikey", key)
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
        if (prefer != null) builder.header("Prefer", prefer)
        when (method) {
            "POST" -> builder.post(
                gson.toJson(body ?: JsonObject())
                    .toRequestBody("application/json".toMediaType())
            )
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw IllegalStateException(
                    "fleet service HTTP ${response.code}"
                )
            }
            return text
        }
    }

    private fun parseResult(obj: JsonObject): FleetProvisioning.Result? {
        return try {
            fun string(name: String): String? =
                obj.get(name)?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isString
                }?.asString
            val sealed = obj.get("sealed")
                ?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            fun sealedString(name: String): String? =
                sealed.get(name)?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isString
                }?.asString
            FleetProvisioning.Result(
                status = string("status") ?: return null,
                familyId = string("familyId"),
                deviceId = string("deviceId") ?: return null,
                fingerprint = string("fingerprint") ?: return null,
                hostname = string("hostname"),
                firebaseExpiresAtSec = obj.get("firebaseExpiresAt")
                    ?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                nonce = string("nonce") ?: return null,
                issuedAtSec = obj.get("issuedAt")
                    ?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L,
                sealed = FleetProvisioning.Sealed(
                    ephemeralPublicKeyB64 =
                        sealedString("ephemeralPublicKey") ?: return null,
                    ivB64 = sealedString("iv") ?: return null,
                    ciphertextB64 =
                        sealedString("ciphertext") ?: return null
                ),
                signatureB64 = string("signature") ?: return null
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun resolveFamilyId(familyIdOverride: String?): String? =
        familyIdOverride?.trim()?.takeIf {
            it.matches(Regex("^[A-Za-z0-9_]{8,64}$"))
        } ?: store.loadSettings().nodeFamilyId
            ?.takeIf { it.isNotBlank() }

    private fun mintInviteObject(
        inviteeFingerprint: String?,
        familyIdOverride: String?
    ): NodeActivation.Invite? {
        val familyId = resolveFamilyId(familyIdOverride) ?: return null
        val unsigned = NodeActivation.Invite(
            familyId = familyId,
            inviterFingerprint = fingerprint(),
            inviterPublicKeyB64 =
                NodeActivation.encode64(identity.publicKeyBytes()),
            inviteeFingerprint = inviteeFingerprint
                ?.takeIf { NodeActivation.isFingerprint(it) },
            expiresAtSec = System.currentTimeMillis() / 1000 +
                FleetEnrollment.MAX_LIFE_SECONDS,
            nonce = freshNonce()
        )
        val signature = identity.sign(
            unsigned.canonical().toByteArray(Charsets.UTF_8)
        )
        return unsigned.copy(
            signatureB64 = NodeActivation.encode64(signature)
        )
    }

    /** Mint a family invite signed by this node, for the fresh
     * node to present. Returns the invite JSON text, or null
     * when no family is known yet. The mother phone passes its
     * mesh family id as the override, because the mother
     * stands separate and never registers itself. An activated
     * fleet phone passes nothing and its family stands. The
     * invite lives ten minutes and burns after one use at the
     * provisioner. */
    fun mintInvite(
        inviteeFingerprint: String?,
        familyIdOverride: String? = null
    ): String? = mintInviteObject(inviteeFingerprint, familyIdOverride)
        ?.let { FleetEnrollment.inviteJson(it) }

    /** Mint the Join fleet enrollment code this phone shows to
     * one named joining phone. Bound to that phone
     * fingerprint, signed by this phone, alive ten minutes,
     * spent after one use at the provisioner. The code carries
     * this phone public key, so the joining phone pins the
     * mother identity from the code itself. Null when the
     * joining fingerprint or the family is not known, so the
     * screen can say so plainly instead of showing a code that
     * cannot work. */
    fun mintEnrollmentCode(
        inviteeFingerprint: String,
        familyIdOverride: String? = null
    ): String? {
        if (!NodeActivation.isFingerprint(inviteeFingerprint)) return null
        if (inviteeFingerprint == fingerprint()) return null
        val invite = mintInviteObject(inviteeFingerprint, familyIdOverride)
            ?: return null
        return try {
            FleetEnrollment.makeCode(invite, identity.publicKeyBytes())
        } catch (e: Exception) {
            null
        }
    }

    /** Judge an enrollment code without storing anything, so
     * the owner can compare the mother fingerprint on screen
     * and confirm before this phone trusts it. */
    fun previewEnrollmentCode(raw: String): FleetEnrollment.Result {
        val settings = store.loadSettings()
        if (NodeActivation.isOwnNodeHostname(
                settings.nodeTunnelHostname, fingerprint()
            ) && !settings.nodeFamilyId.isNullOrBlank()
        ) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.ALREADY_ACTIVE
            )
        }
        val pinnedFingerprint =
            settings.activationMotherFingerprint
                ?.takeIf { it.isNotBlank() }
                ?: storedMotherPublicKey(settings)
                    ?.let { NodeActivation.decode64(it) }
                    ?.takeIf { it.size == 32 }
                    ?.let { NodeActivation.fingerprint(it) }
        return FleetEnrollment.validate(
            raw = raw,
            ownFingerprint = fingerprint(),
            nowSeconds = System.currentTimeMillis() / 1000,
            expectedMotherFingerprint = pinnedFingerprint,
            usedNonces = usedInviteNonces(settings)
        )
    }

    /** Accept one enrollment code the owner confirmed. The
     * invite and the mother pin from the code are stored
     * together, any stale provisioning pointer clears, and
     * the loop wakes at once to file the automatic
     * provisioning request. That scan and approval was the
     * only owner step. Nothing here borrows the mother tunnel
     * token or address, and no secret is entered. */
    fun acceptEnrollmentCode(raw: String): FleetEnrollment.Result {
        val verdict = previewEnrollmentCode(raw)
        if (verdict !is FleetEnrollment.Result.Accepted) return verdict
        val code = verdict.code
        try {
            store.updateSettings { current ->
                current.copy(
                    activationInvite = code.inviteJson,
                    activationMotherFingerprint =
                        code.motherFingerprint,
                    activationMotherPublicKey =
                        code.motherPublicKeyB64,
                    activationState = "enrolled",
                    fleetProvisionJobId = null,
                    fleetProvisionNonce = null
                )
            }
        } catch (e: Exception) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.STORAGE_FAILED
            )
        }
        val stored = try {
            store.loadSettings()
        } catch (e: Exception) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.STORAGE_FAILED
            )
        }
        if (!JoinFleetFlow.enrollmentStoredReadback(
                expectedInvite = code.inviteJson,
                expectedMotherFingerprint =
                    code.motherFingerprint,
                storedInvite = stored.activationInvite,
                storedMotherFingerprint =
                    stored.activationMotherFingerprint,
                storedState = stored.activationState,
                storedJobId = stored.fleetProvisionJobId,
                storedNonce = stored.fleetProvisionNonce
            )
        ) {
            return FleetEnrollment.Result.Refused(
                FleetEnrollment.Refusal.STORAGE_FAILED
            )
        }
        setProgress(
            stage = ProvisioningProgress.Stage.ENROLLMENT_STORED,
            detail = "Enrollment accepted and stored. " +
                "Automatic provisioning is running: Phoenix " +
                "links this phone own Cloudflare tunnel " +
                "and DNS record and its own Firebase key, " +
                "sealed to this phone alone. NovaBase " +
                "stays live inside the app. That scan and " +
                "approval was the only step, and no secret " +
                "needs to be entered.",
            state = NodeActivation.State.REGISTERING,
            lastError = null,
            jobId = null,
            pollingStatus = null
        )
        loopScope?.let { start(it) }
        return verdict
    }

    private fun usedInviteNonces(
        settings: AgtSettings
    ): Set<String> =
        settings.activationUsedInviteNonces
            ?.split(",")?.map { it.trim() }
            ?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    private fun recordSpentInviteNonce(storedInvite: String?) {
        val nonce = try {
            if (storedInvite.isNullOrBlank()) return
            JsonParser.parseString(storedInvite).asJsonObject
                .get("nonce")?.asString ?: return
        } catch (e: Exception) {
            return
        }
        try {
            store.updateSettings { current ->
                val kept = (usedInviteNonces(current) + nonce)
                    .toList().takeLast(32)
                current.copy(
                    activationUsedInviteNonces = kept.joinToString(",")
                )
            }
        } catch (e: Exception) {
        }
    }

    private fun inviteFamilyId(inviteJson: String?): String? = try {
        if (inviteJson.isNullOrBlank()) {
            null
        } else {
            JsonParser.parseString(inviteJson).asJsonObject
                .get("familyId")?.asString
                ?.takeIf { it.isNotBlank() }
        }
    } catch (e: Exception) {
        null
    }

    private fun inviteInviterFingerprint(inviteJson: String?): String? =
        try {
            if (inviteJson.isNullOrBlank()) {
                null
            } else {
                JsonParser.parseString(inviteJson).asJsonObject
                    .get("inviterFingerprint")?.asString
                    ?.takeIf { NodeActivation.isFingerprint(it) }
            }
        } catch (e: Exception) {
            null
        }

    /** Rebuild a stored invite through FleetEnrollment, the
     * one fixed key order both sides hash. The request
     * signature binds the hash of exactly these bytes, the
     * payload carries the invite object parsed from them, and
     * the provisioner hashes FleetEnrollment.inviteJson of
     * the invite it received, so all three spellings agree. */
    private fun canonicalInviteJson(stored: String?): String? {
        if (stored.isNullOrBlank()) return null
        return try {
            val source = JsonParser.parseString(stored).asJsonObject
            fun string(name: String): String? =
                source.get(name)?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isString
                }?.asString
            val invite = NodeActivation.Invite(
                familyId = string("familyId") ?: return null,
                inviterFingerprint =
                    string("inviterFingerprint") ?: return null,
                inviteeFingerprint = string("inviteeFingerprint"),
                expiresAtSec = source.get("expiresAt")?.asLong
                    ?: return null,
                nonce = string("nonce") ?: return null,
                signatureB64 = string("signature") ?: return null,
                inviterPublicKeyB64 = string("inviterPublicKey") ?: ""
            )
            FleetEnrollment.inviteJson(invite)
        } catch (e: Exception) {
            null
        }
    }

    private fun freshNonce(): String {
        val bytes = ByteArray(18)
        SecureRandom().nextBytes(bytes)
        return NodeActivation.encode64(bytes)
            .replace('+', '-').replace('/', '_').trimEnd('=')
    }

    companion object {
        private val JOB_ID = Regex("^[A-Za-z0-9-]{8,64}$")
        private val DEVICE_ID = Regex("^[A-Za-z0-9._-]{1,80}$")

        /** Sleep between hundred second poll windows while a
         * provisioning job stays queued. The persisted pointer
         * makes the next round resume the same job. */
        private const val RESUME_POLL_MS = 5_000L

        const val DORMANT_DETAIL =
            "Scan an enrollment code from the mother phone in " +
                "Join fleet and confirm the mother fingerprint. " +
                "That scan and approval is the only step. " +
                "Provisioning then runs automatically: this " +
                "phone gets its own Cloudflare tunnel and DNS " +
                "record and its own Firebase key, and NovaBase " +
                "stays live inside the app. No secrets to enter."

        const val MOTHER_READY_DETAIL =
            "Mother gate ready. Cloudflare Tunnel and DNS " +
                "linked. Firebase linked. NovaBase live. Scan " +
                "and approve a fleet phone to add it, and " +
                "provisioning then runs automatically. No " +
                "secrets to enter on this phone."

        const val PROVISIONING_DETAIL =
            "Automatic provisioning is running. Phoenix is " +
                "linking this phone own Cloudflare tunnel and " +
                "DNS record and its own Firebase key, sealed " +
                "to this phone alone. This phone keeps " +
                "checking on its own. No secrets to enter."

        fun activeDetail(hostname: String?): String =
            "Active as $hostname on its own tunnel. " +
                "Cloudflare Tunnel and DNS linked. Firebase " +
                "linked and renews itself automatically. " +
                "NovaBase live."
    }
}
