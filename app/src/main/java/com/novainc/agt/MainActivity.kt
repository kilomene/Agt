package com.novainc.agt

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.features.ActionExecutor
import com.novainc.agt.features.ActionModifiers
import com.novainc.agt.features.DataEnv
import com.novainc.agt.features.DrawerDef
import com.novainc.agt.features.DrawerEntry
import com.novainc.agt.features.EvalScope
import com.novainc.agt.features.ExprEval
import com.novainc.agt.features.FeatureAction
import com.novainc.agt.features.Gen2Value
import com.novainc.agt.features.NavScreen
import com.novainc.agt.features.NavTabAction
import com.novainc.agt.features.FeatureValidator
import com.novainc.agt.features.NavTarget
import com.novainc.agt.features.ShellSpec
import com.novainc.agt.features.StrictJson
import com.novainc.agt.features.ShellTab
import com.novainc.agt.features.SpecIcon
import com.novainc.agt.features.TabBadge
import com.novainc.agt.features.TabDest
import com.novainc.agt.features.ValidatedShell
import com.novainc.agt.features.ValidatedSpec
import com.novainc.agt.features.ValueResolve
import com.novainc.agt.features.shellOwnerFeature
import com.novainc.agt.core.AgtService
import com.novainc.agt.core.ConnectionState
import com.novainc.agt.core.HeartbeatLog
import com.novainc.agt.core.NetworkMonitor
import com.novainc.agt.core.Telemetry
import com.novainc.agt.core.TelemetrySnapshot
import com.novainc.agt.legs.FirebaseLeg
import com.novainc.agt.legs.TunnelLeg
import com.novainc.agt.ui.AgtCard
import com.novainc.agt.ui.AgtIcon
import com.novainc.agt.ui.BadgePill
import com.novainc.agt.ui.GhostButton
import com.novainc.agt.ui.AgtColors
import com.novainc.agt.ui.IconKind
import com.novainc.agt.ui.LineIcon
import com.novainc.agt.ui.Gen2Overlays
import com.novainc.agt.ui.Gen2UiState
import com.novainc.agt.ui.RenderEnv
import com.novainc.agt.ui.StatusPill
import com.novainc.agt.ui.TerminalConsole
import com.novainc.agt.ui.authenticateWithDevice
import com.novainc.agt.ui.evaluateBoundBadge
import com.novainc.agt.ui.formatDuration
import com.novainc.agt.ui.formatGb
import com.novainc.agt.ui.formatLatency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    /** Grammar generation 2 deep links: agt://screen/<linkId>
     * intents land here; the compose shell collects the flow,
     * resolves the linkId against the active spec's screens and
     * navigates. A link that names no screen in the active spec
     * is dropped silently. */
    val deepLinks = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    private fun captureDeepLink(intent: android.content.Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "agt" && data.host == "screen") {
            deepLinks.value = data.pathSegments.firstOrNull() ?: data.lastPathSegment
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captureDeepLink(intent)
        setContent {
            AgtApp()
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureDeepLink(intent)
    }
}

private sealed class Dest {
    data object Home : Dest()
    /** The terminal component on its own: the route a native
     * console tab from an older published spec still takes. */
    data object ConsoleTerminal : Dest()
    /** The compiled diagnostics surface: the self-test verdict
     * and the diagnostic ladder report. Reached from the spec
     * settings screen through nav.diagnostics. */
    data object Diagnostics : Dest()
    data class Feature(val id: String) : Dest()
    data class SpecScreen(
        val id: String,
        val params: Map<String, String> = emptyMap()
    ) : Dest()
    /** A screen of the built-in spec, rendered from that
     * document even while an older published spec is active:
     * the route native tab names from formats 1 to 4 take now
     * that their compiled screens are gone. */
    data class NativeFallback(val screenId: String) : Dest()
}

/** Grammar generation 4: load the built-in default spec from
 * assets and run it through the app's own validator, exactly as
 * a published document is validated. A document that does not
 * validate cleanly is refused whole: the app then runs on the
 * compiled recovery routes alone rather than a half surface. */
private fun loadBuiltinSpec(
    context: Context,
    runtime: AgtRuntime
): ValidatedSpec? {
    return try {
        val text = context.assets.open("default-spec.json")
            .bufferedReader().use { it.readText() }
        val body = StrictJson.parseObject(text)
        when (
            val outcome = runtime.featureValidator.validate(
                body, FeatureValidator.Mode.RECOVERY
            )
        ) {
            is FeatureValidator.Outcome.Accepted -> outcome.spec
            is FeatureValidator.Outcome.Rejected -> null
        }
    } catch (e: Exception) {
        null
    }
}

/** The diagnostics surface: the Linux self-test verdict and the
 * diagnostic ladder report, shown live. The ladder itself lives
 * in the runtime and runs on its own loop; this screen only
 * displays its state, which is why it stays compiled: it is the
 * one surface that must work even when no spec does. Reached
 * from the spec settings screen through nav.diagnostics. */
