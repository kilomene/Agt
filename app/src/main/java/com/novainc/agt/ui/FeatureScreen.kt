package com.novainc.agt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.core.Deployment
import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.features.ActionExecutor
import com.novainc.agt.features.Binding
import com.novainc.agt.features.FeatureAction
import com.novainc.agt.features.FeatureNode
import com.novainc.agt.features.NavTarget
import com.novainc.agt.features.ScreenStateHolder
import com.novainc.agt.features.ValidatedFeature
import com.novainc.agt.features.ValueSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One remotely published feature, rendered from its validated spec.
 *
 * The renderer covers exactly the closed node grammar (section,
 * text, status, keyValue, field, button, divider). There is no
 * WebView, no remote HTML, no downloaded code and no arbitrary
 * intent anywhere in this screen: a button's action goes to the
 * local ActionExecutor and nowhere else.
 *
 * Nothing executes at render, recomposition, screen entry, state
 * refresh or binding update time. The executor is called from one
 * place only: the tap handler below (and its confirmation). Binding
 * reads are plain reads of local app state.
 *
 * A sensitive capability result (a watch or desktop link) lives
 * only in this screen's in-memory state after the tap that asked
 * for it. It is never written to disk, never logged, and it dies
 * with the screen. Copying happens only through the explicit Copy
 * button.
 */
