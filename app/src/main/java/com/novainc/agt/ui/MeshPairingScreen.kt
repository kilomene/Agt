package com.novainc.agt.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.novainc.agt.activation.FleetEnrollment
import com.novainc.agt.activation.JoinFleetFlow
import com.novainc.agt.activation.NodeActivation
import com.novainc.agt.activation.ProvisioningProgress
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.mesh.JoinedPeer
import com.novainc.agt.mesh.CoreMeshPairingPort
import com.novainc.agt.mesh.MeshPairingPayload
import com.novainc.agt.mesh.MeshPairingPort
import com.novainc.agt.mesh.MeshTrustLevel
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Join fleet, inside Extension and Settings. Scan and approve
 * is the whole owner step. The mother phone scans the joining
 * phone code, confirms family trust, and shows back a one
 * time enrollment code bound to that joining phone. The
 * joining phone scans that code and confirms the mother
 * fingerprint. Provisioning then runs automatically through
 * the Phoenix provisioner: this phone gets its own Cloudflare
 * tunnel and DNS record, Cloudflare carrying Tunnel and DNS
 * only, its own Firebase key sealed to this phone alone, and
 * NovaBase stays live inside the app. Nobody enters a secret
 * on any phone, and no fleet phone ever shares the mother
 * subdomain, tunnel or address.
 *
 * The strict rule of this screen: AGT family pairing codes and
 * AGT Join fleet enrollment codes are the only codes it reads.
 * Every other code is refused in plain words. No code is ever
 * opened as a link and camera frames stay on this phone.
 * Scanning alone joins nothing.
 */

private sealed class PairingStep {
    object Home : PairingStep()
    object Show : PairingStep()
    object Scan : PairingStep()
    object ScanEnroll : PairingStep()
    data class Confirm(val peer: MeshPairingPayload.Peer) : PairingStep()
    data class ConfirmEnroll(
        val code: FleetEnrollment.Code,
        val raw: String
    ) : PairingStep()
    data class Refused(
        val message: String,
        val enrollRetry: Boolean = false
    ) : PairingStep()
    data class Done(
        val peerName: String,
        val trust: MeshTrustLevel,
        val message: String,
        val saved: Boolean,
        val enrollmentCode: String? = null,
        val liveProgress: Boolean = false
    ) : PairingStep()
}

