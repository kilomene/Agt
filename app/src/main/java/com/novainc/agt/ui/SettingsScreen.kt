package com.novainc.agt.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.BuildConfig
import com.novainc.agt.core.AgtConfig
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.core.Deployment
import com.novainc.agt.features.QueueEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings is a status page, not a setup form. The mother
 * tunnel token and the Supabase anon key live in the repo
 * GitHub secrets and ship in the owner build by CI. The
 * Phoenix trust key ships inside the app. Fleet phones get
 * their own tunnel, address and Firebase key from automatic
 * Phoenix provisioning after scan and approve in Join
 * fleet. Mother gate ready, Cloudflare Tunnel and DNS
 * linked, Firebase linked, NovaBase live. Nobody enters a
 * secret on any phone, and nothing secret is pasted here.
 */
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { AgtRuntime.get(context) }
    val activationState by runtime.activation.state
        .collectAsState()
    val activationProgress by runtime.activation.progress
        .collectAsState()
    var settings by remember { mutableStateOf(runtime.store.loadSettings()) }
    // The dashboard's first run state (dashboard setup
    // build): whether a dashboard password exists yet, and
    // while none does, the setup code the website asks for.
    // Refreshed on the same 5 second cadence below, so the
    // card turns over on its own the moment the owner sets
    // the password on the website.
    var dashboardPasswordSet by remember {
        mutableStateOf(runtime.dashboardStore.passwordRecord() != null)
    }
    var dashboardSetupCode by remember {
        mutableStateOf(runtime.dashboardStore.setupCode())
    }
    // The desk's live state and, when it cannot start, the
    // failure in its own words: the desk must never fail
    // silently again. Refreshed on the same 5 second cadence.
    var deskState by remember {
        mutableStateOf(runtime.deskSupervisor.state.value)
    }
    var deskError by remember {
        mutableStateOf(runtime.deskSupervisor.lastError.value)
    }
    // Grammar generation 2 housekeeping surfaces: soft-deleted
    // deployments inside their restore window, and the offline
    // action queue. Polled on the usual 5 second cadence.
    var deleted by remember { mutableStateOf<List<Deployment>>(emptyList()) }
    var queued by remember { mutableStateOf<List<QueueEntry>>(emptyList()) }
    var confirmPurgeId by remember { mutableStateOf<String?>(null) }
    var showJoinFleet by remember { mutableStateOf(false) }
    if (showJoinFleet) {
        MeshPairingScreen(onBack = { showJoinFleet = false })
        return
    }
    VisibleLaunchedEffect(Unit) {
        while (true) {
            val io = withContext(Dispatchers.IO) {
                Pair(
                    runtime.store.loadDeployments().filter { it.deletedAt != null },
                    runtime.featureOfflineQueue.entries()
                )
            }
            deleted = io.first
            queued = io.second
            val dash = withContext(Dispatchers.IO) {
                Pair(
                    runtime.dashboardStore.passwordRecord() != null,
                    runtime.dashboardStore.setupCode()
                )
            }
            settings = withContext(Dispatchers.IO) {
                runtime.store.loadSettings()
            }
            deskState = runtime.deskSupervisor.state.value
            deskError = runtime.deskSupervisor.lastError.value
            dashboardPasswordSet = dash.first
            dashboardSetupCode = dash.second
            delay(5000)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Text("Settings", color = AgtColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("Status only. This app sets itself up.", color = AgtColors.TextDim, fontSize = 13.sp)
        Spacer(Modifier.height(16.dp))
        AgtCard {
            Text("CONNECTION CONFIG", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            val ownerFlavor = BuildConfig.FLAVOR_NAME ==
                com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C
            Text(
                if (ownerFlavor) {
                    "Mother gate ready. Cloudflare Tunnel and " +
                        "DNS linked. Firebase linked. NovaBase " +
                        "live. The mother phone stands separate " +
                        "with its own tunnel and never shares " +
                        "it. Every fleet phone joins by scan " +
                        "and approve in Join fleet, then " +
                        "provisioning runs automatically " +
                        "through Phoenix: its own tunnel, " +
                        "address and Firebase key, Phoenix " +
                        "signed and sealed to that phone " +
                        "alone. It never uses the mother " +
                        "phone tunnel or address. No secrets " +
                        "are entered on any phone. The " +
                        "NovaBase desk inside the app makes " +
                        "its own key on this phone."
                } else {
                    "Fleet provisioning is live below. " +
                        "Current stage: " +
                        activationProgress.stage.label +
                        ". This phone joins by scan and " +
                        "approve in Join fleet, then Phoenix " +
                        "creates this phone own Cloudflare " +
                        "tunnel and DNS record and mints its " +
                        "own Firebase key, sealed to this " +
                        "phone alone. It never shares the " +
                        "mother tunnel, address or Firebase " +
                        "key. No secrets are entered on " +
                        "this phone."
                },
                color = AgtColors.TextPrimary, fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            // The token row tells the gated truth: this node
            // own token, the baked owner token in the owner
            // flavor only, else waiting for activation. A
            // Universal phone never reads the baked shared
            // token as its own.
            StatusRow(
                "Cloudflare tunnel token",
                when {
                    !settings.nodeTunnelToken.isNullOrBlank() ->
                        "This node own tunnel token"
                    ownerFlavor && AgtConfig.TUNNEL_TOKEN.isNotEmpty() ->
                        "Ships in this owner build"
                    ownerFlavor -> "Missing from this build"
                    else -> "Waiting to join the fleet"
                },
                when {
                    !settings.nodeTunnelToken.isNullOrBlank() ->
                        AgtColors.Emerald
                    ownerFlavor && AgtConfig.TUNNEL_TOKEN.isNotEmpty() ->
                        AgtColors.Emerald
                    ownerFlavor -> AgtColors.Danger
                    else -> AgtColors.Amber
                }
            )
            StatusRow(
                "NovaBase desk",
                when (deskState) {
                    com.novainc.agt.legs.DeskSupervisor.State.RUNNING ->
                        "Running inside this app"
                    com.novainc.agt.legs.DeskSupervisor.State.STARTING ->
                        "Starting"
                    com.novainc.agt.legs.DeskSupervisor.State.FAILED ->
                        "Error: " + (deskError ?: "the desk could not start")
                    com.novainc.agt.legs.DeskSupervisor.State.UNSUPPORTED ->
                        deskError
                            ?: "Not shipped yet for this phone CPU"
                    com.novainc.agt.legs.DeskSupervisor.State.STOPPED ->
                        "Stopped"
                },
                when (deskState) {
                    com.novainc.agt.legs.DeskSupervisor.State.RUNNING ->
                        AgtColors.Emerald
                    com.novainc.agt.legs.DeskSupervisor.State.STARTING,
                    com.novainc.agt.legs.DeskSupervisor.State.UNSUPPORTED ->
                        AgtColors.Amber
                    else -> AgtColors.Danger
                }
            )
            StatusRow(
                "Phoenix trust key",
                "Ships in this build",
                AgtColors.Emerald
            )
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("JOIN FLEET", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            val ownFingerprint = remember {
                runtime.activation.fingerprint()
            }
            val ownHostname = settings.nodeTunnelHostname?.takeIf {
                com.novainc.agt.activation.NodeActivation
                    .isOwnNodeHostname(it, ownFingerprint)
            }
            val motherFlavor = BuildConfig.FLAVOR_NAME ==
                com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C
            Text(
                when {
                    ownHostname != null ->
                        "This phone stands in the fleet at " +
                            ownHostname + " on its own " +
                            "tunnel, with its own Firebase " +
                            "key. Cloudflare Tunnel and " +
                            "DNS linked. Firebase linked " +
                            "and renews itself " +
                            "automatically. NovaBase live."
                    motherFlavor ->
                        "Mother gate ready. This is the " +
                            "mother phone. It stands " +
                            "separate and never shares its " +
                            "tunnel or address. Cloudflare " +
                            "Tunnel and DNS linked. " +
                            "Firebase linked. NovaBase " +
                            "live. Add a fleet phone by " +
                            "scan and approve in Join " +
                            "fleet. Provisioning then runs " +
                            "automatically and that phone " +
                            "gets its own tunnel, address " +
                            "and Firebase key. No secrets " +
                            "to enter on either phone. If " +
                            "this phone goes offline, " +
                            "deployments already running " +
                            "on fleet phones keep running " +
                            "through their own tunnels."
                    activationState ==
                        com.novainc.agt.activation
                            .NodeActivation.State.ERROR ->
                        activationProgress.detail +
                            " Open Join fleet and tap Retry " +
                            "provisioning now after checking " +
                            "the stage and last error there."
                    !settings.activationInvite.isNullOrBlank() ->
                        "Enrollment from the mother phone " +
                            "is stored here and automatic " +
                            "provisioning is running. " +
                            "Phoenix is linking this phone " +
                            "own Cloudflare tunnel and DNS " +
                            "record and its own Firebase " +
                            "key at " +
                            com.novainc.agt.activation
                                .NodeActivation
                                .expectedHostname(
                                    ownFingerprint
                                ) + ", sealed to this " +
                            "phone alone. NovaBase stays " +
                            "live inside the app. If the " +
                            "fleet service cannot be " +
                            "reached, this phone keeps " +
                            "retrying on its own. Scan a " +
                            "fresh code if the stored code " +
                            "life passes before " +
                            "provisioning answers. No " +
                            "secret needs to be entered."
                    else ->
                        "This phone waits to join the fleet. " +
                            "Join fleet shows its code to " +
                            "the mother phone, then scans " +
                            "back a one time enrollment " +
                            "code made only for this " +
                            "phone and confirms the mother " +
                            "fingerprint. Provisioning " +
                            "then runs automatically. Its " +
                            "own address will be " +
                            com.novainc.agt.activation
                                .NodeActivation
                                .expectedHostname(ownFingerprint) +
                            ". Scan and approve only. No " +
                            "secrets to enter, and it " +
                            "never uses the mother phone " +
                            "tunnel or address."
                },
                color = AgtColors.TextPrimary, fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            StatusRow(
                "Fleet address",
                ownHostname ?: if (motherFlavor) {
                    "Mother phone address, kept separate"
                } else {
                    "Waiting to join the fleet"
                },
                if (ownHostname != null || motherFlavor) {
                    AgtColors.Emerald
                } else {
                    AgtColors.Amber
                }
            )
            StatusRow(
                "Automatic provisioning",
                if (motherFlavor) {
                    "Mother gate ready. Cloudflare " +
                        "Tunnel and DNS linked. " +
                        "Firebase linked. NovaBase " +
                        "live. Scan and approve only"
                } else {
                    com.novainc.agt.activation
                        .ProvisioningProgress.statusText(
                            activationState.name,
                            activationProgress
                        )
                },
                when {
                    motherFlavor -> AgtColors.Emerald
                    activationState ==
                        com.novainc.agt.activation
                            .NodeActivation.State.ACTIVE ->
                        AgtColors.Emerald
                    activationState ==
                        com.novainc.agt.activation
                            .NodeActivation.State.ERROR ->
                        AgtColors.Danger
                    else -> AgtColors.Amber
                }
            )
            Spacer(Modifier.height(10.dp))
            GoldIconButton(
                IconKind.Shield,
                if (motherFlavor || ownHostname != null) {
                    "Add a phone to the fleet"
                } else {
                    "Join fleet"
                },
                onClick = { showJoinFleet = true },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("TUNNEL PROTOCOL", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            val protocol = com.novainc.agt.legs.TunnelPlan.protocolFromWord(
                settings.tunnelProtocol
            )
            StatusRow(
                "Edge protocol",
                if (protocol == com.novainc.agt.legs.TunnelPlan.Protocol.HTTP2) {
                    "HTTP2"
                } else {
                    "QUIC"
                },
                AgtColors.TextPrimary
            )
            val quicStats = com.novainc.agt.legs.TunnelPlan.ProtocolStats
                .decode(settings.tunnelStatsQuic)
            val http2Stats = com.novainc.agt.legs.TunnelPlan.ProtocolStats
                .decode(settings.tunnelStatsHttp2)
            StatusRow(
                "QUIC drops and reconnects",
                "${quicStats.drops} drops, ${quicStats.reconnects} reconnects",
                AgtColors.TextDim
            )
            StatusRow(
                "HTTP2 drops and reconnects",
                "${http2Stats.drops} drops, ${http2Stats.reconnects} reconnects",
                AgtColors.TextDim
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                GhostButton(
                    "Use QUIC",
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runtime.store.updateSettings { s ->
                                    s.copy(tunnelProtocol = "quic")
                                }
                            }
                            settings = runtime.store.loadSettings()
                            runtime.restartTunnel()
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
                GhostButton(
                    "Use HTTP2",
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runtime.store.updateSettings { s ->
                                    s.copy(tunnelProtocol = "http2")
                                }
                            }
                            settings = runtime.store.loadSettings()
                            runtime.restartTunnel()
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "The choice applies when the tunnel restarts. Nothing changes it on its own.",
                color = AgtColors.TextDim, fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("FIREBASE", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            StatusRow(
                "Realtime key",
                if (settings.firebaseToken.isNotEmpty()) "This node own key on file" else "Waiting to join the fleet for its own key",
                if (settings.firebaseToken.isNotEmpty()) AgtColors.Emerald else AgtColors.Amber
            )
            StatusRow(
                "FCM push",
                if (settings.fcmToken.isNotEmpty()) "Registered" else "Registering with Firebase",
                if (settings.fcmToken.isNotEmpty()) AgtColors.Emerald else AgtColors.Amber
            )
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("DASHBOARD", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            if (dashboardPasswordSet) {
                StatusRow("Dashboard password", "Set", AgtColors.Emerald)
                val dashFingerprint = remember {
                    runtime.activation.fingerprint()
                }
                val dashHostname = settings.nodeTunnelHostname
                    ?.takeIf {
                        com.novainc.agt.activation.NodeActivation
                            .isOwnNodeHostname(it, dashFingerprint)
                    }
                val dashMother = BuildConfig.FLAVOR_NAME ==
                    com.novainc.agt.core.BuildGuard.FLAVOR_REDMI10C
                StatusRow(
                    "Website",
                    dashHostname ?: if (dashMother) {
                        "Mother phone address, kept separate"
                    } else {
                        "Your own address after Join fleet"
                    },
                    AgtColors.TextPrimary
                )
            } else {
                Text(
                    "The dashboard website asks for this code once, when you set your dashboard password there. " +
                        "After that you sign in on the website with the password alone.",
                    color = AgtColors.TextPrimary, fontSize = 13.sp
                )
                Spacer(Modifier.height(10.dp))
                Text("SETUP CODE", color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(
                    dashboardSetupCode ?: "",
                    color = AgtColors.GoldSoft, fontSize = 30.sp, fontWeight = FontWeight.Bold,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    letterSpacing = 4.sp
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("HOST", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            StatusRow("Device id", runtime.deviceId(), AgtColors.TextPrimary)
            StatusRow(
                "Linux layer",
                if (runtime.linux.isInstalled()) "Installed (${settings.rootfsVersion})" else runtime.linux.bootstrapNotShippedMessage() ?: "Sets up automatically on first start",
                if (runtime.linux.isInstalled()) AgtColors.Emerald else AgtColors.Amber
            )
            StatusRow(
                "App version",
                BuildConfig.VERSION_NAME + " (" +
                    BuildConfig.FLAVOR_NAME + ")",
                AgtColors.TextPrimary
            )
            StatusRow(
                "Build",
                com.novainc.agt.core.BuildGuard.flavorTitle(
                    BuildConfig.FLAVOR_NAME
                ) + ". " + BuildConfig.TARGET_PHONES + ".",
                AgtColors.TextPrimary
            )
            StatusRow(
                "Bootstrap road",
                BuildConfig.BOOTSTRAP_MODE,
                AgtColors.TextPrimary
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "DETECTED PHONE",
                color = AgtColors.Gold, fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            val detected = remember(settings.deviceProfileOverride) {
                runtime.detectedDevice()
            }
            for ((label, value) in detected.summaryLines()) {
                StatusRow(label, value, AgtColors.TextPrimary)
            }
            val guardWarning = com.novainc.agt.core.BuildGuard.warning(
                BuildConfig.FLAVOR_NAME,
                detected,
                BuildConfig.VERSION_NAME
            )
            if (guardWarning != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    guardWarning,
                    color = AgtColors.Amber, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Profile is automatic from detected RAM. " +
                    "Override only if you want another one. " +
                    "Caps govern new work and restore pacing. " +
                    "Running deployments and deliberate stops " +
                    "are never flipped by a profile.",
                color = AgtColors.TextDim, fontSize = 12.sp
            )
            Spacer(Modifier.height(10.dp))
            Row(modifier = Modifier.fillMaxWidth()) {
                for ((word, label) in listOf(
                    null to "Auto",
                    "lite" to "Lite",
                    "small" to "Small",
                    "full" to "Full"
                )) {
                    GhostButton(
                        if (settings.deviceProfileOverride == word) {
                            label + " ✓"
                        } else {
                            label
                        },
                        onClick = {
                            settings = runtime.store.updateSettings {
                                it.copy(deviceProfileOverride = word)
                            }
                            runtime.applyDeviceProfile()
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        AgtCard {
            Text("AGENT IDENTITY", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Pairing is optional: the Phoenix key ships in this build, so signed jobs " +
                    "verify from the first minute. The code below only names the link if you want it named.",
                color = AgtColors.TextPrimary, fontSize = 13.sp
            )
            Spacer(Modifier.height(10.dp))
            StatusRow("Pairing code (optional)", runtime.pairingCode(), AgtColors.GoldSoft)
            Text("Device public key (Ed25519)", color = AgtColors.TextDim, fontSize = 13.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                try { runtime.identity.publicKeyBase64() } catch (e: Exception) { "" },
                color = AgtColors.TextPrimary, fontSize = 11.sp,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
            )
        }
        Spacer(Modifier.height(16.dp))
        AgtCard {
            Text("DELETED DEPLOYMENTS", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            if (deleted.isEmpty()) {
                Text(
                    "Nothing deleted. A deployment deleted from the Deploy list waits here for its restore window before it is removed for good.",
                    color = AgtColors.TextDim, fontSize = 13.sp
                )
            }
            for (d in deleted) {
                val deletedAt = d.deletedAt ?: 0L
                val windowDays = d.deletedWindowDays ?: 7
                val daysLeft = windowDays - ((System.currentTimeMillis() - deletedAt) / 86_400_000L).toInt()
                Text(d.name, color = AgtColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    if (daysLeft > 0) "Restorable for $daysLeft more day${if (daysLeft == 1) "" else "s"}"
                    else "Restore window over; removal is due",
                    color = AgtColors.TextDim, fontSize = 12.sp
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                    GoldIconButton(
                        IconKind.Refresh, "Restore",
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                runtime.deployEngine.restoreDeleted(d.id)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    GhostButton(
                        if (confirmPurgeId == d.id) "Tap again to confirm" else "Delete forever",
                        onClick = {
                            if (confirmPurgeId == d.id) {
                                confirmPurgeId = null
                                scope.launch(Dispatchers.IO) {
                                    runtime.deployEngine.delete(d.id)
                                }
                            } else {
                                confirmPurgeId = d.id
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        AgtCard {
            Text("QUEUED ACTIONS", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            if (queued.isEmpty()) {
                Text(
                    "Nothing queued. An action a feature marked for offline use waits here and runs, revalidated, when the phone is back online.",
                    color = AgtColors.TextDim, fontSize = 13.sp
                )
            }
            for (entry in queued) {
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text(entry.featureId, color = AgtColors.TextPrimary, fontSize = 13.sp)
                        Text(
                            java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
                                .format(java.util.Date(entry.queuedAt)),
                            color = AgtColors.TextDim, fontSize = 12.sp
                        )
                    }
                    GhostButton(
                        "Remove",
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                runtime.featureOfflineQueue.remove(entry.id)
                            }
                        }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        AgtCard {
            Text(
                "DEVELOPER OPTIONS",
                color = AgtColors.Gold,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Residual work counters since this app process started. " +
                    "Count, total milliseconds, longest pass and bytes.",
                color = AgtColors.TextDim,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            val rows = com.novainc.agt.core.ResidualCounters.snapshot(20)
            if (rows.isEmpty()) {
                Text(
                    "No counter rows yet.",
                    color = AgtColors.TextDim,
                    fontSize = 13.sp
                )
            }
            for (row in rows) {
                StatusRow(
                    row.name,
                    "${row.count} / ${row.totalMs}ms / " +
                        "${row.maxMs}ms / ${row.bytes}B",
                    AgtColors.TextPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            GhostButton(
                "Reset counters",
                onClick = {
                    com.novainc.agt.core.ResidualCounters.reset()
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(16.dp))
        GhostButton("Back", onClick = onBack, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun StatusRow(label: String, value: String, valueColor: Color) {
    // Both sides carry weight: an unweighted value takes its full
    // width first and crushes the label into a one-letter column (the
    // "FCM push" bug). Weighted, the label always keeps its share and
    // a long value wraps inside its own column, right aligned.
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            label, color = AgtColors.TextDim, fontSize = 13.sp,
            modifier = Modifier.weight(1f).padding(end = 12.dp)
        )
        Text(
            value, color = valueColor, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End, modifier = Modifier.weight(1.3f)
        )
    }
}
