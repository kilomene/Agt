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
    onOpenDeployment: (String) -> Unit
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
    LaunchedEffect(featureId) {
        while (true) {
            val spec = runtime.featureHost.current
            val f = spec?.features?.firstOrNull { it.id == featureId }
            feature = f
            activeSpecVersion = spec?.specVersion ?: 0L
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
                val initials = f.nodes.filterIsInstance<FeatureNode.Field>()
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

    fun onButtonTap(f: ValidatedFeature, action: FeatureAction) {
        val executor = runtime.featureExecutor
        val prepared = executor.prepare(f, activeSpecVersion, action, fieldValues)
        if (prepared == null) {
            message = "This action cannot be prepared. Check the fields above."
            messageIsError = true
            return
        }
        if (executor.requiresConfirmation(action)) {
            pendingConfirm = prepared
            holder.pending = prepared
        } else {
            runPrepared(prepared)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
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
                            runPrepared(prepared)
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

        for (node in f.nodes) {
            when (node) {
                is FeatureNode.Section -> {
                    Spacer(Modifier.height(10.dp))
                    SectionTitle(node.title.uppercase())
                    Spacer(Modifier.height(8.dp))
                }
                is FeatureNode.Text -> {
                    Text(
                        node.text,
                        color = AgtColors.TextPrimary,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(10.dp))
                }
                is FeatureNode.Divider -> {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .height(1.dp)
                            .background(AgtColors.Stroke)
                    )
                }
                is FeatureNode.Status -> {
                    StatusRow(node.binding, deployments, addons)
                    Spacer(Modifier.height(10.dp))
                }
                is FeatureNode.KeyValue -> {
                    KeyValueRow(node, fieldValues, deployments, addons)
                    Spacer(Modifier.height(10.dp))
                }
                is FeatureNode.Field -> {
                    AgtField(
                        value = fieldValues[node.id] ?: "",
                        onChange = { v ->
                            fieldValues = fieldValues + (node.id to v)
                            holder.setField(node.id, v)
                        },
                        label = node.label,
                        placeholder = node.initial ?: ""
                    )
                    Spacer(Modifier.height(12.dp))
                }
                is FeatureNode.Button -> {
                    ButtonRow(
                        node = node,
                        enabled = !running,
                        description = (node.action as? FeatureAction.CapabilityInvoke)
                            ?.let { runtime.featureExecutor.capabilityDescription(it.capabilityId) },
                        onTap = { onButtonTap(f, node.action) }
                    )
                    Spacer(Modifier.height(10.dp))
                }
                // Embeds are a shell-screen node; the validator
                // never lets one into a feature. This branch exists
                // only so the when stays exhaustive.
                is FeatureNode.Embed -> Unit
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
    addons: List<AddonManifest.Installed>
) {
    val value = when (val v = node.value) {
        is ValueSource.Static -> v.text to AgtColors.TextPrimary
        is ValueSource.FieldRef -> (fieldValues[v.fieldId] ?: "") to AgtColors.TextPrimary
        is ValueSource.Bound -> bindingStatus(v.binding, deployments, addons)
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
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
                LineIcon(
                    iconFor(node.icon),
                    if (enabled) AgtColors.Gold else AgtColors.TextDim,
                    Modifier.size(20.dp)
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