@Composable
fun MeshPairingScreen(onBack: (() -> Unit)? = null) {
    val context = LocalContext.current
    val runtime = remember { AgtRuntime.get(context) }
    val port: MeshPairingPort = remember {
        CoreMeshPairingPort(
            store = runtime.deviceServices.meshStore,
            phoneName = "AGT on " +
                (android.os.Build.MODEL ?: "this phone"),
            endpoint = { runtime.fleetEndpoint() },
            appVersion = { com.novainc.agt.BuildConfig.VERSION_NAME },
            deviceId = { runtime.deviceId() },
            afterJoin = { peer, nonce, trust ->
                Thread {
                    try {
                        runtime.fleetService.hello(peer, nonce, trust)
                    } catch (e: Exception) {
                    }
                }.apply { isDaemon = true }.start()
            },
            familyAuthority = {
                com.novainc.agt.BuildConfig.FLAVOR_NAME ==
                    com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C ||
                    !runtime.store.loadSettings().nodeFamilyId
                        .isNullOrBlank()
            }
        )
    }
    var step by remember { mutableStateOf<PairingStep>(PairingStep.Home) }
    var peers by remember { mutableStateOf<List<JoinedPeer>>(emptyList()) }

    LaunchedEffect(step) {
        if (step is PairingStep.Home) {
            peers = withContext(Dispatchers.IO) { port.peers() }
        }
    }

    fun judge(raw: String) {
        val own = port.ownIdentity()
        when (
            val result = MeshPairingPayload.validate(
                raw = raw,
                nowSeconds = System.currentTimeMillis() / 1000,
                ownFamilyId = if (port.familyEstablished()) own.familyId else "",
                ownFingerprint = own.fingerprint
            )
        ) {
            is MeshPairingPayload.Result.Accepted ->
                step = PairingStep.Confirm(result.peer)
            is MeshPairingPayload.Result.Refused ->
                step = PairingStep.Refused(result.message)
        }
    }

    fun judgeEnroll(raw: String) {
        when (val result = runtime.activation.previewEnrollmentCode(raw)) {
            is FleetEnrollment.Result.Accepted ->
                step = PairingStep.ConfirmEnroll(result.code, raw.trim())
            is FleetEnrollment.Result.Refused ->
                step = PairingStep.Refused(result.message, enrollRetry = true)
        }
    }

    val settingsNow = remember(step) { runtime.store.loadSettings() }
    val ownNow = remember(step) { port.ownIdentity() }
    val motherFlavor = com.novainc.agt.BuildConfig.FLAVOR_NAME ==
        com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C
    val ownHostname = settingsNow.nodeTunnelHostname
        ?.takeIf { NodeActivation.isOwnNodeHostname(it, ownNow.fingerprint) }
    val canMint = motherFlavor ||
        !settingsNow.nodeFamilyId.isNullOrBlank()
    val mintFamilyId = settingsNow.nodeFamilyId
        ?.takeIf { it.isNotBlank() } ?: ownNow.familyId
    val expectedHostname = NodeActivation.expectedHostname(ownNow.fingerprint)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AgtColors.MatteBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null && step is PairingStep.Home) {
                CircleIconButton(IconKind.ChevronLeft, onClick = onBack)
                Spacer(Modifier.width(12.dp))
            } else if (step !is PairingStep.Home) {
                CircleIconButton(
                    IconKind.ChevronLeft,
                    onClick = { step = PairingStep.Home }
                )
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Join fleet",
                    color = AgtColors.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Mother phone and fleet phones only",
                    color = AgtColors.TextDim,
                    fontSize = 12.sp
                )
            }
            TintedPill("FLEET ONLY", AgtColors.Emerald)
        }
        Spacer(Modifier.height(18.dp))

        when (val current = step) {
            is PairingStep.Home -> PairingHome(
                peers = peers,
                motherFlavor = motherFlavor,
                ownHostname = ownHostname,
                expectedHostname = expectedHostname,
                enrolled = !settingsNow.activationInvite.isNullOrBlank(),
                gateReady = runtime.activation.gateReady(),
                runtime = runtime,
                onShow = { step = PairingStep.Show },
                onScan = { step = PairingStep.Scan },
                onScanEnroll = { step = PairingStep.ScanEnroll },
                onShowEnrollment = { peer ->
                    val enrollment = runtime.activation
                        .mintEnrollmentCode(
                            peer.fingerprint,
                            mintFamilyId.takeIf { it.isNotBlank() }
                        )
                    step = PairingStep.Done(
                        peerName = peer.nodeName,
                        trust = MeshTrustLevel.FAMILY,
                        message = if (enrollment != null) {
                            "2 Show this code to fleet phone " +
                                "now. On " + peer.nodeName +
                                " open Join fleet and tap 2 Scan " +
                                "enrollment code from mother, " +
                                "scan this code and confirm this " +
                                "mother fingerprint. The code " +
                                "works once, only for that phone, " +
                                "for ten minutes. Cloudflare and " +
                                "Firebase stay Waiting on that " +
                                "phone until the scan confirms. " +
                                "Then that phone asks out through " +
                                "normal internet, Phoenix creates " +
                                "its own tunnel, DNS record and " +
                                "Firebase key sealed to that " +
                                "phone alone, and its tunnel " +
                                "opens after joining."
                        } else {
                            "A fresh enrollment code could not " +
                                "be made here because this phone " +
                                "family is not known yet. Nothing " +
                                "was sent anywhere."
                        },
                        saved = enrollment != null,
                        enrollmentCode = enrollment
                    )
                }
            )
            is PairingStep.Show -> PairingShow(
                port = port,
                motherFlavor = motherFlavor,
                ownHostnamePresent = ownHostname != null,
                onScanEnroll = { step = PairingStep.ScanEnroll }
            )
            is PairingStep.Scan -> PairingScan(
                onCode = { judge(it) }
            )
            is PairingStep.ScanEnroll -> PairingScan(
                onCode = { judgeEnroll(it) },
                title = "2 Scan enrollment code from mother",
                body = "Mother scanned your code and confirmed " +
                    "Family trust, then mother shows an " +
                    "enrollment code made only for this phone. " +
                    "Point the camera at that code on the " +
                    "mother phone, or paste it below. It works " +
                    "once, only for this phone, for ten " +
                    "minutes. Nothing joins until you compare " +
                    "the mother fingerprint and confirm. No " +
                    "tunnel is needed for this scan.",
                fieldLabel = "ENROLLMENT CODE FROM MOTHER"
            )
            is PairingStep.ConfirmEnroll -> PairingConfirmEnroll(
                code = current.code,
                expectedHostname = expectedHostname,
                onCancel = { step = PairingStep.Home },
                onConfirm = {
                    when (
                        val result = runtime.activation
                            .acceptEnrollmentCode(current.raw)
                    ) {
                        is FleetEnrollment.Result.Accepted -> {
                            port.adoptFamily(result.code.familyId)
                            step = PairingStep.Done(
                                peerName = "This phone",
                                trust = MeshTrustLevel.FAMILY,
                                message =
                                    "Enrollment accepted and " +
                                        "stored, read back from " +
                                        "this phone storage. " +
                                        "Automatic provisioning " +
                                        "now asks out through " +
                                        "normal internet. Phoenix " +
                                        "creates this phone own " +
                                        "Cloudflare tunnel and " +
                                        "DNS record and its own " +
                                        "Firebase key, sealed to " +
                                        "this phone alone. Its " +
                                        "own address will be " +
                                        expectedHostname + ". " +
                                        "Watch the live stage " +
                                        "below. Tunnel opens " +
                                        "after joining. NovaBase " +
                                        "stays live inside the " +
                                        "app. No secrets to " +
                                        "enter, and this phone " +
                                        "never uses the mother " +
                                        "phone tunnel or address.",
                                saved = true,
                                liveProgress = true
                            )
                        }
                        is FleetEnrollment.Result.Refused ->
                            step = PairingStep.Refused(
                                result.message, enrollRetry = true
                            )
                    }
                }
            )
            is PairingStep.Confirm -> PairingConfirm(
                peer = current.peer,
                onCancel = { step = PairingStep.Home },
                onConfirm = { trust ->
                    val outcome = port.joinPeer(current.peer, trust)
                    val enrollment = if (
                        outcome.saved && canMint &&
                        trust == MeshTrustLevel.FAMILY
                    ) {
                        runtime.activation.mintEnrollmentCode(
                            current.peer.fingerprint,
                            mintFamilyId.takeIf { it.isNotBlank() }
                        )
                    } else {
                        null
                    }
                    step = PairingStep.Done(
                        peerName = current.peer.nodeName,
                        trust = trust,
                        message = outcome.message + when {
                            enrollment != null ->
                                " 2 Show this code to fleet " +
                                    "phone now. On that phone " +
                                    "open Join fleet and tap 2 " +
                                    "Scan enrollment code from " +
                                    "mother. The code works " +
                                    "once, only for that phone, " +
                                    "for ten minutes. That phone " +
                                    "scans it, confirms this " +
                                    "mother fingerprint, then " +
                                    "asks out through normal " +
                                    "internet. Phoenix creates " +
                                    "its own Cloudflare tunnel " +
                                    "and DNS record, its own " +
                                    "address and its own " +
                                    "Firebase key, sealed to " +
                                    "that phone alone, and its " +
                                    "tunnel opens after joining. " +
                                    "No secrets are entered on " +
                                    "either phone, and it " +
                                    "never shares this phone " +
                                    "address."
                            outcome.saved && canMint &&
                                trust != MeshTrustLevel.FAMILY ->
                                " No enrollment code was made, " +
                                    "because only family trust " +
                                    "joins the fleet for its own " +
                                    "tunnel and address."
                            outcome.saved && canMint ->
                                " An enrollment code could not " +
                                    "be made on this phone yet, " +
                                    "because its family is not " +
                                    "known here. Nothing was " +
                                    "sent anywhere."
                            else -> ""
                        },
                        saved = outcome.saved,
                        enrollmentCode = enrollment
                    )
                }
            )
            is PairingStep.Refused -> PairingRefused(
                message = current.message,
                enrollRetry = current.enrollRetry,
                onScanAgain = {
                    step = if (current.enrollRetry) {
                        PairingStep.ScanEnroll
                    } else {
                        PairingStep.Scan
                    }
                },
                onHome = { step = PairingStep.Home }
            )
            is PairingStep.Done -> PairingDone(
                done = current,
                runtime = runtime,
                onHome = { step = PairingStep.Home }
            )
        }
    }
}

