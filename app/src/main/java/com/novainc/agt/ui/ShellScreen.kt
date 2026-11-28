package com.novainc.agt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import com.novainc.agt.features.FeatureAction
import com.novainc.agt.features.FeatureNode
import com.novainc.agt.features.FeatureRequires
import com.novainc.agt.features.NavTarget
import com.novainc.agt.features.ScreenStateHolder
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
    onDeployed: (String) -> Unit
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
            val spec = runtime.featureHost.current
            val s = spec?.activeShell?.screens?.get(screenId)
            screen = s
            activeSpec = spec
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
                val initials = s.nodes.filterIsInstance<FeatureNode.Field>()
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
                runtime.featureHost.current
            }
            withContext(Dispatchers.Main) {
                running = false
                showOutcome(outcome)
            }
        }
    }

    fun onButtonTap(s: ShellScreenModel, action: FeatureAction) {
        val executor = runtime.featureExecutor
        val owner = ownerOf(s)
        val prepared = executor.prepare(owner, owner.version, action, fieldValues)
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
            onDeployed = onDeployed
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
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

        for (node in s.nodes) {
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
                        onTap = { onButtonTap(s, node.action) }
                    )
                    Spacer(Modifier.height(10.dp))
                }
                is FeatureNode.Embed -> {
                    Box(Modifier.fillMaxWidth().height(480.dp)) {
                        EmbedBlock(
                            target = node.target,
                            onOpenConsole = onOpenConsole,
                            onOpenDeployment = onOpenDeployment,
                            onOpenFeature = onOpenFeature,
                            onOpenDeploy = onOpenDeploy,
                            onSettings = onSettings,
                            onNewDeployment = onNewDeployment,
                            onDeployed = onDeployed
                        )
                    }
                    Spacer(Modifier.height(10.dp))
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

/** A native app surface placed as a block inside a spec screen. */
@Composable
private fun EmbedBlock(
    target: String,
    onOpenConsole: () -> Unit,
    onOpenDeployment: (String) -> Unit,
    onOpenFeature: (String) -> Unit,
    onOpenDeploy: () -> Unit,
    onSettings: () -> Unit,
    onNewDeployment: () -> Unit,
    onDeployed: (String) -> Unit
) {
    when (target) {
        "home" -> HomeScreen(
            onOpenConsole = onOpenConsole,
            onSettings = onSettings,
            onOpenDeploy = onOpenDeploy,
            onOpenFeature = onOpenFeature
        )
        "deployments" -> DeploymentsScreen(
            onOpenDetail = onOpenDeployment,
            onNew = onNewDeployment
        )
        "console" -> ConsoleScreen()
        "agent" -> AgentScreen(
            onOpenConsole = onOpenConsole,
            onSettings = onSettings
        )
        "templates" -> TemplatesScreen(onDeployed = onDeployed)
        else -> Unit
    }
}
