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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.novainc.agt.activation.NodeActivation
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
 * Join fleet, inside Extension and Settings. The mother phone
 * stands separate with its own tunnel and address. The mother
 * gate office runs locally inside the mother AGT and fleet
 * phones reach it through the mother phone own tunnel. Every
 * fleet phone joins under its own identity and gets its own
 * tunnel, its own address and its own Firebase key from that
 * local gate office. There is no hosted activation service.
 * No fleet phone ever shares the mother subdomain.
 *
 * The road on screen: the joining phone shows its code, the
 * mother phone scans it and confirms family trust, the mother
 * phone then shows a one time enrollment code bound to that
 * joining phone, and the joining phone scans that code and
 * confirms the mother fingerprint. Only then is the invite
 * stored and activation asked to run.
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
        val enrollmentCode: String? = null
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
                canMint = canMint,
                mintFamilyId = mintFamilyId,
                runtime = runtime,
                onShow = { step = PairingStep.Show },
                onScan = { step = PairingStep.Scan },
                onScanEnroll = { step = PairingStep.ScanEnroll }
            )
            is PairingStep.Show -> PairingShow(port = port)
            is PairingStep.Scan -> PairingScan(
                onCode = { judge(it) }
            )
            is PairingStep.ScanEnroll -> PairingScan(
                onCode = { judgeEnroll(it) },
                title = "Scan the enrollment code",
                body = "Point the camera at the enrollment code " +
                    "on the mother phone, or paste it below. It " +
                    "works once, only for this phone, for ten " +
                    "minutes. Nothing joins until you compare " +
                    "the mother fingerprint and confirm.",
                fieldLabel = "ENROLLMENT CODE"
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
                                    "Enrollment accepted. The " +
                                        "mother public key from " +
                                        "the code is stored on " +
                                        "this phone, and this " +
                                        "phone is registering " +
                                        "with the mother gate " +
                                        "office through the " +
                                        "mother phone own tunnel " +
                                        "for its own tunnel, " +
                                        "address and Firebase " +
                                        "key. Its own address " +
                                        "will be " +
                                        expectedHostname + ". It " +
                                        "never uses the mother " +
                                        "phone address. If the " +
                                        "mother phone is offline, " +
                                        "this phone keeps " +
                                        "retrying on its own. If " +
                                        "the ten minutes pass " +
                                        "before the mother phone " +
                                        "answers, scan a fresh " +
                                        "code from the mother " +
                                        "phone.",
                                saved = true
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
                                " Show the enrollment code below " +
                                    "to that phone now. It works " +
                                    "once, only for that phone, " +
                                    "for ten minutes. That phone " +
                                    "learns the mother public " +
                                    "key from the code, then " +
                                    "registers with the mother " +
                                    "gate office through this " +
                                    "phone own tunnel and gets " +
                                    "its own tunnel, its own " +
                                    "address and its own " +
                                    "Firebase key. It never " +
                                    "shares this phone address."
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
    canMint: Boolean,
    mintFamilyId: String,
    runtime: AgtRuntime,
    onShow: () -> Unit,
    onScan: () -> Unit,
    onScanEnroll: () -> Unit
) {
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
                "for your own fleet. The mother gate office " +
                "runs locally on the mother phone, inside " +
                "this app, and fleet phones reach it " +
                "through the mother phone own tunnel. Your " +
                "own Cloudflare and Firebase credentials " +
                "are entered on the mother phone and stored " +
                "encrypted there. There is no hosted " +
                "activation account or service to deploy, " +
                "and no mother token, address or secret " +
                "rides inside the Universal app. Cloudflare " +
                "is used only for tunnels and DNS records, " +
                "so each fleet phone gets its own tunnel " +
                "and its own address.\n\n" +
                "Join existing fleet: scan the mother phone " +
                "invite. The mother approves this phone, " +
                "then the mother gate office on the mother " +
                "phone gives this phone its own agt " +
                "address, tunnel token and Firebase key, " +
                "signed with the mother identity. This " +
                "phone verifies that answer with the mother " +
                "public key it learned from the enrollment " +
                "code. The invite code works once and " +
                "expires. It is never the permanent " +
                "address.\n\n" +
                "Standalone this phone only: shell, desk and " +
                "deployments work on this phone and local " +
                "network or poll roads. No public subdomain " +
                "exists until cloud setup is added.\n\n" +
                "Mother is a role the owner chooses, usually " +
                "the strongest phone. It is not locked to one " +
                "hardware model. One Universal app serves " +
                "every fleet phone, with no rebuild per phone.",
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
    }
    if (motherFlavor || canMint) {
        Spacer(Modifier.height(14.dp))
        MotherGateSetupCard(runtime = runtime)
    }
    Spacer(Modifier.height(14.dp))
    AgtCard {
        Text(
            when {
                ownHostname != null -> "This phone is in the fleet"
                motherFlavor -> "Mother phone"
                enrolled -> "Enrollment stored on this phone"
                else -> "Join this phone to the fleet"
            },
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
                        "Firebase key. Add another phone by " +
                        "scanning the code it shows in Join " +
                        "fleet, then show it the enrollment " +
                        "code made here."
                motherFlavor ->
                    "This mother phone stands separate with " +
                        "its own tunnel and address. It never " +
                        "shares them. To add a fleet phone, " +
                        "open Join fleet on that phone, scan " +
                        "the code it shows here, confirm " +
                        "family trust, then show that phone " +
                        "the one time enrollment code made " +
                        "here. That phone then gets its own " +
                        "tunnel, address and Firebase key."
                enrolled ->
                    "The mother phone enrollment code and " +
                        "the mother public key from it are " +
                        "stored here. This phone is " +
                        "registering with the mother gate " +
                        "office through the mother phone " +
                        "own tunnel for its own tunnel and " +
                        "Firebase key. Its own address " +
                        "will be " + expectedHostname +
                        ". If the mother phone is offline, " +
                        "this phone keeps retrying on its " +
                        "own. If the code life passes " +
                        "before the mother phone answers, " +
                        "scan a fresh code from the mother " +
                        "phone. It never uses the mother " +
                        "phone tunnel or address."
                else ->
                    "Tap Join fleet and show this phone code " +
                        "to the mother phone. The mother " +
                        "phone scans it, confirms family " +
                        "trust, and shows back a one time " +
                        "enrollment code made only for this " +
                        "phone. Scan that code here and " +
                        "confirm the mother fingerprint. " +
                        "This phone then gets its own " +
                        "tunnel, its own address " +
                        expectedHostname + " and its own " +
                        "Firebase key. It never uses the " +
                        "mother phone tunnel or address."
            },
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(16.dp))
        if (motherFlavor || ownHostname != null) {
            GoldIconButton(
                IconKind.Shield,
                "Add a phone to the fleet",
                onClick = onScan,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            GhostButton(
                "Show my code",
                onClick = onShow,
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            GoldIconButton(
                IconKind.Shield,
                "Join fleet",
                onClick = onShow,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            GhostButton(
                "Scan enrollment code from mother phone",
                onClick = onScanEnroll,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            GhostButton(
                "Scan a peer code",
                onClick = onScan,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (!gateReady && ownHostname == null && !motherFlavor) {
            Spacer(Modifier.height(12.dp))
            Text(
                "Mother gate office: scan an enrollment " +
                    "code from the mother phone. That code " +
                    "teaches this phone the mother public " +
                    "key, and every signed answer from " +
                    "the gate office verifies against " +
                    "that stored key. If the mother phone " +
                    "is offline, joining waits and this " +
                    "phone keeps retrying. Deployments " +
                    "already running on fleet phones keep " +
                    "running through their own tunnels.",
                color = AgtColors.Amber,
                fontSize = 12.sp
            )
        }
    }
    if (canMint) {
        Spacer(Modifier.height(14.dp))
        PendingApprovals(
            runtime = runtime,
            familyId = mintFamilyId
        )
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
                "one phone it names. The mother gate " +
                "office burns it after one use."
        )
        SafetyLine(
            "The enrollment code teaches the joining " +
                "phone the mother public key. Signed " +
                "answers from the mother gate office " +
                "verify against that stored key, and " +
                "there is no hosted activation service."
        )
        SafetyLine(
            "Scanning joins nothing. You compare the " +
                "fingerprint and confirm before anything " +
                "joins or is stored."
        )
        SafetyLine(
            "No code carries a tunnel token, a Firebase " +
                "key or the mother phone address."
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
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

/** Mother gate office setup, shown on the mother phone and
 * on a phone that can mint for its fleet. The gate office
 * runs locally inside this app and fleet phones reach it
 * through this phone own tunnel. The owner enters a limited
 * Cloudflare token and the Firebase service account JSON
 * here, on the mother phone. Both are stored encrypted by
 * the runtime and are never displayed back. The fields
 * start empty on every visit, show masked text while
 * typing, and clear as soon as a save finishes, saved or
 * not, so no secret stays on screen. Either field may be
 * left blank to keep the value already saved. */
@Composable
private fun MotherGateSetupCard(runtime: AgtRuntime) {
    var cloudflareToken by remember { mutableStateOf("") }
    var firebaseJson by remember { mutableStateOf("") }
    var status by remember {
        mutableStateOf(
            "Checking mother gate setup on this phone."
        )
    }
    LaunchedEffect(Unit) {
        status = withContext(Dispatchers.IO) {
            runtime.motherGateSetupStatus()
        }
    }
    var note by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AgtCard {
        SectionTitle("MOTHER GATE OFFICE SETUP")
        Spacer(Modifier.height(8.dp))
        Text(
            "The mother gate office runs locally on this " +
                "mother phone, inside AGT. Fleet phones " +
                "reach it through this phone own tunnel " +
                "to register, renew, wait for approval " +
                "and be approved. Answers are signed " +
                "with the mother identity on this phone. " +
                "There is no hosted activation service.\n\n" +
                "Enter your own credentials here, on the " +
                "mother phone only. They are stored " +
                "encrypted on this phone and never shown " +
                "again. The Cloudflare token is used " +
                "only to create each fleet phone own " +
                "tunnel and DNS record. The Firebase " +
                "service account is used only to mint " +
                "each fleet phone own Firebase key. If " +
                "this mother phone goes offline, " +
                "deployments already running on fleet " +
                "phones keep running through their own " +
                "tunnels. Only new joins and key " +
                "renewals wait for the mother phone.",
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(12.dp))
        Text(
            status,
            color = AgtColors.TextPrimary,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(14.dp))
        SecureSecretField(
            value = cloudflareToken,
            onChange = { cloudflareToken = it },
            label = "CLOUDFLARE LIMITED TOKEN",
            placeholder = "Paste the limited token",
            singleLine = true
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Make a limited Cloudflare API token with " +
                "Tunnel Edit and DNS Edit for " +
                "novamail.store only. Nothing wider. " +
                "Leave this blank to keep the token " +
                "already saved on this phone.",
            color = AgtColors.TextDim,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(14.dp))
        SecureSecretField(
            value = firebaseJson,
            onChange = { firebaseJson = it },
            label = "FIREBASE SERVICE ACCOUNT JSON",
            placeholder = "Paste the whole service account JSON",
            singleLine = false
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Paste the whole Firebase service account " +
                "JSON for your own Firebase project. " +
                "Leave this blank to keep the service " +
                "account already saved on this phone.",
            color = AgtColors.TextDim,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(14.dp))
        GoldIconButton(
            IconKind.Check,
            if (saving) {
                "Saving on this phone"
            } else {
                "Save mother gate secrets"
            },
            onClick = {
                val token = cloudflareToken
                val json = firebaseJson
                saving = true
                note = ""
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runtime.saveMotherGateSecrets(
                            token, json
                        )
                    }
                    cloudflareToken = ""
                    firebaseJson = ""
                    saving = false
                    status = withContext(Dispatchers.IO) {
                        runtime.motherGateSetupStatus()
                    }
                    note = if (saved) {
                        "Saved encrypted on this mother " +
                            "phone. Both fields were " +
                            "cleared. Stored values are " +
                            "never displayed."
                    } else {
                        "Not saved. Check the values and " +
                            "enter them again. Both " +
                            "fields were cleared so no " +
                            "secret stays on screen."
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !saving &&
                (cloudflareToken.isNotBlank() ||
                    firebaseJson.isNotBlank())
        )
        if (note.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(note, color = AgtColors.TextDim, fontSize = 12.sp)
        }
    }
}

/** A masked secret entry field. Text is hidden while
 * typing and pasting, autocorrect stays off, and the
 * caller clears the value as soon as the save finishes.
 * Stored values are never loaded into this field. */
@Composable
private fun SecureSecretField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String,
    singleLine: Boolean
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            label,
            color = AgtColors.TextDim,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = singleLine,
            minLines = if (singleLine) 1 else 3,
            maxLines = if (singleLine) 1 else 6,
            visualTransformation =
                PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password
            ),
            textStyle = TextStyle(
                color = AgtColors.TextPrimary,
                fontSize = 15.sp
            ),
            cursorBrush = SolidColor(AgtColors.Gold),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(AgtColors.SurfaceHigh)
                .border(
                    1.dp,
                    AgtColors.Stroke,
                    RoundedCornerShape(12.dp)
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(
                        placeholder,
                        color = AgtColors.TextDim,
                        fontSize = 15.sp
                    )
                }
                inner()
            }
        )
    }
}

/** Pending registrations the mother phone or an active
 * fleet phone can approve. Shown whenever this phone can
 * mint for the fleet, and it reads the pending list from
 * the mother gate office endpoint through the mother phone
 * own tunnel. On the mother phone that endpoint is the
 * local gate office on this same phone. This is the second
 * road beside the enrollment code: a joining phone that
 * already holds the mother key registers as pending, gets
 * no secrets, and activates itself after approval here.
 * When the mother phone is offline the list cannot load,
 * and deployments already running on fleet phones keep
 * running through their own tunnels meanwhile. */
@Composable
private fun PendingApprovals(
    runtime: AgtRuntime,
    familyId: String
) {
    var pending by remember {
        mutableStateOf<List<Pair<String, String>>>(emptyList())
    }
    var note by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(familyId, refresh) {
        if (familyId.isNotBlank()) {
            loaded = false
            pending = withContext(Dispatchers.IO) {
                runtime.activation.pendingNodes(familyId)
            }
            loaded = true
        }
    }
    AgtCard {
        SectionTitle("WAITING FOR APPROVAL")
        Spacer(Modifier.height(8.dp))
        Text(
            when {
                familyId.isBlank() ->
                    "This phone family is not known here " +
                        "yet, so pending phones cannot be " +
                        "listed from the mother gate " +
                        "office. Use the enrollment code " +
                        "road above."
                !loaded ->
                    "Checking the mother gate office " +
                        "through the mother phone own " +
                        "tunnel for phones waiting to join."
                pending.isEmpty() ->
                    "No phone is waiting for approval " +
                        "at the mother gate office. If a " +
                        "phone should be waiting, check " +
                        "the mother phone is online and " +
                        "the gate office setup above is " +
                        "saved, then check again. " +
                        "Deployments already running on " +
                        "fleet phones keep running " +
                        "through their own tunnels while " +
                        "the mother phone is offline."
                else ->
                    "These phones registered with the " +
                        "mother gate office and wait. " +
                        "They hold no tunnel, address or " +
                        "Firebase key until you approve " +
                        "one. Compare the fingerprint " +
                        "with that phone screen first. " +
                        "Approval goes to the local " +
                        "mother gate office endpoint " +
                        "through the mother phone own " +
                        "tunnel."
            },
            color = AgtColors.TextDim,
            fontSize = 13.sp
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(
            "Check again",
            onClick = { refresh++ },
            modifier = Modifier.fillMaxWidth()
        )
        for ((fingerprint, deviceId) in pending) {
            Spacer(Modifier.height(12.dp))
            Text(
                deviceId,
                color = AgtColors.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                MeshPairingPayload.fingerprintForEyes(fingerprint)
                    .take(29),
                color = AgtColors.TextDim,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.height(8.dp))
            GoldIconButton(
                IconKind.Check,
                "Approve this phone",
                onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            runtime.activation.approveNode(
                                fingerprint, familyId
                            )
                        }
                        note = if (ok) {
                            "Approved at the mother gate " +
                                "office. That phone " +
                                "activates itself on its " +
                                "next check, with its own " +
                                "tunnel, address and " +
                                "Firebase key."
                        } else {
                            "Approval did not land. The " +
                                "mother phone may be " +
                                "offline, or the gate " +
                                "office setup is not saved " +
                                "yet. Check the mother " +
                                "phone and try again. " +
                                "Nothing was approved."
                        }
                        if (ok) {
                            pending = pending.filter {
                                it.first != fingerprint
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (note.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(note, color = AgtColors.TextDim, fontSize = 12.sp)
        }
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
                "screen, then confirm. This phone then " +
                "stores the mother public key from this " +
                "code and registers with the mother gate " +
                "office through the mother phone own " +
                "tunnel for its own tunnel and Firebase " +
                "key, verifying every signed answer " +
                "against that stored mother key. If the " +
                "mother phone is offline, this phone " +
                "keeps retrying on its own. Its own " +
                "address will be " + expectedHostname +
                ". It never uses the mother phone tunnel " +
                "or address.",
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
private fun PairingShow(port: MeshPairingPort) {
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

    AgtCard {
        Text(
            own.nodeName,
            color = AgtColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(4.dp))
        Text(
            if (own.familyId.isEmpty()) {
                "Join fleet code for this phone. Let the " +
                    "mother phone scan it in Join fleet. The " +
                    "mother phone then shows back a one time " +
                    "enrollment code made only for this phone."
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
        if (own.familyId.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            SectionTitle("MOTHER FINGERPRINT")
            Spacer(Modifier.height(6.dp))
            Text(
                "Nothing to copy. The mother gate office " +
                    "runs on this phone and signs answers " +
                    "with this mother identity. The " +
                    "mother public key rides inside each " +
                    "enrollment code, the joining phone " +
                    "stores it, and it is trusted only " +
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
            "Scan again",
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
    onHome: () -> Unit
) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val enrollment = done.enrollmentCode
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
            SectionTitle("ENROLLMENT CODE FOR THAT PHONE")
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
                "On that phone, open Join fleet and tap Scan " +
                    "enrollment code from mother phone. This " +
                    "code works once, only for that phone, " +
                    "for ten minutes.",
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
        Spacer(Modifier.height(16.dp))
        GoldIconButton(
            IconKind.Check,
            "Done",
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