@Composable
private fun PairingHome(
    peers: List<JoinedPeer>,
    motherFlavor: Boolean,
    ownHostname: String?,
    expectedHostname: String,
    enrolled: Boolean,
    gateReady: Boolean,
    runtime: AgtRuntime,
    onShow: () -> Unit,
    onScan: () -> Unit,
    onScanEnroll: () -> Unit,
    onShowEnrollment: (JoinedPeer) -> Unit
) {
    val activationState by runtime.activation.state
        .collectAsState()
    val activationProgress by runtime.activation.progress
        .collectAsState()
    val activationStatus = if (motherFlavor) {
        runtime.automaticProvisioningStatus()
    } else {
        ProvisioningProgress.statusText(
            activationState.name,
            activationProgress
        )
    }
    val plan = JoinFleetFlow.homePlan(
        motherFlavor = motherFlavor,
        enrolled = enrolled,
        ownHostnamePresent = ownHostname != null,
        hasFamilyPeer = peers.any {
            it.trust == MeshTrustLevel.FAMILY
        }
    )
    fun runAction(action: JoinFleetFlow.Action) {
        when (action) {
            JoinFleetFlow.Action.SHOW_MY_CODE_TO_MOTHER ->
                onShow()
            JoinFleetFlow.Action.SCAN_ENROLLMENT_FROM_MOTHER ->
                onScanEnroll()
            JoinFleetFlow.Action.SCAN_FLEET_PHONE_CODE ->
                onScan()
            JoinFleetFlow.Action.SHOW_MY_CODE -> onShow()
            JoinFleetFlow.Action.SCAN_PEER_CODE -> onScan()
        }
    }
    AgtCard {
        Text(
            plan.title,
            color = AgtColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                ownHostname != null ->
                    "This phone answers as " + ownHostname +
                        " on its own tunnel, with its own " +
                        "Firebase key. Cloudflare Tunnel " +
                        "and DNS linked. Firebase linked " +
                        "and renews itself automatically. " +
                        "NovaBase live. Add another phone " +
                        "in order: 1 Scan fleet phone code " +
                        "here and confirm Family trust. " +
                        "2 Show enrollment code to that " +
                        "phone. That phone taps 2 Scan " +
                        "enrollment code from mother. " +
                        "Then it asks out, Phoenix creates " +
                        "its own tunnel, DNS record and " +
                        "Firebase key, and its tunnel " +
                        "opens after joining."
                motherFlavor ->
                    "Mother gate ready. This mother phone " +
                        "stands separate with its own " +
                        "tunnel and address. It never " +
                        "shares them. Cloudflare Tunnel " +
                        "and DNS linked. Firebase linked. " +
                        "NovaBase live. Add a fleet phone " +
                        "in order: on that phone tap 1 " +
                        "Show my code to mother. Here tap " +
                        "1 Scan fleet phone code, scan it " +
                        "and confirm Family trust. Then " +
                        "2 Show this code to fleet phone " +
                        "now. That phone taps 2 Scan " +
                        "enrollment code from mother and " +
                        "confirms this mother fingerprint. " +
                        "Only then it asks out through " +
                        "normal internet, Phoenix creates " +
                        "its own tunnel, DNS record and " +
                        "Firebase key sealed to that " +
                        "phone alone, and its tunnel " +
                        "opens after joining. No secrets " +
                        "to enter on either phone."
                enrolled ->
                    "Enrollment from the mother phone is " +
                        "stored here and automatic " +
                        "provisioning is running outbound " +
                        "from this phone through normal " +
                        "internet. Phoenix is creating " +
                        "this phone own Cloudflare tunnel " +
                        "and DNS record and its own " +
                        "Firebase key, sealed to this " +
                        "phone alone. Its own address " +
                        "will be " + expectedHostname +
                        ". Tunnel opens after joining. " +
                        "NovaBase stays live inside the " +
                        "app. Watch stage below. If the " +
                        "code life passes before " +
                        "provisioning answers, mother " +
                        "shows a fresh code and this " +
                        "phone taps 2 Scan enrollment " +
                        "code from mother again. It never " +
                        "uses the mother phone tunnel or " +
                        "address, and no secret needs to " +
                        "be entered."
                else ->
                    "Two scans in order, face to face. " +
                        "No tunnel is needed to scan. " +
                        "1 Show my code to mother. " +
                        "Mother scans it here in Join " +
                        "fleet and confirms Family trust. " +
                        "Mother then shows an enrollment " +
                        "code made only for this phone. " +
                        "2 Scan enrollment code from " +
                        "mother here and confirm the " +
                        "mother fingerprint. Only after " +
                        "enrollment is stored does this " +
                        "phone ask out through normal " +
                        "internet. Phoenix then creates " +
                        "this phone own Cloudflare tunnel " +
                        "and DNS record, its own address " +
                        expectedHostname + " and its own " +
                        "Firebase key, sealed to this " +
                        "phone alone. Tunnel opens after " +
                        "joining. It is the result, not " +
                        "the road needed to ask. " +
                        "NovaBase stays live. Scan and " +
                        "approve only. No secrets to " +
                        "enter, and it never uses the " +
                        "mother phone tunnel or address."
            },
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        GoldIconButton(
            IconKind.Shield,
            plan.primaryLabel,
            onClick = { runAction(plan.primaryAction) },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(
            plan.secondaryLabel,
            onClick = { runAction(plan.secondaryAction) },
            modifier = Modifier.fillMaxWidth()
        )
        val tertiaryAction = plan.tertiaryAction
        val tertiaryLabel = plan.tertiaryLabel
        if (tertiaryAction != null && tertiaryLabel != null) {
            Spacer(Modifier.height(10.dp))
            GhostButton(
                tertiaryLabel,
                onClick = { runAction(tertiaryAction) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (!gateReady && ownHostname == null && !motherFlavor) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Waiting on two scans in order: 1 Show " +
                    "my code to mother, then 2 Scan " +
                    "enrollment code from mother and " +
                    "confirm the mother fingerprint. " +
                    "Current stage: " +
                    activationProgress.stage.label +
                    ". Provisioning then runs automatically " +
                    "for this phone own Cloudflare tunnel, " +
                    "DNS record and Firebase key. No " +
                    "secrets to enter.",
                color = AgtColors.Amber,
                fontSize = 12.sp
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    AgtCard {
        SectionTitle("HOW IT STAYS SAFE")
        Spacer(Modifier.height(10.dp))
        SafetyLine(
            "Every code carries a device key fingerprint " +
                "and a signature from that device."
        )
        SafetyLine(
            "Pairing and enrollment codes stop working " +
                "after ten minutes."
        )
        SafetyLine(
            "An enrollment code works once, only for the " +
                "one phone it names. The provisioner " +
                "burns it after one use."
        )
        SafetyLine(
            "Provisioning answers are signed by Phoenix " +
                "and sealed to the joining phone own " +
                "credential key. A wrong key or a " +
                "tampered answer is refused and nothing " +
                "is stored."
        )
        SafetyLine(
            "Scanning joins nothing. You compare the " +
                "fingerprint and confirm before anything " +
                "joins or is stored."
        )
        SafetyLine(
            "No code carries a tunnel token, a Firebase " +
                "key or the mother phone address, and no " +
                "secret is entered on any phone."
        )
    }
    if (peers.isNotEmpty()) {
        Spacer(Modifier.height(14.dp))
        SectionTitle("CONFIRMED ON THIS PHONE")
        Spacer(Modifier.height(10.dp))
        for (peer in peers) {
            AgtCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            peer.nodeName,
                            color = AgtColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            MeshPairingPayload.fingerprintForEyes(
                                peer.fingerprint
                            ).take(29),
                            color = AgtColors.TextDim,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    TintedPill(
                        peer.trust.title.uppercase(),
                        AgtColors.Gold
                    )
                }
                if ((motherFlavor || ownHostname != null) &&
                    peer.trust == MeshTrustLevel.FAMILY
                ) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Family pairing alone does not turn " +
                            "Cloudflare or Firebase live on " +
                            "that phone. 2 Show this code " +
                            "to fleet phone now. That phone " +
                            "taps 2 Scan enrollment code " +
                            "from mother and confirms.",
                        color = AgtColors.TextDim,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    GoldIconButton(
                        IconKind.Shield,
                        "2 Show fresh enrollment code",
                        onClick = { onShowEnrollment(peer) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
    Spacer(Modifier.height(14.dp))
    AgtCard {
        SectionTitle("AUTOMATIC PROVISIONING")
        Spacer(Modifier.height(8.dp))
        Text(
            activationStatus,
            color = AgtColors.TextPrimary,
            fontSize = 13.sp
        )
        if (!motherFlavor && ownHostname == null &&
            (enrolled ||
                activationState == NodeActivation.State.ERROR ||
                activationProgress.jobId != null)
        ) {
            Spacer(Modifier.height(12.dp))
            GhostButton(
                "Retry provisioning now",
                onClick = { runtime.activation.retryNow() },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Retry resumes the same filed job when " +
                    "one is already saved. It does not file " +
                    "a duplicate and no secret is entered.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
        }
    }
    Spacer(Modifier.height(14.dp))
    AgtCard {
        Text(
            "Choose how this phone stands",
            color = AgtColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Create my fleet: this phone becomes the mother " +
                "for your own fleet. The mother gate stands " +
                "ready and adding a phone is scan and approve " +
                "only. Provisioning then runs automatically " +
                "through Phoenix: each fleet phone gets its " +
                "own Cloudflare tunnel and its own DNS " +
                "record, Cloudflare carrying Tunnel and DNS " +
                "only, plus its own Firebase key sealed to " +
                "that phone alone. NovaBase stays live inside " +
                "the app. Nobody enters a secret on any " +
                "phone, and no mother token, address or " +
                "secret rides inside the Universal app.\n\n" +
                "Join existing fleet: scan the mother phone " +
                "invite and confirm the mother fingerprint. " +
                "That approval is the whole step. This phone " +
                "then receives its own agt address, tunnel " +
                "token and Firebase key automatically, " +
                "Phoenix signed and sealed to this phone. " +
                "The invite code works once and expires. It " +
                "is never the permanent address.\n\n" +
                "Standalone this phone only: shell, desk and " +
                "deployments work on this phone and local " +
                "network or poll roads. No public subdomain " +
                "exists until this phone joins a fleet.\n\n" +
                "Mother is a role the owner chooses, usually " +
                "the strongest phone. It is not locked to one " +
                "hardware model. One Universal app serves " +
                "every fleet phone, with no rebuild per " +
                "phone. Owning a fleet under your own " +
                "accounts comes later with a one time sign " +
                "in. You will never be asked to paste " +
                "secrets.",
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun PairingConfirmEnroll(
    code: FleetEnrollment.Code,
    expectedHostname: String,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val left = (code.expiresAtSec -
        System.currentTimeMillis() / 1000).coerceAtLeast(0)
    AgtCard {
        TintedPill("TRUE ENROLLMENT CODE", AgtColors.Emerald)
        Spacer(Modifier.height(14.dp))
        Text(
            "Join this phone to the fleet",
            color = AgtColors.TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "The mother signature checks out, this code was " +
                "made only for this phone, and it still has " +
                "about " + (left / 60) + " minutes of life. " +
                "Nothing is stored yet. Compare the mother " +
                "fingerprint below with the mother phone " +
                "screen, then confirm. Provisioning then " +
                "runs automatically: Phoenix links this " +
                "phone own Cloudflare tunnel and DNS " +
                "record and its own Firebase key, " +
                "Phoenix signed and sealed to this " +
                "phone alone. Its own address will be " +
                expectedHostname + ". NovaBase stays " +
                "live inside the app. That confirm is " +
                "the only step. No secrets to enter, " +
                "and it never uses the mother phone " +
                "tunnel or address.",
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(14.dp))
        SectionTitle("MOTHER FINGERPRINT")
        Spacer(Modifier.height(6.dp))
        Text(
            MeshPairingPayload.fingerprintForEyes(
                code.motherFingerprint
            ),
            color = AgtColors.TextPrimary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(16.dp))
        GoldIconButton(
            IconKind.Check,
            "This is my mother phone. Join fleet",
            onClick = onConfirm,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(
            "Cancel, join nothing",
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun SafetyLine(text: String) {
    Row(Modifier.padding(vertical = 4.dp)) {
        Box(
            Modifier
                .padding(top = 6.dp)
                .size(7.dp)
                .clip(CircleShape)
                .background(AgtColors.Emerald)
        )
        Spacer(Modifier.width(10.dp))
        Text(text, color = AgtColors.TextDim, fontSize = 13.sp)
    }
}

@Composable
private fun PairingShow(
    port: MeshPairingPort,
    motherFlavor: Boolean,
    ownHostnamePresent: Boolean,
    onScanEnroll: () -> Unit
) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    val own = remember(refresh) { port.ownIdentity() }
    val madeAt = remember(refresh) { System.currentTimeMillis() / 1000 }
    val code = remember(refresh) {
        val nonce = ByteArray(16)
        SecureRandom().nextBytes(nonce)
        val nonceWords =
            MeshPairingPayload.encodeBase64Url(nonce)
        port.rememberShownCode(
            nonceWords,
            (madeAt + MeshPairingPayload.MAX_LIFE_SECONDS) * 1000L
        )
        MeshPairingPayload.makeCode(
            familyId = own.familyId,
            nodeName = own.nodeName,
            publicKey = own.publicKey,
            nowSeconds = madeAt,
            nonce = nonce,
            sign = { port.sign(it) },
            endpoint = own.endpoint,
            appVersion = own.appVersion,
            deviceId = own.deviceId,
            capabilities = own.capabilities
        )
    }
    var now by remember(refresh) {
        mutableStateOf(System.currentTimeMillis() / 1000)
    }
    LaunchedEffect(refresh) {
        while (true) {
            now = System.currentTimeMillis() / 1000
            delay(1000)
        }
    }
    val left = (madeAt + MeshPairingPayload.MAX_LIFE_SECONDS - now)
        .coerceAtLeast(0)
    val bitmap = remember(code) { qrBitmap(code, 720) }
    val showNext = JoinFleetFlow.showNextAction(
        motherFlavor = motherFlavor,
        ownHostnamePresent = ownHostnamePresent
    )

    AgtCard {
        Text(
            own.nodeName,
            color = AgtColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(4.dp))
        Text(
            if (showNext != null) {
                "1 Show this code to mother. Mother taps " +
                    "1 Scan fleet phone code, scans this " +
                    "code and confirms Family trust. Mother " +
                    "then shows back an enrollment code " +
                    "made only for this phone. Then tap " +
                    "the gold button below and scan mother " +
                    "code. No tunnel is needed for either " +
                    "scan."
            } else if (own.familyId.isEmpty()) {
                "Join fleet code for this phone. Let the " +
                    "other phone scan it in Join fleet."
            } else {
                "Bound to your fleet family. Only a device " +
                    "in the same family can accept this code."
            },
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (left > 0 && bitmap != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(14.dp)
                ) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Join fleet code",
                        modifier = Modifier.size(248.dp)
                    )
                }
            } else {
                Box(
                    Modifier
                        .size(276.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(AgtColors.SurfaceHigh)
                        .border(
                            1.dp,
                            AgtColors.Stroke,
                            RoundedCornerShape(16.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (left > 0) {
                            "Code could not be drawn"
                        } else {
                            "This code has expired"
                        },
                        color = AgtColors.TextDim,
                        fontSize = 13.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        SectionTitle("FINGERPRINT")
        Spacer(Modifier.height(6.dp))
        Text(
            MeshPairingPayload.fingerprintForEyes(own.fingerprint),
            color = AgtColors.TextPrimary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Check this fingerprint matches on both screens " +
                "before trust is confirmed.",
            color = AgtColors.TextDim,
            fontSize = 12.sp
        )
        if (showNext != null) {
            Spacer(Modifier.height(16.dp))
            GoldIconButton(
                IconKind.Shield,
                JoinFleetFlow.SHOW_NEXT_LABEL,
                onClick = onScanEnroll,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Tap that only after mother scanned this " +
                    "code, confirmed Family trust and now " +
                    "shows enrollment code for this phone.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
        }
        if (motherFlavor || ownHostnamePresent) {
            Spacer(Modifier.height(14.dp))
            SectionTitle("MOTHER FINGERPRINT")
            Spacer(Modifier.height(6.dp))
            Text(
                "Nothing to copy and no secret to enter. " +
                    "Mother gate ready. Scan and approve " +
                    "a fleet phone and provisioning runs " +
                    "automatically through Phoenix. The " +
                    "mother public key rides inside each " +
                    "enrollment code, the joining phone " +
                    "pins it, and it is trusted only " +
                    "when its hash matches this " +
                    "fingerprint. The private key never " +
                    "leaves this phone, and joining never " +
                    "shares this phone tunnel or address.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                own.fingerprint,
                color = AgtColors.TextPrimary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TintedPill(
                if (left > 0) {
                    "WORKS FOR " + (left / 60) + ":" +
                        "%02d".format(left % 60)
                } else {
                    "EXPIRED"
                },
                if (left > 0) AgtColors.Emerald else AgtColors.Danger
            )
            GhostButton("Fresh code", onClick = {
                copied = false
                refresh++
            })
        }
        Spacer(Modifier.height(10.dp))
        GhostButton(
            if (copied) "Code copied" else "Copy code text",
            onClick = {
                val cm = context.getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as ClipboardManager
                cm.setPrimaryClip(
                    ClipData.newPlainText("AGT Join fleet code", code)
                )
                copied = true
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun qrBitmap(text: String, size: Int): android.graphics.Bitmap? {
    return try {
        val matrix = QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            size,
            size
        )
        val bitmap = android.graphics.Bitmap.createBitmap(
            size,
            size,
            android.graphics.Bitmap.Config.RGB_565
        )
        for (x in 0 until size) {
            for (y in 0 until size) {
                bitmap.setPixel(
                    x,
                    y,
                    if (matrix[x, y]) {
                        android.graphics.Color.BLACK
                    } else {
                        android.graphics.Color.WHITE
                    }
                )
            }
        }
        bitmap
    } catch (e: Exception) {
        null
    }
}

@Composable
private fun PairingScan(
    onCode: (String) -> Unit,
    title: String = "Scan a peer code",
    body: String = "Point the camera at the Join fleet code " +
        "on the other AGT phone. Frames stay on this phone. " +
        "Only an AGT family pairing code can pass, and even " +
        "then nothing joins until you confirm the trust level.",
    fieldLabel: String = "FAMILY PAIRING CODE"
) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var asked by remember { mutableStateOf(false) }
    var pasteOpen by remember { mutableStateOf(false) }
    var pasted by remember { mutableStateOf("") }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        asked = true
        granted = ok
    }

    AgtCard {
        Text(
            title,
            color = AgtColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        when {
            granted && cameraError == null -> {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(320.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                        .border(
                            1.dp,
                            AgtColors.Gold.copy(alpha = 0.55f),
                            RoundedCornerShape(16.dp)
                        )
                ) {
                    QrCameraView(
                        onCode = onCode,
                        onError = { cameraError = it }
                    )
                    Box(
                        Modifier
                            .align(Alignment.Center)
                            .size(210.dp)
                            .border(
                                2.dp,
                                AgtColors.Gold,
                                RoundedCornerShape(18.dp)
                            )
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Looking for the code",
                    color = AgtColors.Emerald,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            cameraError != null -> {
                Text(
                    cameraError ?: "",
                    color = AgtColors.Danger,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(12.dp))
                GhostButton(
                    "Try the camera again",
                    onClick = { cameraError = null },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            else -> {
                Text(
                    if (asked) {
                        "Camera permission was not given, so " +
                            "scanning cannot start. AGT asks " +
                            "only to read a Join fleet code " +
                            "on this screen. You can allow the " +
                            "camera, or paste a code instead."
                    } else {
                        "AGT needs the camera only to read a " +
                            "Join fleet code on this screen. " +
                            "Nothing is recorded and nothing is " +
                            "sent anywhere."
                    },
                    color = AgtColors.TextDim,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(14.dp))
                GoldIconButton(
                    IconKind.Phone,
                    "Allow camera",
                    onClick = { launcher.launch(Manifest.permission.CAMERA) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        GhostButton(
            if (pasteOpen) "Hide paste box" else "Paste a code instead",
            onClick = { pasteOpen = !pasteOpen },
            modifier = Modifier.fillMaxWidth()
        )
        if (pasteOpen) {
            Spacer(Modifier.height(12.dp))
            AgtField(
                value = pasted,
                onChange = { pasted = it },
                label = fieldLabel,
                singleLine = false,
                placeholder = "Paste the code text here"
            )
            Spacer(Modifier.height(10.dp))
            GoldIconButton(
                IconKind.Check,
                "Check this code",
                onClick = { onCode(pasted) },
                modifier = Modifier.fillMaxWidth(),
                enabled = pasted.isNotBlank()
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Pasted text is judged by the same fleet rule. " +
                    "A link or any other code is refused and " +
                    "never opened.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun PairingConfirm(
    peer: MeshPairingPayload.Peer,
    onCancel: () -> Unit,
    onConfirm: (MeshTrustLevel) -> Unit
) {
    var trust by remember(peer.fingerprint) {
        mutableStateOf(MeshTrustLevel.TRUSTED)
    }
    AgtCard {
        TintedPill("TRUE FAMILY CODE", AgtColors.Emerald)
        Spacer(Modifier.height(14.dp))
        Text(
            peer.nodeName,
            color = AgtColors.TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "The signature checks out and the code is still " +
                "alive. Nothing has joined yet. Compare the " +
                "fingerprint with the other screen, pick the " +
                "trust level, then confirm.",
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(14.dp))
        SectionTitle("PEER FINGERPRINT")
        Spacer(Modifier.height(6.dp))
        Text(
            MeshPairingPayload.fingerprintForEyes(peer.fingerprint),
            color = AgtColors.TextPrimary,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(16.dp))
        SectionTitle("TRUST LEVEL")
        Spacer(Modifier.height(10.dp))
        for (level in MeshTrustLevel.entries) {
            val picked = trust == level
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (picked) {
                            AgtColors.Gold.copy(alpha = 0.14f)
                        } else {
                            AgtColors.SurfaceHigh
                        }
                    )
                    .border(
                        1.dp,
                        if (picked) AgtColors.Gold else AgtColors.Stroke,
                        RoundedCornerShape(14.dp)
                    )
                    .clickable { trust = level }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .border(
                            2.dp,
                            if (picked) {
                                AgtColors.Gold
                            } else {
                                AgtColors.TextDim
                            },
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (picked) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(AgtColors.Gold)
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        level.title,
                        color = AgtColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        level.meaning,
                        color = AgtColors.TextDim,
                        fontSize = 12.sp
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (trust == MeshTrustLevel.FAMILY) {
            Text(
                "Family trust also makes the one time " +
                    "enrollment code for that phone, so it " +
                    "can claim its own tunnel, address and " +
                    "Firebase key. It never shares this " +
                    "phone address.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(10.dp))
        }
        Spacer(Modifier.height(6.dp))
        GoldIconButton(
            IconKind.Check,
            "Confirm " + trust.title + " trust",
            onClick = { onConfirm(trust) },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(
            "Cancel, join nothing",
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun PairingRefused(
    message: String,
    enrollRetry: Boolean = false,
    onScanAgain: () -> Unit,
    onHome: () -> Unit
) {
    AgtCard {
        TintedPill("REFUSED", AgtColors.Danger)
        Spacer(Modifier.height(14.dp))
        Text(
            message,
            color = AgtColors.TextPrimary,
            fontSize = 15.sp
        )
        Spacer(Modifier.height(16.dp))
        GoldIconButton(
            IconKind.Refresh,
            JoinFleetFlow.refusedRetryLabel(enrollRetry),
            onClick = onScanAgain,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(
            "Back to Join fleet",
            onClick = onHome,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun PairingDone(
    done: PairingStep.Done,
    runtime: AgtRuntime,
    onHome: () -> Unit
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val enrollment = done.enrollmentCode
    val activationState by runtime.activation.state
        .collectAsState()
    val activationProgress by runtime.activation.progress
        .collectAsState()
    val bitmap = remember(enrollment) {
        enrollment?.let { qrBitmap(it, 720) }
    }
    AgtCard {
        TintedPill(
            if (done.saved) "CONFIRMED" else "NOT SAVED",
            if (done.saved) AgtColors.Emerald else AgtColors.Danger
        )
        Spacer(Modifier.height(14.dp))
        Text(
            done.peerName,
            color = AgtColors.TextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Text(
            done.message,
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        if (enrollment != null) {
            Spacer(Modifier.height(16.dp))
            SectionTitle("2 SHOW THIS CODE TO FLEET PHONE NOW")
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                if (bitmap != null) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(14.dp)
                    ) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Enrollment code",
                            modifier = Modifier.size(248.dp)
                        )
                    }
                } else {
                    Text(
                        "The code could not be drawn. Copy " +
                            "the code text below instead.",
                        color = AgtColors.TextDim,
                        fontSize = 13.sp
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "On fleet phone, open Join fleet and tap " +
                    "2 Scan enrollment code from mother. " +
                    "This code works once, only for that " +
                    "phone, for ten minutes. Fleet phone " +
                    "confirms this mother fingerprint, " +
                    "then asks out through normal " +
                    "internet and its tunnel opens after " +
                    "joining.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(10.dp))
            GhostButton(
                if (copied) "Enrollment code copied"
                else "Copy enrollment code text",
                onClick = {
                    val cm = context.getSystemService(
                        Context.CLIPBOARD_SERVICE
                    ) as ClipboardManager
                    cm.setPrimaryClip(
                        ClipData.newPlainText(
                            "AGT enrollment code", enrollment
                        )
                    )
                    copied = true
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (done.liveProgress) {
            Spacer(Modifier.height(16.dp))
            SectionTitle("LIVE PROVISIONING")
            Spacer(Modifier.height(8.dp))
            Text(
                ProvisioningProgress.statusText(
                    activationState.name,
                    activationProgress
                ),
                color = AgtColors.TextPrimary,
                fontSize = 13.sp
            )
            val enrolledNow = !runtime.store.loadSettings()
                .activationInvite.isNullOrBlank()
            if (JoinFleetFlow.shouldShowRetry(
                    enrolled = enrolledNow,
                    stateName = activationState.name,
                    jobId = activationProgress.jobId
                )
            ) {
                Spacer(Modifier.height(12.dp))
                GhostButton(
                    "Retry provisioning now",
                    onClick = {
                        runtime.activation.retryNow()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Retry resumes the same filed job when " +
                        "one is already saved. It does not " +
                        "file a duplicate and no secret " +
                        "is entered.",
                    color = AgtColors.TextDim,
                    fontSize = 12.sp
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        GoldIconButton(
            IconKind.Check,
            "Back to Join fleet",
            onClick = onHome,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * The camera reader. Preview and frame reading run through the
 * phone camera door. Frames are decoded on this phone by the
 * bundled reader and dropped at once. The first code text of
 * any kind is handed up for judging, so a foreign code meets
 * the plain refusal instead of being silently ignored.
 */
@Composable
private fun QrCameraView(
    onCode: (String) -> Unit,
    onError: (String) -> Unit
) {
    val context = LocalContext.current
    val controller = remember {
        QrCameraController(context.applicationContext, onCode, onError)
    }
    DisposableEffect(controller) {
        onDispose { controller.close() }
    }
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).also { view ->
                view.surfaceTextureListener = controller
                if (view.isAvailable) {
                    view.surfaceTexture?.let { texture ->
                        controller.onSurfaceTextureAvailable(
                            texture,
                            view.width,
                            view.height
                        )
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize()
    )
}

private class QrCameraController(
    private val context: Context,
    private val onCode: (String) -> Unit,
    private val onError: (String) -> Unit
) : TextureView.SurfaceTextureListener {

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var delivered = false
    private var closed = false
    private val mainHandler = Handler(context.mainLooper)

    override fun onSurfaceTextureAvailable(
        surface: SurfaceTexture,
        width: Int,
        height: Int
    ) {
        open(surface)
    }

    override fun onSurfaceTextureSizeChanged(
        surface: SurfaceTexture,
        width: Int,
        height: Int
    ) = Unit

    override fun onSurfaceTextureDestroyed(
        surface: SurfaceTexture
    ): Boolean {
        close()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    @SuppressLint("MissingPermission")
    private fun open(previewTexture: SurfaceTexture) {
        if (closed) return
        val manager = context.getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager
        val cameraId = try {
            manager.cameraIdList.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        } catch (e: Exception) {
            null
        }
        if (cameraId == null) {
            fail("No camera was found on this phone. Paste a code instead.")
            return
        }
        val workThread = HandlerThread("agtFamilyScan")
        workThread.start()
        thread = workThread
        val workHandler = Handler(workThread.looper)
        handler = workHandler
        val imageReader = ImageReader.newInstance(
            1280,
            720,
            ImageFormat.YUV_420_888,
            2
        )
        reader = imageReader
        imageReader.setOnImageAvailableListener(
            { source -> readFrame(source) },
            workHandler
        )
        previewTexture.setDefaultBufferSize(1280, 720)
        val previewSurface = Surface(previewTexture)
        try {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        startSession(device, previewSurface, imageReader)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (!delivered && !closed) {
                            fail(
                                "The camera stopped before a code " +
                                    "was read. Try again."
                            )
                        }
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (!delivered && !closed) {
                            fail(
                                "The camera could not start on " +
                                    "this phone. Paste a code instead."
                            )
                        }
                    }
                },
                workHandler
            )
        } catch (e: SecurityException) {
            fail(
                "Camera permission is not given, so scanning " +
                    "cannot start. Paste a code instead."
            )
        } catch (e: Exception) {
            fail(
                "The camera could not start on this phone. " +
                    "Paste a code instead."
            )
        }
    }

    private fun startSession(
        device: CameraDevice,
        previewSurface: Surface,
        imageReader: ImageReader
    ) {
        try {
            device.createCaptureSession(
                listOf(previewSurface, imageReader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(
                        captureSession: CameraCaptureSession
                    ) {
                        session = captureSession
                        try {
                            val request = device.createCaptureRequest(
                                CameraDevice.TEMPLATE_PREVIEW
                            ).apply {
                                addTarget(previewSurface)
                                addTarget(imageReader.surface)
                                set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest
                                        .CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                )
                            }
                            captureSession.setRepeatingRequest(
                                request.build(),
                                null,
                                handler
                            )
                        } catch (e: Exception) {
                            if (!delivered && !closed) {
                                fail(
                                    "The camera preview could not " +
                                        "start on this phone."
                                )
                            }
                        }
                    }

                    override fun onConfigureFailed(
                        captureSession: CameraCaptureSession
                    ) {
                        if (!delivered && !closed) {
                            fail(
                                "The camera preview could not " +
                                    "start on this phone."
                            )
                        }
                    }
                },
                handler
            )
        } catch (e: Exception) {
            if (!delivered && !closed) {
                fail("The camera preview could not start on this phone.")
            }
        }
    }

    private fun readFrame(source: ImageReader) {
        val image = try {
            source.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            if (delivered || closed) return
            val plane = image.planes.firstOrNull() ?: return
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val width = image.width
            val height = image.height
            val data = ByteArray(width * height)
            if (pixelStride == 1 && rowStride == width) {
                buffer.get(data, 0, minOf(data.size, buffer.remaining()))
            } else {
                val row = ByteArray(rowStride)
                for (y in 0 until height) {
                    buffer.position(y * rowStride)
                    val take = minOf(rowStride, buffer.remaining())
                    buffer.get(row, 0, take)
                    for (x in 0 until width) {
                        val at = x * pixelStride
                        if (at < take) data[y * width + x] = row[at]
                    }
                }
            }
            val text = decode(data, width, height)
            if (text != null && !delivered && !closed) {
                delivered = true
                mainHandler.post { onCode(text) }
            }
        } catch (e: Exception) {
            // One bad frame means nothing. The next frame may read.
        } finally {
            image.close()
        }
    }

    private fun decode(data: ByteArray, width: Int, height: Int): String? {
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
        )
        val reader = QRCodeReader()
        val source = PlanarYUVLuminanceSource(
            data,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        try {
            return reader.decode(
                BinaryBitmap(HybridBinarizer(source)),
                hints
            ).text
        } catch (e: Exception) {
            // Fall through to the inverted reading below.
        }
        return try {
            reader.decode(
                BinaryBitmap(HybridBinarizer(source.invert())),
                hints
            ).text
        } catch (e: Exception) {
            null
        }
    }

    private fun fail(message: String) {
        mainHandler.post { if (!closed) onError(message) }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            session?.close()
        } catch (e: Exception) {
            // Closing twice is harmless here.
        }
        try {
            camera?.close()
        } catch (e: Exception) {
            // Closing twice is harmless here.
        }
        try {
            reader?.close()
        } catch (e: Exception) {
            // Closing twice is harmless here.
        }
        session = null
        camera = null
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
    }
}
