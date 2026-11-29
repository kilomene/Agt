package com.novainc.agt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.HomeScreen
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.core.Deployment
import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.features.ActionExecutor
import com.novainc.agt.features.EvalScope
import com.novainc.agt.features.ExprEval
import com.novainc.agt.features.FabDef
import com.novainc.agt.features.FeatureAction
import com.novainc.agt.features.FeatureNode
import com.novainc.agt.features.FeatureRequires
import com.novainc.agt.features.NavTarget
import com.novainc.agt.features.ScreenStateHolder
import com.novainc.agt.features.SpecIcon
import com.novainc.agt.features.StickyFooter
import com.novainc.agt.features.ShellScreen as ShellScreenModel
import com.novainc.agt.features.ValidatedFeature
import com.novainc.agt.features.ValidatedSpec
import com.novainc.agt.features.screenOwnerFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One spec-defined screen from the active shell, rendered from its
 * validated nodes. This is the shell's counterpart to
 * [FeatureScreen]: the same closed node grammar, the same executor,
 * the same confirmation and sensitive-result handling, plus embed
 * blocks that place the app's native surfaces (the console above
 * all) inside a spec screen.
 *
 * Layout rule for embeds: a screen whose only node is an embed
 * renders that surface full-size. An embed among other nodes gets
 * a fixed-height block inside the scrolling column.
 *
 * Nothing executes at render or refresh time. Actions run only
 * from a tap, through the same ActionExecutor features use; the
 * executor's action log records the owner as "screen:<id>".
 */