@Composable
fun FeatureScreen(
    featureId: String,
    onBack: () -> Unit,
    onOpenConsole: () -> Unit,
    onOpenDeployment: (String) -> Unit,
    onOpenScreen: (String, Map<String, String>) -> Unit = { _, _ -> },
    onOpenTab: (com.novainc.agt.features.TabDest) -> Unit = {},
    onOpenLink: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { AgtRuntime.get(context) }

    var feature by remember { mutableStateOf<ValidatedFeature?>(null) }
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
    var activeSpecVersion by remember { mutableStateOf(0L) }
    // Generation 2 screen state: dialogs, menus, list orders and
    // the refresh tick outcomes bump.
    val uiState = remember { Gen2UiState() }
    var tick by remember { mutableStateOf(0) }
    var activeSpec by remember { mutableStateOf<com.novainc.agt.features.ValidatedSpec?>(null) }
    val monitorBanner by runtime.featureMonitors.banner.collectAsState()

    // Screen state lifecycle (P1.4, P2.4): the holder keys state
    // by (feature id, spec version). A key change rebuilds fields
    // from the feature's own initials and clears the sensitive
    // value, any pending confirmation and the message; a disabled
    // or vanished feature clears sensitive and pending at once.
    val holder = remember { ScreenStateHolder() }

    LaunchedEffect(featureId, activeSpecVersion) {
        sensitive = null
        pendingConfirm = null
        holder.sensitive = null
        holder.pending = null
    }

    // Live local state for bindings (P2.6): disk reads run on the
    // IO dispatcher on a 5 second cadence, never synchronously on
    // the main thread every second. Reads only: nothing here can
    // execute an action.
    VisibleLaunchedEffect(featureId) {
        while (true) {
            val spec = runtime.featureHost.current
            val f = spec?.features?.firstOrNull { it.id == featureId }
            feature = f
            activeSpec = spec
            activeSpecVersion = spec?.specVersion ?: 0L
            tick++
            deployments = withContext(Dispatchers.IO) {
                runtime.store.loadDeployments().map {
                    it.copy(status = runtime.supervisor.displayStatus(it))
                }
            }
            addons = withContext(Dispatchers.IO) { runtime.addons.list() }
            if (f == null || !f.visible) {
                holder.onOwnerDisabled()
                sensitive = null
                pendingConfirm = null
            } else {
                val initials = com.novainc.agt.features.ActionWalk.fieldsIn(f.nodes)
                    .associate { it.id to (it.initial ?: "") }
                if (holder.bind(f.id, spec?.specVersion ?: 0L, initials)) {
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
    // (P1.2, P1.3): the action is resolved once at tap time into
    // an immutable snapshot, and execution revalidates it against
    // the spec active at execution time. Live field state is
    // never read at execution time.
    fun runPrepared(prepared: ActionExecutor.PreparedAction) {
        if (running) return
        running = true
        scope.launch(Dispatchers.IO) {
            val outcome = runtime.featureExecutor.executePrepared(prepared) {
                runtime.featureHost.current
            }
            withContext(Dispatchers.Main) {
                running = false
                showOutcome(outcome)
            }
        }
    }

    /** The device-auth gate: a prepared action whose modifiers
     * demand it runs only after the OS credential prompt
     * succeeds. The executor never sees the prompt or its result. */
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

    /** Every gen2 action entry point (buttons, list rows, menus,
     * form submits, chains) funnels through here: the renderer's
     * visibility expression gates first, then prepare, then the
     * confirmation rule, then the device-auth gate. */
    fun runAction(
        f: ValidatedFeature,
        action: FeatureAction,
        modifiers: com.novainc.agt.features.ActionModifiers,
        itemValues: Map<String, String>
    ) {
        val whenExpr = modifiers.whenExpr
        if (whenExpr != null) {
            val scope = com.novainc.agt.features.EvalScope(
                fieldValues,
                itemValues.mapValues { it.value as Any? }
            )
            if (!com.novainc.agt.features.ExprEval.evalBool(whenExpr, scope)) {
                message = "That is not available right now."
                messageIsError = true
                return
            }
        }
        val executor = runtime.featureExecutor
        val prepared = executor.prepare(
            f, activeSpecVersion, action, fieldValues, modifiers, itemValues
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleIconButton(IconKind.ChevronLeft, onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    feature?.title ?: "Feature",
                    color = AgtColors.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Published feature, verified on this phone",
                    color = AgtColors.TextDim,
                    fontSize = 13.sp
                )
            }
            feature?.let {
                LineIcon(iconFor(it.icon), AgtColors.Gold, Modifier.size(26.dp))
            }
        }

        Spacer(Modifier.height(18.dp))

        val f = feature
        if (f == null || !f.visible) {
            EmptyState("This feature is not available on this phone.")
            return@Column
        }

        // Unmet requirements are shown, never hidden: the feature
        // renders, and anything it cannot reach reports itself
        // unavailable through the normal outcome path.
        val missingAddons = f.requires.addons.filter { id ->
            addons.none { it.manifest.id == id }
        }
        val missingDeps = f.requires.deployments.filter { id ->
            deployments.none { it.id == id }
        }
        if (missingAddons.isNotEmpty() || missingDeps.isNotEmpty()) {
            AgtCard {
                Text(
                    "SOME REQUIREMENTS ARE MISSING",
                    color = AgtColors.Amber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                for (id in missingAddons) {
                    Text(
                        "Add-on not installed: $id",
                        color = AgtColors.TextDim, fontSize = 13.sp
                    )
                }
                for (id in missingDeps) {
                    Text(
                        "Deployment not found: $id",
                        color = AgtColors.TextDim, fontSize = 13.sp
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        // Confirmation sheet: shown only after a tap on a mutating
        // action, carrying locally written text (for a field-built
        // URL, the resolved host and the full resolved URL).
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
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
            if (banner.screenId == null || banner.screenId == featureId) {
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

        // The node tree renders through the shared gen2 body:
        // generation 1 nodes and generation 2 nodes alike.
        Box(Modifier.weight(1f)) {
            SpecScreenBody(
                nodes = f.nodes,
                env = RenderEnv(
                    runtime = runtime,
                    owner = f,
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
                        runAction(f, action, modifiers, itemValues)
                    },
                    embed = { }
                )
            )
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

/** The live status of one binding, read from local app state. */
private fun bindingStatus(
    binding: Binding,
    deployments: List<Deployment>,
    addons: List<AddonManifest.Installed>
): Pair<String, Color> = when (binding.source) {
    "deployment" -> {
        val d = deployments.firstOrNull { it.id == binding.id }
        when {
            d == null -> "NOT FOUND" to AgtColors.Danger
            d.status == "running" -> "RUNNING" to AgtColors.Emerald
            d.status == "crash-looping" -> "CRASH-LOOPING" to AgtColors.Danger
            d.status == "starting" -> "STARTING" to AgtColors.Amber
            else -> "STOPPED" to AgtColors.TextDim
        }
    }
    else -> {
        val a = addons.firstOrNull { it.manifest.id == binding.id }
        if (a == null) {
            "NOT INSTALLED" to AgtColors.Danger
        } else {
            "INSTALLED ${a.manifest.version}" to AgtColors.Emerald
        }
    }
}

private fun bindingLabel(binding: Binding): String = when (binding.source) {
    "deployment" -> "Deployment"
    else -> "Add-on"
}

@Composable
internal fun StatusRow(
    binding: Binding,
    deployments: List<Deployment>,
    addons: List<AddonManifest.Installed>
) {
    val (text, color) = bindingStatus(binding, deployments, addons)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(AgtColors.Surface)
            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                bindingLabel(binding),
                color = AgtColors.TextDim, fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                binding.id,
                color = AgtColors.TextPrimary, fontSize = 13.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        TintedPill(text, color, pulsing = text == "RUNNING")
    }
}

@Composable
internal fun KeyValueRow(
    node: FeatureNode.KeyValue,
    fieldValues: Map<String, String>,
    deployments: List<Deployment>,
    addons: List<AddonManifest.Installed>,
    gen2Text: String? = null
) {
    val value = when (val v = node.value) {
        is ValueSource.Static -> v.text to AgtColors.TextPrimary
        is ValueSource.FieldRef -> (fieldValues[v.fieldId] ?: "") to AgtColors.TextPrimary
        is ValueSource.Bound -> bindingStatus(v.binding, deployments, addons)
        // Generation 2 values resolve through the data layer,
        // which this row does not hold; the gen2 renderer passes
        // the resolved text in. A gen2 value reaching this row
        // without one renders empty rather than wrong.
        is ValueSource.Gen2 -> (gen2Text ?: "") to AgtColors.TextPrimary
    }
    if (node.label.isEmpty()) {
        // The approved meta caption form: a port or owner value
        // with no label draws as one dim caption at natural
        // width, so a space between row can pin it to the end.
        Text(value.first, color = AgtColors.TextDim, fontSize = 12.sp)
        return
    }
    // The approved keyValue pitch: 4dp of padding inside the
    // row and no spacer after it.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(node.label, color = AgtColors.TextDim, fontSize = 13.sp)
        Spacer(Modifier.weight(1f))
        Text(
            value.first,
            color = value.second,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
internal fun ButtonRow(
    node: FeatureNode.Button,
    enabled: Boolean,
    description: String?,
    specIcons: Map<String, com.novainc.agt.features.SpecIcon> = emptyMap(),
    onTap: () -> Unit
) {
    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(AgtColors.Surface)
                .border(1.dp, AgtColors.Stroke, RoundedCornerShape(14.dp))
                .clickable(enabled = enabled) { onTap() }
                .padding(horizontal = 14.dp, vertical = 13.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgtIcon(
                    node.icon,
                    if (enabled) AgtColors.Gold else AgtColors.TextDim,
                    Modifier.size(20.dp),
                    specIcons
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    node.label,
                    color = AgtColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.weight(1f))
                LineIcon(IconKind.ChevronRight, AgtColors.TextDim, Modifier.size(18.dp))
            }
        }
        if (description != null) {
            Spacer(Modifier.height(4.dp))
            Text(description, color = AgtColors.TextDim, fontSize = 11.5.sp)
        }
    }
}

/** Icon names in a spec are validated against the local set; an
 * unknown name was already substituted at validation time, and this
 * lookup falls back the same way rather than ever failing. */
internal fun iconFor(name: String?): IconKind {
    if (name == null) return IconKind.Squares
    return runCatching { IconKind.valueOf(name) }.getOrDefault(IconKind.Squares)
}