@Composable
private fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val runtime = remember { AgtRuntime.get(context) }
    val linuxReady by runtime.linuxReady.collectAsState()
    val linuxDetail by runtime.linuxDetail.collectAsState()
    val linuxLadder by runtime.linuxLadder.collectAsState()
    val installStatus by runtime.installStatus.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Diagnostics",
                color = AgtColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            GhostButton("Back", onBack)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "The self-test and its ladder, as the runtime sees them.",
            color = AgtColors.TextDim, fontSize = 13.sp
        )
        Spacer(Modifier.height(18.dp))
        AgtCard {
            Text(
                "SELF-TEST",
                color = AgtColors.Gold,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(10.dp))
            StatusPill(
                if (linuxReady) "Shell ready" else "Shell not ready",
                if (linuxReady) AgtColors.Emerald else AgtColors.Danger
            )
            Spacer(Modifier.height(10.dp))
            Text(
                linuxDetail,
                color = AgtColors.TextPrimary, fontSize = 13.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                installStatus,
                color = AgtColors.TextDim, fontSize = 12.sp
            )
        }
        Spacer(Modifier.height(14.dp))
        AgtCard {
            Text(
                "DIAGNOSTIC LADDER",
                color = AgtColors.Gold,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(10.dp))
            Text(
                linuxLadder.ifBlank { "The ladder has not reported yet." },
                color = AgtColors.TextPrimary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun AgtApp() {
    val context = LocalContext.current
    val runtime = remember { AgtRuntime.get(context) }
    var stack by remember { mutableStateOf<List<Dest>>(listOf(Dest.Home)) }
    val current = stack.last()
    fun push(d: Dest) { stack = stack + d }
    fun pop() { if (stack.size > 1) stack = stack.dropLast(1) }
    fun goTab(d: Dest) { stack = listOf(d) }

    // The app's structure is spec data now: the bottom bar and the
    // spec-defined screens render from the active document's shell,
    // refreshed on the app's one-second rhythm. A document with no
    // usable shell (and every document from before the shell
    // existed) renders the built-in default shell, which is this
    // app exactly as compiled: same five tabs, same screens. A bad
    // shell can fail to change the app; it can never break it.
    var shell by remember { mutableStateOf(ShellSpec.DEFAULT) }
    var activeSpec by remember { mutableStateOf<ValidatedSpec?>(null) }
    // P2.6: the shell follows the host's observable spec state.
    // A newly accepted spec re-renders the bar the moment it lands;
    // there is no polling loop here anymore.
    // Grammar generation 4: the effective spec is the published
    // one when one is active, and the built-in default spec
    // otherwise. The built-in document is loaded from assets and
    // validated by the same validator a published document goes
    // through; there is no native fallback behind it.
    LaunchedEffect(Unit) {
        runtime.featureHost.currentFlow.collect { spec ->
            val effective = spec ?: runtime.featureHost.builtinSpec
            shell = effective?.activeShell ?: ShellSpec.DEFAULT
            activeSpec = effective
        }
    }
    LaunchedEffect(Unit) {
        val builtin = withContext(Dispatchers.IO) {
            loadBuiltinSpec(context, runtime)
        }
        if (builtin != null) {
            runtime.featureHost.installBuiltin(builtin)
            if (runtime.featureHost.current == null) {
                shell = builtin.activeShell
                activeSpec = builtin
            }
        }
    }
    // Grammar generation 3: bound tab and drawer badges re-render
    // with the UI's own streams; a five second tick keeps their
    // counts live on the same cadence the screens refresh at.
    var badgeTick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5000)
            badgeTick++
        }
    }

    // Grammar generation 2 navigation: actions inside a screen or
    // feature can target another screen, a tab, or a deep-link id.
    fun destForTab(d: TabDest): Dest = when (d) {
        is TabDest.Native -> when (d.name) {
            // Grammar generation 4: the native screens behind
            // these names are deleted. A native tab from an older
            // published spec routes to the built-in spec's screen
            // for the same surface; console renders the terminal
            // component directly; home keeps its compiled surface
            // as the recovery route.
            "deployments" -> Dest.NativeFallback("deployments")
            "console" -> Dest.ConsoleTerminal
            "agent" -> Dest.NativeFallback("agent")
            "templates" -> Dest.NativeFallback("templates")
            "settings" -> Dest.NativeFallback("settings")
            else -> Dest.Home
        }
        is TabDest.Feature -> Dest.Feature(d.id)
        is TabDest.Screen -> Dest.SpecScreen(d.id)
    }
    fun openLink(linkId: String) {
        val target = shell.screens.values.firstOrNull { it.linkId == linkId }
        if (target != null) push(Dest.SpecScreen(target.id))
    }

    // Grammar generation 4 navigation helpers: every surface the
    // compiled screens used to own is a spec screen now, opened
    // by id (with its params) whenever the active shell defines
    // it, with the compiled fallbacks kept only where a route
    // must exist regardless of the document.
    fun openConsole() {
        if (shell.screens.containsKey("console")) {
            push(Dest.SpecScreen("console"))
        } else {
            goTab(Dest.ConsoleTerminal)
        }
    }
    fun openDeployment(id: String) {
        if (shell.screens.containsKey("deployment-detail")) {
            push(
                Dest.SpecScreen(
                    "deployment-detail", mapOf("deployment" to id)
                )
            )
        }
    }
    fun openSettings() {
        if (shell.screens.containsKey("settings")) {
            push(Dest.SpecScreen("settings"))
        } else {
            goTab(Dest.NativeFallback("settings"))
        }
    }
    fun deploymentsRoot(): Dest {
        val tab = shell.tabs.firstOrNull {
            it.dest == TabDest.Screen("deployments") ||
                it.dest == TabDest.Native("deployments")
        }
        return when {
            tab != null -> destForTab(tab.dest)
            shell.screens.containsKey("deployments") ->
                Dest.SpecScreen("deployments")
            else -> Dest.Home
        }
    }
    fun openNewDeployment() {
        if (shell.screens.containsKey("deployment-new")) {
            push(Dest.SpecScreen("deployment-new"))
        }
    }
    fun openDeployed(id: String) {
        stack = if (shell.screens.containsKey("deployment-detail")) {
            listOf(
                deploymentsRoot(),
                Dest.SpecScreen(
                    "deployment-detail", mapOf("deployment" to id)
                )
            )
        } else {
            listOf(deploymentsRoot())
        }
    }
    var pendingLink by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        (context as? MainActivity)?.deepLinks?.collect { link ->
            if (link != null) {
                pendingLink = link
                (context as? MainActivity)?.deepLinks?.value = null
            }
        }
    }
    LaunchedEffect(shell, pendingLink) {
        val link = pendingLink ?: return@LaunchedEffect
        val target = shell.screens.values.firstOrNull { it.linkId == link }
        if (target != null) {
            push(Dest.SpecScreen(target.id))
            pendingLink = null
        }
    }

    // ---- Grammar generation 3: the shell frame ----
    // The drawer and its actions live at frame level: prepared
    // under the shell frame owner and executed through the same
    // prepared-action pipeline the screens use, with the same
    // confirmation and device-auth gates. Drawer open state is
    // pure UI state: never persisted, never telemetered.
    val frameScope = rememberCoroutineScope()
    var drawerOpen by remember { mutableStateOf(false) }
    val frameUi = remember { Gen2UiState() }
    var frameConfirm by remember {
        mutableStateOf<ActionExecutor.PreparedAction?>(null)
    }
    var frameMessage by remember { mutableStateOf<String?>(null) }
    var frameMessageError by remember { mutableStateOf(false) }
    var frameSensitive by remember { mutableStateOf<String?>(null) }
    var frameRunning by remember { mutableStateOf(false) }

    fun frameShowOutcome(outcome: ActionExecutor.Outcome) {
        when (outcome) {
            is ActionExecutor.Outcome.Message -> {
                frameMessage = outcome.text
                frameMessageError = false
            }
            is ActionExecutor.Outcome.Sensitive -> {
                // Display only. Never stored, never logged.
                frameSensitive = outcome.value
                frameMessage = null
            }
            is ActionExecutor.Outcome.Navigate -> when (val t = outcome.target) {
                is NavTarget.Console -> openConsole()
                is NavTarget.DeploymentDetail -> openDeployment(t.deploymentId)
                is NavTarget.Screen -> push(Dest.SpecScreen(t.screenId, t.params))
                is NavTarget.Tab -> goTab(destForTab(t.dest))
                is NavTarget.Link -> openLink(t.linkId)
                is NavTarget.Back -> pop()
                is NavTarget.Diagnostics -> push(Dest.Diagnostics)
            }
            is ActionExecutor.Outcome.CopyText -> {
                val cm = context.getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("AGT", outcome.text)
                )
                frameMessage = "Copied"
                frameMessageError = false
            }
            is ActionExecutor.Outcome.ShareText -> {
                try {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, outcome.text)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(
                        Intent.createChooser(intent, "Share")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: Exception) {
                    frameMessage = "Nothing could share that"
                    frameMessageError = true
                }
            }
            is ActionExecutor.Outcome.Refresh -> frameUi.refreshTick++
            is ActionExecutor.Outcome.OpenDialog -> {
                frameUi.openDialogId = outcome.dialogId
            }
            is ActionExecutor.Outcome.CloseDialog -> {
                frameUi.openDialogId = null
            }
            is ActionExecutor.Outcome.OpenMenu -> {
                frameUi.openMenuId = outcome.menuId
            }
            is ActionExecutor.Outcome.MoveInList -> {
                frameMessage = "That action belongs on a screen."
                frameMessageError = true
            }
            is ActionExecutor.Outcome.OpenUrl -> {
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(outcome.url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    frameMessage = "Opened ${outcome.host} in your browser"
                    frameMessageError = false
                } catch (e: Exception) {
                    frameMessage = "No browser could open ${outcome.host}"
                    frameMessageError = true
                }
            }
            is ActionExecutor.Outcome.Failed -> {
                frameMessage = outcome.reason
                frameMessageError = true
            }
            is ActionExecutor.Outcome.Busy -> {
                frameMessage = "Already working on it"
                frameMessageError = false
            }
        }
    }

    fun frameRunPrepared(prepared: ActionExecutor.PreparedAction) {
        if (frameRunning) return
        frameRunning = true
        frameScope.launch(Dispatchers.IO) {
            val outcome = runtime.featureExecutor.executePrepared(prepared) {
                runtime.featureHost.currentOrBuiltin
            }
            withContext(Dispatchers.Main) {
                frameRunning = false
                frameShowOutcome(outcome)
            }
        }
    }

    fun frameRunPreparedGated(prepared: ActionExecutor.PreparedAction) {
        if (prepared.modifiers.authDevice) {
            authenticateWithDevice(
                context,
                onSuccess = { frameRunPrepared(prepared) },
                onError = { reason ->
                    frameMessage = reason
                    frameMessageError = true
                }
            )
        } else {
            frameRunPrepared(prepared)
        }
    }

    fun runFrameAction(action: FeatureAction, modifiers: ActionModifiers) {
        val spec = activeSpec ?: return
        if (modifiers.whenExpr != null &&
            !ExprEval.evalBool(modifiers.whenExpr, EvalScope())
        ) {
            frameMessage = "That is not available right now."
            frameMessageError = true
            return
        }
        val executor = runtime.featureExecutor
        val prepared = executor.prepare(
            shellOwnerFeature(spec), spec.specVersion, action,
            emptyMap(), modifiers, emptyMap()
        )
        if (prepared == null) {
            frameMessage = "This action cannot be prepared."
            frameMessageError = true
            return
        }
        if (executor.requiresConfirmation(action, modifiers)) {
            frameConfirm = prepared
        } else {
            frameRunPreparedGated(prepared)
        }
    }

    fun currentTabRoot(): Dest = when {
        current is Dest.SpecScreen &&
            (current.id == "deployment-detail" ||
                current.id == "deployment-new") -> deploymentsRoot()
        else -> current
    }

    fun drawerEntryActive(entry: DrawerEntry): Boolean =
        when (val a = entry.action) {
            is NavTabAction -> destForTab(a.dest) == currentTabRoot()
            is NavScreen -> (current as? Dest.SpecScreen)?.id == a.screenId
            is FeatureAction.NavConsole -> current is Dest.ConsoleTerminal ||
                (current as? Dest.SpecScreen)?.id == "console"
            else -> false
        }

    val drawer = shell.drawer
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AgtColors.MatteBlack)
    ) {
    Column(
        modifier = Modifier.fillMaxSize()
    ) {
        // The frame's menu button: at the top start of every
        // screen, present exactly when the shell has a drawer.
        if (drawer != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AgtColors.Surface)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .clickable { drawerOpen = true },
                    contentAlignment = Alignment.Center
                ) {
                    LineIcon(IconKind.Menu, AgtColors.TextPrimary, Modifier.size(21.dp))
                }
                Text(
                    "AGT",
                    color = AgtColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Box(Modifier.weight(1f)) {
            when (current) {
                is Dest.Home -> HomeScreen(
                    onOpenConsole = { openConsole() },
                    onSettings = { openSettings() },
                    onOpenDeploy = { goTab(deploymentsRoot()) },
                    onOpenFeature = { push(Dest.Feature(it)) }
                )
                is Dest.ConsoleTerminal -> TerminalConsole()
                is Dest.Diagnostics -> DiagnosticsScreen(onBack = ::pop)
                is Dest.Feature -> com.novainc.agt.ui.FeatureScreen(
                    current.id,
                    onBack = ::pop,
                    onOpenConsole = { openConsole() },
                    onOpenDeployment = { openDeployment(it) },
                    onOpenScreen = { id, params ->
                        push(Dest.SpecScreen(id, params))
                    },
                    onOpenTab = { goTab(destForTab(it)) },
                    onOpenLink = { openLink(it) },
                    onOpenDiagnostics = { push(Dest.Diagnostics) }
                )
                is Dest.SpecScreen -> com.novainc.agt.ui.ShellScreen(
                    current.id,
                    onOpenConsole = { openConsole() },
                    onOpenDeployment = { openDeployment(it) },
                    onOpenFeature = { push(Dest.Feature(it)) },
                    onOpenDeploy = { goTab(deploymentsRoot()) },
                    onSettings = { openSettings() },
                    onNewDeployment = { openNewDeployment() },
                    onDeployed = { id -> openDeployed(id) },
                    onOpenScreen = { id, params ->
                        push(Dest.SpecScreen(id, params))
                    },
                    onOpenTab = { goTab(destForTab(it)) },
                    onOpenLink = { openLink(it) },
                    onBack = ::pop,
                    onOpenDiagnostics = { push(Dest.Diagnostics) },
                    params = current.params
                )
                is Dest.NativeFallback -> com.novainc.agt.ui.ShellScreen(
                    current.screenId,
                    onOpenConsole = { openConsole() },
                    onOpenDeployment = { openDeployment(it) },
                    onOpenFeature = { push(Dest.Feature(it)) },
                    onOpenDeploy = { goTab(deploymentsRoot()) },
                    onSettings = { openSettings() },
                    onNewDeployment = { openNewDeployment() },
                    onDeployed = { id -> openDeployed(id) },
                    onOpenScreen = { id, params ->
                        push(Dest.SpecScreen(id, params))
                    },
                    onOpenTab = { goTab(destForTab(it)) },
                    onOpenLink = { openLink(it) },
                    onBack = ::pop,
                    onOpenDiagnostics = { push(Dest.Diagnostics) },
                    specOverride = runtime.featureHost.builtinSpec
                )
            }
        }
        BottomBar(
            current = current,
            shell = shell,
            specIcons = activeSpec?.icons ?: emptyMap(),
            dataEnv = runtime.dataEnv,
            badgeTick = badgeTick,
            onTab = ::goTab
        )
    }
        // The left edge swipe opens the drawer, when the shell
        // has one.
        if (drawer != null && !drawerOpen) {
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .width(20.dp)
                    .pointerInput(drawer) {
                        var total = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { total = 0f },
                            onDragEnd = {},
                            onHorizontalDrag = { _, amount ->
                                total += amount
                                if (total > 40f) drawerOpen = true
                            }
                        )
                    }
            )
        }
        // Frame-level outcome surfaces for drawer actions: the
        // confirmation card, the sensitive card and a transient
        // message line, above the bottom bar.
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 84.dp)
        ) {
            frameConfirm?.let { prepared ->
                AgtCard {
                    Text(
                        "CONFIRM",
                        color = AgtColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        prepared.confirmationText,
                        color = AgtColors.TextPrimary,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(10.dp)
                    ) {
                        com.novainc.agt.ui.GoldIconButton(
                            IconKind.Check, "Confirm",
                            onClick = {
                                frameConfirm = null
                                frameRunPreparedGated(prepared)
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !frameRunning
                        )
                        GhostButton(
                            "Cancel",
                            onClick = { frameConfirm = null },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            frameSensitive?.let { value ->
                AgtCard {
                    Text(
                        "YOUR LINK",
                        color = AgtColors.Gold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        value,
                        color = AgtColors.TextPrimary,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Shown only here. It is not saved anywhere on this phone.",
                        color = AgtColors.TextDim,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(12.dp))
                    GhostButton(
                        "Hide",
                        onClick = { frameSensitive = null },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            frameMessage?.let { m ->
                Text(
                    m,
                    color = if (frameMessageError) {
                        AgtColors.Danger
                    } else {
                        AgtColors.Emerald
                    },
                    fontSize = 13.sp
                )
            }
        }
        // Dialogs and menus a drawer action opens render through
        // the shared overlay host, owned by the shell frame.
        val specForOverlays = activeSpec
        if (specForOverlays != null &&
            (frameUi.openDialogId != null || frameUi.openMenuId != null)
        ) {
            Gen2Overlays(
                env = RenderEnv(
                    runtime = runtime,
                    owner = shellOwnerFeature(specForOverlays),
                    spec = specForOverlays,
                    fields = emptyMap(),
                    onField = { _, _ -> },
                    data = runtime.dataEnv,
                    deployments = emptyList(),
                    addons = emptyList(),
                    ui = frameUi,
                    tick = frameUi.refreshTick,
                    runAction = { a, m, _ -> runFrameAction(a, m) },
                    embed = {}
                )
            )
        }
        if (drawer != null && drawerOpen) {
            DrawerOverlay(
                drawer = drawer,
                specIcons = activeSpec?.icons ?: emptyMap(),
                data = runtime.dataEnv,
                badgeTick = badgeTick,
                isActive = ::drawerEntryActive,
                onEntry = { entry ->
                    drawerOpen = false
                    runFrameAction(entry.action, entry.modifiers)
                },
                onClose = { drawerOpen = false }
            )
        }
    }
}

/** Grammar generation 3's side menu: a panel sliding over the
 * frame from the start edge, with the spec's header, its entries
 * and a footer pinned at the bottom. Entries whose hiddenWhen
 * expression evaluates false are not shown; the entry whose
 * action targets the current tab or screen renders gold. */
@Composable
private fun DrawerOverlay(
    drawer: DrawerDef,
    specIcons: Map<String, SpecIcon>,
    data: DataEnv,
    badgeTick: Int,
    isActive: (DrawerEntry) -> Boolean,
    onEntry: (DrawerEntry) -> Unit,
    onClose: () -> Unit
) {
    val scope = EvalScope()
    fun visible(e: DrawerEntry): Boolean =
        e.hiddenWhen?.let { !ExprEval.evalBool(it, scope) } ?: true
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable { onClose() }
        )
        Column(
            Modifier
                .fillMaxHeight()
                .width(280.dp)
                .background(AgtColors.Surface)
        ) {
            drawer.header?.let { h ->
                Row(
                    Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (h.icon != null) {
                        AgtIcon(
                            h.icon, AgtColors.Gold,
                            Modifier.size(30.dp), specIcons
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Column {
                        Text(
                            ValueResolve.resolveText(h.title, scope, data),
                            color = AgtColors.TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                        h.subtitle?.let { sub ->
                            Text(
                                ValueResolve.resolveText(sub, scope, data),
                                color = AgtColors.TextDim,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(AgtColors.Stroke)
                )
            }
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                for (e in drawer.items.filter(::visible)) {
                    DrawerRow(
                        entry = e,
                        active = isActive(e),
                        specIcons = specIcons,
                        data = data,
                        badgeTick = badgeTick,
                        onTap = { onEntry(e) }
                    )
                }
            }
            val footer = drawer.footer.filter(::visible)
            if (footer.isNotEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(AgtColors.Stroke)
                )
                for (e in footer) {
                    DrawerRow(
                        entry = e,
                        active = isActive(e),
                        specIcons = specIcons,
                        data = data,
                        badgeTick = badgeTick,
                        onTap = { onEntry(e) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerRow(
    entry: DrawerEntry,
    active: Boolean,
    specIcons: Map<String, SpecIcon>,
    data: DataEnv,
    badgeTick: Int,
    onTap: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onTap() }
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (entry.icon != null) {
            AgtIcon(
                entry.icon,
                if (active) AgtColors.Gold else AgtColors.TextDim,
                Modifier.size(21.dp),
                specIcons
            )
            Spacer(Modifier.width(14.dp))
        }
        Text(
            ValueResolve.resolveText(Gen2Value.Lit(entry.label), EvalScope(), data),
            color = if (active) AgtColors.Gold else AgtColors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        entry.badge?.let { b ->
            // badgeTick is the recomposition key: a bound badge
            // re-evaluates on the frame's five second rhythm.
            val bound = remember(b, badgeTick) {
                if (b is TabBadge.Bound) evaluateBoundBadge(b, data) else null
            }
            BadgePill(b, bound)
        }
    }
}

@Composable
private fun BottomBar(
    current: Dest,
    shell: ValidatedShell,
    specIcons: Map<String, SpecIcon>,
    dataEnv: DataEnv,
    badgeTick: Int,
    onTab: (Dest) -> Unit
) {
    fun destOf(tab: ShellTab): Dest = when (val d = tab.dest) {
        is TabDest.Native -> when (d.name) {
            "deployments" -> Dest.NativeFallback("deployments")
            "console" -> Dest.ConsoleTerminal
            "agent" -> Dest.NativeFallback("agent")
            "templates" -> Dest.NativeFallback("templates")
            "settings" -> Dest.NativeFallback("settings")
            else -> Dest.Home
        }
        is TabDest.Feature -> Dest.Feature(d.id)
        is TabDest.Screen -> Dest.SpecScreen(d.id)
    }
    fun tabKey(tab: ShellTab): String = when (val d = tab.dest) {
        is TabDest.Native -> "native:${d.name}"
        is TabDest.Feature -> "feature:${d.id}"
        is TabDest.Screen -> "screen:${d.id}"
    }
    val currentKey = when (current) {
        is Dest.Home -> "native:home"
        is Dest.ConsoleTerminal -> "native:console"
        is Dest.Diagnostics -> "diagnostics"
        is Dest.Feature -> "feature:${current.id}"
        is Dest.NativeFallback -> "native:${current.screenId}"
        is Dest.SpecScreen -> when (current.id) {
            // The detail and create screens belong to the
            // deployments tab family.
            "deployment-detail", "deployment-new" ->
                if (shell.tabs.any {
                        it.dest == TabDest.Screen("deployments")
                    }
                ) {
                    "screen:deployments"
                } else {
                    "native:deployments"
                }
            else -> "screen:${current.id}"
        }
    }
    // The compiled app's highlight families survive as fallbacks: a
    // feature with no tab of its own still lights the Host tab, and
    // so does the diagnostics surface.
    val selectedKey = when {
        shell.tabs.any { tabKey(it) == currentKey } -> currentKey
        current is Dest.Feature -> "native:home"
        current is Dest.Diagnostics -> "native:home"
        else -> currentKey
    }
    // Responsive bar (P2.5): every tab takes an equal weighted
    // share of the full width, and its label is one line,
    // ellipsized inside its own share. Seven tabs with the longest
    // allowed labels fit a narrow phone with no clipping of the
    // bar itself and no overlap between tabs; the pure policy
    // behind these numbers is features/BottomBarLayout.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(AgtColors.Surface)
            .border(1.dp, AgtColors.Stroke)
            .padding(vertical = 8.dp)
    ) {
        for (tab in shell.tabs) {
            val selected = tabKey(tab) == selectedKey
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onTab(destOf(tab)) }
                    .padding(
                        horizontal =
                            com.novainc.agt.features.BottomBarLayout.TAB_PADDING_DP.dp,
                        vertical = 4.dp
                    ),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Grammar generation 3: the tab icon renders
                // through AgtIcon (a spec icon when the document
                // defines one under the tab's icon name), with
                // the tab's badge pill on its top end corner.
                Box {
                    AgtIcon(
                        tab.icon,
                        if (selected) AgtColors.Gold else AgtColors.TextDim,
                        Modifier.size(22.dp),
                        specIcons
                    )
                    tab.badge?.let { b ->
                        val bound = remember(b, badgeTick) {
                            if (b is TabBadge.Bound) {
                                evaluateBoundBadge(b, dataEnv)
                            } else {
                                null
                            }
                        }
                        BadgePill(
                            b, bound,
                            Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 7.dp, y = (-3).dp)
                        )
                    }
                }
                Text(
                    tab.label,
                    color = if (selected) AgtColors.Gold else AgtColors.TextDim,
                    fontSize = 11.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun HomeScreen(
    onOpenConsole: () -> Unit,
    onSettings: () -> Unit,
    onOpenDeploy: () -> Unit,
    onOpenFeature: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { AgtRuntime.get(context) }

    val monitor = remember { NetworkMonitor(context) }
    LaunchedEffect(Unit) { monitor.start(scope) }
    val connection by monitor.reconnector.state.collectAsState()
    val serviceRunning by AgtService.running.collectAsState()
    val serviceBase by AgtService.serviceUptimeBaseMs.collectAsState()
    val tunnelState by runtime.tunnel.state.collectAsState()
    val tunnelDetail by runtime.tunnel.detail.collectAsState()
    val tunnelLatency by runtime.tunnel.latencyMs.collectAsState()
    val firebaseState by runtime.firebase.state.collectAsState()
    val firebaseDetail by runtime.firebase.detail.collectAsState()
    val firebaseLatency by runtime.firebase.latencyMs.collectAsState()
    val supabaseLatency by runtime.supabase.latencyMs.collectAsState()
    val syncError by runtime.syncError.collectAsState()
    val lastSyncOkMs by runtime.lastSyncOkMs.collectAsState()
    val linuxReady by runtime.linuxReady.collectAsState()
    val installing by runtime.installing.collectAsState()
    val installProgress by runtime.installProgress.collectAsState()
    val installStatus by runtime.installStatus.collectAsState()

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    fun startService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        AgtService.start(context)
    }

    var tickMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var telemetry by remember { mutableStateOf<TelemetrySnapshot?>(null) }
    var batteryExempt by remember { mutableStateOf(false) }
    var heartbeats by remember { mutableStateOf<List<String>>(emptyList()) }
    var deployments by remember { mutableStateOf(runtime.store.loadDeployments()) }
    var featureSpec by remember {
        mutableStateOf(runtime.featureHost.current)
    }
    LaunchedEffect(Unit) {
        // The host starts itself: opening the app is enough. Linux
        // extraction and every leg come up inside the service with no
        // setup steps left for the owner.
        if (!AgtService.running.value) startService()
        while (true) {
            tickMs = SystemClock.elapsedRealtime()
            // P2.6: disk reads run on the IO dispatcher and the
            // refresh cadence is 5 seconds, not 1; the spec itself
            // is observed through the host flow, so a new spec does
            // not wait for this loop.
            val io = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Triple(
                    Telemetry.read(context),
                    HeartbeatLog.readLines(context).takeLast(3),
                    runtime.store.loadDeployments()
                )
            }
            telemetry = io.first
            heartbeats = io.second
            deployments = io.third
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            batteryExempt = pm.isIgnoringBatteryOptimizations(context.packageName)
            featureSpec = runtime.featureHost.current
            delay(5000)
        }
    }

    val pulse = rememberInfiniteTransition(label = "pulse")
    val pulseScale by pulse.animateFloat(
        initialValue = 1f, targetValue = 1.45f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseScale"
    )
    val pulseAlpha by pulse.animateFloat(
        initialValue = 1f, targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha"
    )

    val uptimeMs = if (serviceRunning && serviceBase > 0) tickMs - serviceBase else 0L
    val runningCount = deployments.count { it.status == "running" }
    val tunnelLive = tunnelState == TunnelLeg.State.CONNECTED
    val firebaseLive = firebaseState == FirebaseLeg.State.CONNECTED
    // Live means a sync cycle actually landed with no error since,
    // never merely that a key was baked into the build.
    val supabaseLive = runtime.supabase.configured && lastSyncOkMs > 0L && syncError == null
    val liveCount = listOf(tunnelLive, firebaseLive, supabaseLive).count { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 20.dp)
    ) {
        // Header: shield tile, AGT wordmark with the gold dot, bell.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.Black)
                    .border(1.5.dp, AgtColors.Gold, RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center
            ) {
                LineIcon(IconKind.Shield, AgtColors.Gold, Modifier.size(24.dp))
            }
            Spacer(Modifier.width(12.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text("AGT", color = AgtColors.TextPrimary, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                Text(".", color = AgtColors.Gold, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(AgtColors.Surface)
                    .border(1.dp, AgtColors.Stroke, CircleShape)
                    .clickable { onSettings() },
                contentAlignment = Alignment.Center
            ) {
                LineIcon(IconKind.Bell, AgtColors.TextDim, Modifier.size(21.dp))
            }
        }

        Spacer(Modifier.height(16.dp))

        // Banner: truthful host state from the service alone. Stopped
        // means OFFLINE and a zero uptime; device uptime never poses
        // as host uptime again.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(AgtColors.Surface)
                .border(1.5.dp, AgtColors.Gold, RoundedCornerShape(20.dp))
                .padding(18.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .scale(if (serviceRunning) pulseScale else 1f)
                        .alpha(if (serviceRunning) pulseAlpha else 1f)
                        .clip(CircleShape)
                        .background(if (serviceRunning) AgtColors.Emerald else AgtColors.Danger)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    if (serviceRunning) "HOST ONLINE" else "HOST OFFLINE",
                    color = AgtColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, AgtColors.Gold, RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        Build.MODEL.uppercase(),
                        color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Uptime", color = AgtColors.TextDim, fontSize = 14.sp)
                Spacer(Modifier.width(12.dp))
                Text(
                    formatDuration(uptimeMs),
                    color = AgtColors.Gold, fontSize = 20.sp, fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(14.dp))
            if (serviceRunning) {
                Button(
                    onClick = { AgtService.stop(context) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AgtColors.SurfaceHigh, contentColor = AgtColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Stop service") }
            } else {
                Button(
                    onClick = { startService() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AgtColors.Gold, contentColor = Color.Black
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Start service", fontWeight = FontWeight.Bold) }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Resilience strip: three columns, real states.
        AgtCard {
            Row {
                ResilienceColumn(
                    Modifier.weight(1f), IconKind.Refresh, "Unlimited Reconnection",
                    when (connection) {
                        is ConnectionState.Online -> "Linked" to AgtColors.Emerald
                        is ConnectionState.Reconnecting -> "Searching" to AgtColors.Gold
                        is ConnectionState.Offline -> "Searching" to AgtColors.Gold
                    }
                )
                Box(
                    Modifier
                        .width(1.dp)
                        .height(96.dp)
                        .background(AgtColors.Stroke)
                )
                ResilienceColumn(
                    Modifier.weight(1f), IconKind.Squares, "Background + Foreground",
                    if (serviceRunning) "Always on" to AgtColors.Gold else "Stopped" to AgtColors.TextDim
                )
                Box(
                    Modifier
                        .width(1.dp)
                        .height(96.dp)
                        .background(AgtColors.Stroke)
                )
                ResilienceColumn(
                    Modifier.weight(1f), IconKind.Lock, "Runs While Locked",
                    "Nothing changes" to AgtColors.Emerald
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Connection legs, one headed card as designed.
        AgtCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CONNECTION LEGS", color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.weight(1f))
                Text(
                    "$liveCount OF 3 LIVE",
                    color = if (liveCount == 3) AgtColors.Emerald else AgtColors.Amber,
                    fontSize = 11.sp, fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(6.dp))
            LegRow(
                IconKind.Cloud, "Cloudflare Tunnel", "Inbound reach, no open ports",
                legStateLabel(tunnelLive, tunnelState == TunnelLeg.State.STARTING, tunnelState == TunnelLeg.State.ERROR),
                formatLatency(tunnelLatency),
                if (!tunnelLive && tunnelDetail.isNotEmpty()) tunnelDetail else null
            )
            LegDivider()
            LegRow(
                IconKind.Flame, "Firebase", "Realtime doorbell for agent jobs",
                legStateLabel(firebaseLive, false, firebaseState == FirebaseLeg.State.ERROR),
                formatLatency(firebaseLatency),
                if (!firebaseLive && firebaseDetail.isNotEmpty()) firebaseDetail else null
            )
            LegDivider()
            LegRow(
                IconKind.Database, "Supabase", "Registry, jobs and history",
                legStateLabel(
                    supabaseLive,
                    runtime.supabase.configured && lastSyncOkMs == 0L && syncError == null,
                    syncError != null
                ),
                formatLatency(supabaseLatency),
                when {
                    syncError != null -> "Sync failing: $syncError"
                    !runtime.supabase.configured ->
                        "This build carries no anon key. CI bakes it from the repo secret."
                    else -> null
                }
            )
        }

        Spacer(Modifier.height(14.dp))

        // Telemetry tile grid, 3 by 2, all values read live.
        AgtCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("TELEMETRY", color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.weight(1f))
                Text(
                    "$runningCount DEPLOYMENTS RUNNING",
                    color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(12.dp))
            val t = telemetry
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Cpu,
                    if (t != null) "${t.cpuPercent.toInt()}%" else "...",
                    "CPU", AgtColors.Gold,
                    if (t != null) t.cpuPercent / 100f else 0f
                )
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Memory,
                    if (t != null) "${formatGb(t.memoryUsedGb)} / ${t.memoryTotalGb.toInt()} GB" else "...",
                    "MEMORY", AgtColors.Gold,
                    if (t != null && t.memoryTotalGb > 0) (t.memoryUsedGb / t.memoryTotalGb).toFloat() else 0f
                )
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Storage,
                    if (t != null) "${t.storageFreeGb.toInt()} GB free" else "...",
                    "STORAGE", AgtColors.Emerald,
                    if (t != null && t.storageTotalGb > 0) (1.0 - t.storageFreeGb / t.storageTotalGb).toFloat() else 0f
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Battery,
                    if (t != null) "${t.batteryPercent}%${if (t.batteryCharging) " chg" else ""}" else "...",
                    "BATTERY", AgtColors.Emerald,
                    if (t != null) t.batteryPercent / 100f else 0f
                )
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Thermometer,
                    if (t != null) "${formatGb(t.batteryTempC)} °C" else "...",
                    "TEMP", AgtColors.Emerald,
                    if (t != null) (t.batteryTempC / 50.0).toFloat() else 0f
                )
                TelemetryTile(
                    Modifier.weight(1f), IconKind.Signal,
                    if (t != null) "${formatGb(t.networkMbps)} Mbps" else "...",
                    if (t != null && t.networkLabel.isNotEmpty()) "NETWORK · ${t.networkLabel}" else "NETWORK",
                    AgtColors.Gold,
                    if (t != null) (t.networkMbps / 50.0).toFloat() else 0f
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Quick actions.
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            QuickAction(Modifier.weight(1f), IconKind.Plus, "Deploy") { onOpenDeploy() }
            QuickAction(Modifier.weight(1f), IconKind.Console, "Console") { onOpenConsole() }
            QuickAction(Modifier.weight(1f), IconKind.Download, "Snapshot") { runtime.syncNow() }
            QuickAction(Modifier.weight(1f), IconKind.Refresh, "Tunnel") { runtime.restartTunnel() }
        }

        Spacer(Modifier.height(14.dp))

        // Features: the remotely published, signature-verified
        // feature set. Rendered only when a spec is active; a
        // feature disabled by the publisher shows as disabled and
        // cannot be opened. Nothing here executes anything: a tap
        // only navigates to the feature's screen.
        val spec = featureSpec
        if (spec != null && spec.features.any { !it.hiddenByCoreVersion }) {
            AgtCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("FEATURES", color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "SPEC v${spec.specVersion}",
                        color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(8.dp))
                for (f in spec.features.filter { !it.hiddenByCoreVersion }) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !f.disabled) { onOpenFeature(f.id) }
                            .padding(vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AgtIcon(
                            f.icon,
                            if (f.disabled) AgtColors.TextDim else AgtColors.Gold,
                            Modifier.size(21.dp),
                            spec.icons
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            f.title,
                            color = if (f.disabled) AgtColors.TextDim else AgtColors.TextPrimary,
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.weight(1f))
                        if (f.disabled) {
                            StatusPill("DISABLED", AgtColors.TextDim)
                        } else {
                            LineIcon(IconKind.ChevronRight, AgtColors.TextDim, Modifier.size(18.dp))
                        }
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // Linux layer: part of the app, extracted automatically on
        // first start. No install button; a retry appears only if the
        // automatic install actually failed.
        AgtCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(AgtColors.SurfaceHigh),
                    contentAlignment = Alignment.Center
                ) {
                    LineIcon(IconKind.Console, AgtColors.Gold, Modifier.size(21.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Debian bookworm", color = AgtColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            linuxReady -> "Installed with the app. python3, node 18, git, curl."
                            installing -> installStatus.ifEmpty { "Setting up Linux" }
                            installStatus.startsWith("Install failed") -> installStatus
                            else -> "Setting up automatically on first start."
                        },
                        color = AgtColors.TextDim, fontSize = 12.sp
                    )
                }
                StatusPill(
                    when {
                        linuxReady -> "READY"
                        installing -> "SETTING UP"
                        installStatus.startsWith("Install failed") -> "FAILED"
                        else -> "QUEUED"
                    },
                    when {
                        linuxReady -> AgtColors.Emerald
                        installStatus.startsWith("Install failed") -> AgtColors.Danger
                        else -> AgtColors.Amber
                    },
                    pulsing = linuxReady || installing
                )
            }
            if (installing) {
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(AgtColors.SurfaceHigh)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(installProgress.coerceIn(0f, 1f))
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(AgtColors.Gold)
                    )
                }
            } else if (!linuxReady && installStatus.startsWith("Install failed")) {
                Spacer(Modifier.height(12.dp))
                GhostButton("Retry setup", onClick = { runtime.installLinux() }, modifier = Modifier.fillMaxWidth())
            }
        }

        Spacer(Modifier.height(14.dp))

        AgtCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LineIcon(IconKind.Shield, AgtColors.Gold, Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("RESILIENCE DETAIL", color = AgtColors.Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(10.dp))
            ResilienceRow(
                "Unlimited reconnection",
                when (val c = connection) {
                    is ConnectionState.Online -> "Linked"
                    is ConnectionState.Reconnecting ->
                        "Reconnecting, attempt ${c.attempt}, next retry in ${c.nextDelayMs / 1000}s, never gives up"
                    is ConnectionState.Offline -> "Offline, retry loop armed forever"
                }
            )
            ResilienceRow(
                "Battery exemption",
                if (batteryExempt) "Exempt, unrestricted" else "Not exempt yet, tap below"
            )
            ResilienceRow(
                "Redmi autostart",
                "MIUI can block background starts, allow AGT in autostart below"
            )
            ResilienceRow(
                "Watchdog",
                "Alarm chain checks the host every 2 minutes and revives it"
            )
        }

        Spacer(Modifier.height(14.dp))
        if (heartbeats.isNotEmpty()) {
            AgtCard {
                Text("SERVICE LOG", color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                for (line in heartbeats) {
                    Text(line, color = AgtColors.TextDim, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        OutlinedButton(
            onClick = { requestBatteryExemption(context) },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Request battery exemption", color = AgtColors.TextPrimary) }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = { openMiuiAutostart(context) },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Allow autostart (Redmi / MIUI)", color = AgtColors.TextPrimary) }
    }
}

/** The legs card state word: Live, Starting, Waiting, Error, or Off. */
private fun legStateLabel(live: Boolean, starting: Boolean, error: Boolean): Pair<String, Color> = when {
    live -> "Live" to AgtColors.Emerald
    error -> "Error" to AgtColors.Danger
    starting -> "Starting" to AgtColors.Amber
    else -> "Waiting" to AgtColors.Amber
}

@Composable
private fun LegDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .height(1.dp)
            .background(AgtColors.Stroke)
    )
}

@Composable
private fun LegRow(
    icon: IconKind, name: String, role: String,
    state: Pair<String, Color>, latency: String, detail: String?
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(AgtColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, AgtColors.Gold, Modifier.size(21.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = AgtColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(role, color = AgtColors.TextDim, fontSize = 12.sp)
            if (detail != null) {
                Text(detail, color = AgtColors.TextDim, fontSize = 11.sp)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(state.second)
            )
            Spacer(Modifier.width(6.dp))
            Text(state.first, color = state.second, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (latency.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(latency, color = AgtColors.TextDim, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ResilienceColumn(
    modifier: Modifier, icon: IconKind, title: String, status: Pair<String, Color>
) {
    Column(
        modifier = modifier.padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(AgtColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, AgtColors.Gold, Modifier.size(20.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            title, color = AgtColors.TextPrimary, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(status.second)
            )
            Spacer(Modifier.width(5.dp))
            Text(status.first, color = AgtColors.TextDim, fontSize = 11.5.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun TelemetryTile(
    modifier: Modifier, icon: IconKind, value: String, label: String,
    barColor: Color, fraction: Float
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(AgtColors.SurfaceHigh)
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(
                value, color = AgtColors.TextPrimary, fontSize = 15.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), maxLines = 1
            )
            LineIcon(icon, AgtColors.Gold, Modifier.size(17.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = AgtColors.TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(AgtColors.Stroke)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(barColor)
            )
        }
    }
}

@Composable
private fun QuickAction(modifier: Modifier, icon: IconKind, label: String, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(AgtColors.Surface)
            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(16.dp))
            .clickable { onClick() }
            .padding(vertical = 13.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LineIcon(icon, AgtColors.Gold, Modifier.size(20.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, color = AgtColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ResilienceRow(title: String, state: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(AgtColors.Emerald)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, color = AgtColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(state, color = AgtColors.TextDim, fontSize = 12.sp)
        }
    }
}

/**
 * MIUI hides background autostart behind its own security center, and
 * on a Redmi that switch matters more than any code: if MIUI blocks
 * the start, no receiver ever runs. Deep-link straight to the MIUI
 * autostart manager, falling back to the plain app settings page on
 * anything that is not MIUI.
 */
private fun openMiuiAutostart(context: Context) {
    val miui = Intent().apply {
        component = android.content.ComponentName(
            "com.miui.securitycenter",
            "com.miui.permcenter.autostart.AutoStartManagementActivity"
        )
    }
    try {
        context.startActivity(miui)
    } catch (e: Exception) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + context.packageName)
                )
            )
        } catch (ignored: Exception) {
        }
    }
}

private fun requestBatteryExemption(context: Context) {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    if (pm.isIgnoringBatteryOptimizations(context.packageName)) return
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + context.packageName)
            )
        )
    } catch (e: Exception) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}