@Composable
fun ShellScreen(
    screenId: String,
    onOpenConsole: () -> Unit,
    onOpenDeployment: (String) -> Unit,
    onOpenFeature: (String) -> Unit,
    onOpenDeploy: () -> Unit,
    onSettings: () -> Unit,
    onNewDeployment: () -> Unit,
    onDeployed: (String) -> Unit,
    onOpenScreen: (String, Map<String, String>) -> Unit = { _, _ -> },
    onOpenTab: (com.novainc.agt.features.TabDest) -> Unit = {},
    onOpenLink: (String) -> Unit = {},
    onBack: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    /** Grammar generation 4: the params this screen was opened
     * with. They resolve as param.<name> in every scope the
     * screen builds and are handed to the executor at prepare
     * time. */
    params: Map<String, String> = emptyMap(),
    /** Render one fixed spec instead of following the active
     * one: the route legacy native tabs take to the built-in
     * spec's screens when an older published spec is active. */
    specOverride: ValidatedSpec? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { AgtRuntime.get(context) }

    var screen by remember { mutableStateOf<ShellScreenModel?>(null) }
    var deployments by remember { mutableStateOf<List<Deployment>>(emptyList()) }
    var addons by remember { mutableStateOf<List<AddonManifest.Installed>>(emptyList()) }
    var fieldValues by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var message by remember { mutableStateOf<String?>(null) }
    var messageIsError by remember { mutableStateOf(false) }
    var sensitive by remember { mutableStateOf<String?>(null) }
    var pendingConfirm by remember {
        mutableStateOf<ActionExecutor.PreparedAction?>(null)
    }
    var running by remember { mutableStateOf(false) }
    var activeSpec by remember { mutableStateOf<ValidatedSpec?>(null) }
    // Generation 2 screen state, shared with the renderer.
    val uiState = remember { Gen2UiState() }
    var tick by remember { mutableStateOf(0) }
    val monitorBanner by runtime.featureMonitors.banner.collectAsState()

    // Screen state lifecycle (P1.4, P2.4): the holder keys state
    // by ("screen:<id>", spec version). A key change rebuilds
    // fields from this screen's own initials and clears the
    // sensitive value, any pending confirmation and the message;
    // a vanished or disabled screen clears sensitive and pending
    // at once. Field initialization is per screen identity, never
    // an isEmpty shortcut.
    val holder = remember { ScreenStateHolder() }

    LaunchedEffect(screenId, activeSpec?.specVersion) {
        sensitive = null
        pendingConfirm = null
        holder.sensitive = null
        holder.pending = null
    }

    // Live shell state (P2.6): disk reads run on the IO
    // dispatcher on a 5 second cadence, never synchronously on
    // the main thread every second. Reads only: nothing here can
    // execute an action.
    LaunchedEffect(screenId) {
        while (true) {
            val spec = specOverride ?: runtime.featureHost.currentOrBuiltin
            val s = spec?.activeShell?.screens?.get(screenId)
            screen = s
            activeSpec = spec
            tick++
            deployments = withContext(Dispatchers.IO) {
                runtime.store.loadDeployments().map {
                    it.copy(status = runtime.supervisor.displayStatus(it))
                }
            }
            addons = withContext(Dispatchers.IO) { runtime.addons.list() }
            if (s == null || spec == null || screenId in spec.disabledIds) {
                holder.onOwnerDisabled()
                sensitive = null
                pendingConfirm = null
            } else {
                val initials = com.novainc.agt.features.ActionWalk.fieldsIn(s.nodes)
                    .associate { it.id to (it.initial ?: "") }
                if (holder.bind("screen:${s.id}", spec.specVersion, initials)) {
                    fieldValues = holder.fieldValues
                    sensitive = null
                    pendingConfirm = null
                    message = null
                    messageIsError = false
                }
            }
            delay(5000)
        }
    }

    /** The executor's owner handle for this screen, carrying the
     * active spec's real version (P1.3) so prepared actions from
     * this screen can be revalidated at execution time. Falls back
     * to a version 0 record only when no spec is loaded, in which
     * case no screen is shown either. */
    fun ownerOf(s: ShellScreenModel): ValidatedFeature =
        activeSpec?.let { screenOwnerFeature(it, s) } ?: ValidatedFeature(
            id = "screen:${s.id}",
            title = s.title,
            icon = "Squares",
            iconWasSubstituted = false,
            version = 0,
            minCoreVersion = null,
            requires = FeatureRequires(),
            nodes = s.nodes,
            hiddenByCoreVersion = false,
            disabled = false
        )

    fun showOutcome(outcome: ActionExecutor.Outcome) {
        when (outcome) {
            is ActionExecutor.Outcome.Message -> {
                message = outcome.text
                messageIsError = false
            }
            is ActionExecutor.Outcome.Sensitive -> {
                // Display only. Never stored, never logged.
                sensitive = outcome.value
                holder.sensitive = outcome.value
                message = null
            }
            is ActionExecutor.Outcome.Navigate -> when (val t = outcome.target) {
                is NavTarget.Console -> onOpenConsole()
                is NavTarget.DeploymentDetail -> onOpenDeployment(t.deploymentId)
                is NavTarget.Screen -> onOpenScreen(t.screenId, t.params)
                is NavTarget.Tab -> onOpenTab(t.dest)
                is NavTarget.Link -> onOpenLink(t.linkId)
                is NavTarget.Back -> onBack()
                is NavTarget.Diagnostics -> onOpenDiagnostics()
            }
            is ActionExecutor.Outcome.CopyText -> {
                val cm = context.getSystemService(
                    Context.CLIPBOARD_SERVICE
                ) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("AGT", outcome.text))
                message = "Copied"
                messageIsError = false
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
                    message = "Nothing could share that"
                    messageIsError = true
                }
            }
            is ActionExecutor.Outcome.Refresh -> {
                uiState.refreshTick++
            }
            is ActionExecutor.Outcome.OpenDialog -> {
                uiState.openDialogId = outcome.dialogId
            }
            is ActionExecutor.Outcome.CloseDialog -> {
                uiState.openDialogId = null
            }
            is ActionExecutor.Outcome.OpenMenu -> {
                uiState.openMenuId = outcome.menuId
            }
            is ActionExecutor.Outcome.MoveInList -> {
                val displayIds = uiState.listDisplayIds[outcome.listKey] ?: emptyList()
                val stored = runtime.orderStore.order(outcome.listKey)
                val next = com.novainc.agt.features.OrderLogic.moved(
                    stored, displayIds, outcome.itemId, outcome.direction
                )
                if (next != stored) {
                    scope.launch(Dispatchers.IO) {
                        runtime.orderStore.setOrder(outcome.listKey, next)
                    }
                    uiState.listDisplayIds[outcome.listKey] = next
                    uiState.refreshTick++
                }
            }
            is ActionExecutor.Outcome.OpenUrl -> {
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(outcome.url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    message = "Opened ${outcome.host} in your browser"
                    messageIsError = false
                } catch (e: Exception) {
                    message = "No browser could open ${outcome.host}"
                    messageIsError = true
                }
            }
            is ActionExecutor.Outcome.Failed -> {
                message = outcome.reason
                messageIsError = true
            }
            is ActionExecutor.Outcome.Busy -> {
                message = "Already working on it"
                messageIsError = false
            }
        }
    }

    // Every action goes through prepare plus executePrepared
    // (P1.2, P1.3): resolved once at tap time into an immutable
    // snapshot, revalidated against the spec active at execution
    // time. Live field state is never read at execution time.
    fun runPrepared(prepared: ActionExecutor.PreparedAction) {
        if (running) return
        running = true
        scope.launch(Dispatchers.IO) {
            val outcome = runtime.featureExecutor.executePrepared(prepared) {
                specOverride ?: runtime.featureHost.currentOrBuiltin
            }
            withContext(Dispatchers.Main) {
                running = false
                showOutcome(outcome)
            }
        }
    }

    /** The device-auth gate, identical to the feature screen's:
     * the prepared action runs only after the OS credential
     * prompt succeeds. */
    fun runPreparedGated(prepared: ActionExecutor.PreparedAction) {
        if (prepared.modifiers.authDevice) {
            authenticateWithDevice(
                context,
                onSuccess = { runPrepared(prepared) },
                onError = { reason ->
                    message = reason
                    messageIsError = true
                }
            )
        } else {
            runPrepared(prepared)
        }
    }

    /** Every gen2 action entry point funnels through here. */
    fun runAction(
        s: ShellScreenModel,
        action: FeatureAction,
        modifiers: com.novainc.agt.features.ActionModifiers,
        itemValues: Map<String, String>
    ) {
        val whenExpr = modifiers.whenExpr
        if (whenExpr != null) {
            val scope = com.novainc.agt.features.EvalScope(
                fieldValues,
                itemValues.mapValues { it.value as Any? },
                params
            )
            if (!com.novainc.agt.features.ExprEval.evalBool(whenExpr, scope)) {
                message = "That is not available right now."
                messageIsError = true
                return
            }
        }
        val executor = runtime.featureExecutor
        val owner = ownerOf(s)
        val prepared = executor.prepare(
            owner, owner.version, action, fieldValues, modifiers, itemValues,
            screenParams = params
        )
        if (prepared == null) {
            message = "This action cannot be prepared. Check the fields above."
            messageIsError = true
            return
        }
        if (executor.requiresConfirmation(action, modifiers)) {
            pendingConfirm = prepared
            holder.pending = prepared
        } else {
            runPreparedGated(prepared)
        }
    }

    val s = screen
    if (s == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 24.dp)
        ) {
            Text(
                "Screen",
                color = AgtColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(18.dp))
            EmptyState("This screen is not available on this phone.")
        }
        return
    }

    // Grammar generation 4: a screen opened without one of its
    // declared required params shows the missing-param notice,
    // never a crash and never a half-bound screen.
    val missingParams = s.requiredParams.filter { it !in params }
    if (missingParams.isNotEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 24.dp)
        ) {
            Text(
                s.title,
                color = AgtColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(18.dp))
            EmptyState(
                "This screen needs more information to open. " +
                    "Missing: ${missingParams.joinToString(", ")}."
            )
        }
        return
    }

    // A lone embed is the whole screen, full-size: this is how a
    // spec screen becomes, for example, the console with nothing
    // compiled around it.
    val only = s.nodes.singleOrNull()
    if (only is FeatureNode.Embed) {
        EmbedBlock(
            target = only.target,
            onOpenConsole = onOpenConsole,
            onOpenDeployment = onOpenDeployment,
            onOpenFeature = onOpenFeature,
            onOpenDeploy = onOpenDeploy,
            onSettings = onSettings,
            onNewDeployment = onNewDeployment,
            onDeployed = onDeployed,
            onOpenScreen = onOpenScreen,
            onOpenTab = onOpenTab,
            onOpenLink = onOpenLink,
            onBack = onBack,
            onOpenDiagnostics = onOpenDiagnostics
        )
        return
    }

    // Grammar generation 4: a lone terminal node is the whole
    // screen, full-size, the way the console embed used to be.
    if (only is com.novainc.agt.features.TerminalNode) {
        TerminalConsole()
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                s.title,
                color = AgtColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                "Part of the published shell, verified on this phone",
                color = AgtColors.TextDim,
                fontSize = 13.sp
            )
        }

        Spacer(Modifier.height(18.dp))

        // Confirmation sheet: shown only after a tap on a mutating
        // action, carrying locally written text.
        pendingConfirm?.let { prepared ->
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
                    color = AgtColors.TextPrimary, fontSize = 14.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                    GoldIconButton(
                        IconKind.Check, "Confirm",
                        onClick = {
                            pendingConfirm = null
                            holder.pending = null
                            runPreparedGated(prepared)
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !running
                    )
                    GhostButton(
                        "Cancel",
                        onClick = {
                            pendingConfirm = null
                            holder.pending = null
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // The sensitive result card: in-memory only, explicit copy.
        sensitive?.let { link ->
            AgtCard {
                Text(
                    "YOUR LINK",
                    color = AgtColors.Gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    link,
                    color = AgtColors.TextPrimary,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Shown only here. It is not saved anywhere on this phone.",
                    color = AgtColors.TextDim, fontSize = 12.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                    GoldIconButton(
                        IconKind.Download, "Copy link",
                        onClick = {
                            val cm = context.getSystemService(
                                Context.CLIPBOARD_SERVICE
                            ) as ClipboardManager
                            cm.setPrimaryClip(
                                ClipData.newPlainText("AGT link", link)
                            )
                            message = "Link copied"
                            messageIsError = false
                        },
                        modifier = Modifier.weight(1f)
                    )
                    GhostButton(
                        "Hide",
                        onClick = {
                            sensitive = null
                            holder.sensitive = null
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // A monitor banner addressed to this screen (or to every
        // screen) shows until dismissed.
        monitorBanner?.let { banner ->
            if (banner.screenId == null || banner.screenId == screenId) {
                AgtCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            banner.text,
                            color = AgtColors.TextPrimary,
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                        GhostButton(
                            "Dismiss",
                            onClick = { runtime.featureMonitors.clearBanner() }
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
            }
        }

        // The node tree renders through the shared gen2 body.
        Box(Modifier.weight(1f)) {
            SpecScreenBody(
                nodes = s.nodes,
                env = RenderEnv(
                    runtime = runtime,
                    owner = ownerOf(s),
                    spec = activeSpec,
                    fields = fieldValues,
                    onField = { id, v ->
                        fieldValues = fieldValues + (id to v)
                        holder.setField(id, v)
                    },
                    data = runtime.dataEnv,
                    deployments = deployments,
                    addons = addons,
                    ui = uiState,
                    tick = tick,
                    runAction = { action, modifiers, itemValues ->
                        runAction(s, action, modifiers, itemValues)
                    },
                    embed = { target ->
                        EmbedBlock(
                            target = target,
                            onOpenConsole = onOpenConsole,
                            onOpenDeployment = onOpenDeployment,
                            onOpenFeature = onOpenFeature,
                            onOpenDeploy = onOpenDeploy,
                            onSettings = onSettings,
                            onNewDeployment = onNewDeployment,
                            onDeployed = onDeployed,
                            onOpenScreen = onOpenScreen,
                            onOpenTab = onOpenTab,
                            onOpenLink = onOpenLink,
                            onBack = onBack,
                            onOpenDiagnostics = onOpenDiagnostics
                        )
                    },
                    params = params
                )
            )
            // Grammar generation 3: the floating action button.
            // The screen's own fab wins; the shell's fab applies
            // to spec screens without one. Native screens never
            // reach this composable, and a screen with no fab
            // anywhere renders exactly as before.
            val activeShell = activeSpec?.activeShell
            val fab = s.fab ?: activeShell?.fab
            if (fab != null && activeSpec != null) {
                val fabScope = EvalScope(fieldValues, null, params)
                val fabHidden = fab.hiddenWhen?.let {
                    !ExprEval.evalBool(it, fabScope)
                } ?: false
                if (!fabHidden) {
                    val fabDisabled = fab.disabledWhen?.let {
                        !ExprEval.evalBool(it, fabScope)
                    } ?: false
                    val hasStickyFooter = s.nodes.any { it is StickyFooter }
                    FabButton(
                        fab = fab,
                        specIcons = activeSpec?.icons ?: emptyMap(),
                        disabled = fabDisabled,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(
                                end = 4.dp,
                                bottom = if (hasStickyFooter) 84.dp else 4.dp
                            )
                    ) { runAction(s, fab.action, fab.modifiers, emptyMap()) }
                }
            }
        }

        message?.let { m ->
            Spacer(Modifier.height(4.dp))
            Text(
                m,
                color = if (messageIsError) AgtColors.Danger else AgtColors.Emerald,
                fontSize = 13.sp
            )
        }
    }
}

/** A surface placed as a block inside a spec screen by an embed
 * node (spec formats 1 to 4 only; format 5 rejects embeds).
 * Grammar generation 4 removed the native screens the targets
 * named, so each target now resolves to the built-in spec's
 * screen of the same surface, rendered from the built-in
 * document itself. The console target renders the terminal
 * component directly, and home falls back to the compiled home
 * surface only when no built-in spec is available. */
@Composable
private fun EmbedBlock(
    target: String,
    onOpenConsole: () -> Unit,
    onOpenDeployment: (String) -> Unit,
    onOpenFeature: (String) -> Unit,
    onOpenDeploy: () -> Unit,
    onSettings: () -> Unit,
    onNewDeployment: () -> Unit,
    onDeployed: (String) -> Unit,
    onOpenScreen: (String, Map<String, String>) -> Unit = { _, _ -> },
    onOpenTab: (com.novainc.agt.features.TabDest) -> Unit = {},
    onOpenLink: (String) -> Unit = {},
    onBack: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {}
) {
    val context = LocalContext.current
    val runtime = remember { AgtRuntime.get(context) }
    val builtin = runtime.featureHost.builtinSpec
    val screenId = if (target == "home") "host" else target
    when {
        target == "console" -> TerminalConsole()
        builtin != null &&
            builtin.activeShell.screens.containsKey(screenId) -> ShellScreen(
            screenId = screenId,
            onOpenConsole = onOpenConsole,
            onOpenDeployment = onOpenDeployment,
            onOpenFeature = onOpenFeature,
            onOpenDeploy = onOpenDeploy,
            onSettings = onSettings,
            onNewDeployment = onNewDeployment,
            onDeployed = onDeployed,
            onOpenScreen = onOpenScreen,
            onOpenTab = onOpenTab,
            onOpenLink = onOpenLink,
            onBack = onBack,
            onOpenDiagnostics = onOpenDiagnostics,
            specOverride = builtin
        )
        target == "home" -> HomeScreen(
            onOpenConsole = onOpenConsole,
            onSettings = onSettings,
            onOpenDeploy = onOpenDeploy,
            onOpenFeature = onOpenFeature
        )
        else -> EmptyState("This surface is not available.")
    }
}

/** Grammar generation 3's floating action button: round when the
 * fab carries no label, an extended pill when it does. The tone
 * picks the design system color; a disabled fab renders dimmed
 * and takes no tap. */
@Composable
private fun FabButton(
    fab: FabDef,
    specIcons: Map<String, SpecIcon>,
    disabled: Boolean,
    modifier: Modifier = Modifier,
    onTap: () -> Unit
) {
    val bg = when (fab.tone) {
        "neutral" -> AgtColors.SurfaceHigh
        "emerald" -> AgtColors.Emerald
        "amber" -> AgtColors.Amber
        "danger" -> AgtColors.Danger
        else -> AgtColors.Gold
    }
    val fg = if (fab.tone == "neutral") AgtColors.TextPrimary else Color.Black
    val dim = if (disabled) 0.45f else 1f
    if (fab.label != null) {
        Row(
            modifier = modifier
                .alpha(dim)
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .clickable(enabled = !disabled) { onTap() }
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AgtIcon(fab.icon, fg, Modifier.size(20.dp), specIcons)
            Spacer(Modifier.width(8.dp))
            Text(
                fab.label,
                color = fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold
            )
        }
    } else {
        Box(
            modifier = modifier
                .alpha(dim)
                .size(56.dp)
                .clip(CircleShape)
                .background(bg)
                .clickable(enabled = !disabled) { onTap() },
            contentAlignment = Alignment.Center
        ) {
            AgtIcon(fab.icon, fg, Modifier.size(24.dp), specIcons)
        }
    }
}
