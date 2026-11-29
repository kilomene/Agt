package com.novainc.agt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.core.Deployment
import com.novainc.agt.core.ProcessRecord
import com.novainc.agt.features.DeployMenu
import com.novainc.agt.features.OrderLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** The native Deploy list's order key in the shared order store. */
private const val DEPLOY_ORDER_KEY = "native:deployments"

/**
 * Deployments, as designed: everything the host runs, each one
 * supervised, reachable, and one tap from control. Cards carry the
 * real port, subdomain, restart count and uptime from the process
 * records, and refresh every five seconds.
 */
@Composable
fun DeploymentsScreen(
    onOpenDetail: (String) -> Unit,
    onNew: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val runtime = remember { AgtRuntime.get(context) }
    var deployments by remember { mutableStateOf<List<Deployment>>(emptyList()) }
    var processes by remember { mutableStateOf<List<ProcessRecord>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    // Grammar generation 2, section 8 of the contract: the
    // long-press menu and the display order come from the active
    // spec's deployMenu when one is published; without one the
    // list behaves exactly as it always has.
    var deployMenu by remember { mutableStateOf<DeployMenu?>(null) }
    var storedOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    var menuFor by remember { mutableStateOf<Deployment?>(null) }
    var confirmDelete by remember { mutableStateOf<Deployment?>(null) }
    var menuMessage by remember { mutableStateOf<String?>(null) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragY by remember { mutableStateOf(0f) }
    val cardHeights = remember { mutableStateMapOf<String, Int>() }

    // P2.6: disk reads on the IO dispatcher, 5 second cadence.
    LaunchedEffect(Unit) {
        while (true) {
            val io = withContext(Dispatchers.IO) {
                Pair(runtime.store.loadDeployments(), runtime.store.loadProcesses())
            }
            // Soft-deleted deployments leave this list at once;
            // they live in Settings until restored or purged.
            deployments = io.first.filter { it.deletedAt == null }
            processes = io.second
            deployMenu = runtime.featureHost.current?.gen2?.deployMenu
            storedOrder = withContext(Dispatchers.IO) {
                runtime.orderStore.order(DEPLOY_ORDER_KEY)
            }
            nowMs = System.currentTimeMillis()
            delay(5000)
        }
    }

    val filtered = deployments.filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true)
    }
    val shown = if (deployMenu == null) {
        filtered
    } else {
        val byId = filtered.associateBy { it.id }
        OrderLogic.applied(storedOrder, filtered.map { it.id })
            .mapNotNull { byId[it] }
    }

    fun persistOrder(next: List<String>) {
        storedOrder = next
        scope.launch(Dispatchers.IO) {
            runtime.orderStore.setOrder(DEPLOY_ORDER_KEY, next)
        }
    }

    fun move(d: Deployment, direction: Int) {
        val ids = shown.map { it.id }
        val next = OrderLogic.moved(storedOrder, ids, d.id, direction)
        if (next != storedOrder) persistOrder(next)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 24.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Deployments", color = AgtColors.TextPrimary, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text(
                    "${deployments.size} total · supervised by AGT",
                    color = AgtColors.TextDim, fontSize = 13.sp
                )
            }
            CircleIconButton(
                IconKind.Search,
                onClick = { searching = !searching; if (!searching) query = "" },
                tint = if (searching) AgtColors.Gold else AgtColors.TextDim,
                borderColor = if (searching) AgtColors.Gold else AgtColors.Stroke
            )
        }
        if (searching) {
            Spacer(Modifier.height(12.dp))
            AgtField(query, { query = it }, "SEARCH", placeholder = "Search deployments")
        }
        Spacer(Modifier.height(16.dp))

        // The spec-driven long-press menu (grammar generation 2):
        // exactly the items the published deployMenu lists, in
        // its order. Delete asks first, here, before anything is
        // touched.
        val menuTarget = menuFor
        val menu = deployMenu
        if (menuTarget != null && menu != null) {
            AgtCard {
                Text(
                    menuTarget.name.uppercase(),
                    color = AgtColors.Gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                for (item in menu.items) {
                    val label = when (item) {
                        "open" -> "Open"
                        "delete" -> "Delete"
                        "moveUp" -> "Move up"
                        "moveDown" -> "Move down"
                        "start" -> "Start"
                        "stop" -> "Stop"
                        "restart" -> "Restart"
                        "snapshot" -> "Snapshot"
                        else -> item
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                menuFor = null
                                when (item) {
                                    "open" -> onOpenDetail(menuTarget.id)
                                    "delete" -> confirmDelete = menuTarget
                                    "moveUp" -> move(menuTarget, -1)
                                    "moveDown" -> move(menuTarget, 1)
                                    "start" -> runtime.supervisor.start(menuTarget)
                                    "stop" -> runtime.supervisor.stop(menuTarget.id)
                                    "restart" -> runtime.supervisor.restart(menuTarget)
                                    "snapshot" -> scope.launch(Dispatchers.IO) {
                                        try {
                                            runtime.deployEngine.snapshot(menuTarget)
                                            menuMessage = "Snapshot saved for ${menuTarget.name}"
                                        } catch (e: Exception) {
                                            menuMessage = "Snapshot failed for ${menuTarget.name}"
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 12.dp)
                    ) {
                        Text(
                            label,
                            color = if (item == "delete") AgtColors.Danger else AgtColors.TextPrimary,
                            fontSize = 15.sp
                        )
                    }
                }
                GhostButton("Close", onClick = { menuFor = null })
            }
            Spacer(Modifier.height(14.dp))
        }

        confirmDelete?.let { target ->
            AgtCard {
                Text(
                    "DELETE ${target.name.uppercase()}?",
                    color = AgtColors.Danger,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "It stops now and leaves the Deploy list. Its files stay on the phone and it can be restored from Settings within 7 days; after that it is removed for good.",
                    color = AgtColors.TextPrimary, fontSize = 14.sp
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)) {
                    GoldIconButton(
                        IconKind.Check, "Delete",
                        onClick = {
                            confirmDelete = null
                            scope.launch(Dispatchers.IO) {
                                runtime.deployEngine.softDelete(target.id, 7)
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    GhostButton(
                        "Cancel",
                        onClick = { confirmDelete = null },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        menuMessage?.let { m ->
            Text(m, color = AgtColors.Emerald, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            if (deployments.isEmpty()) {
                EmptyState(
                    "Nothing hosted yet. Deploy a template, a git repo, or a bundle, and it runs here in the background."
                )
            } else if (shown.isEmpty()) {
                EmptyState("No deployment matches that search.")
            }
            for (d in shown) {
                DeploymentCard(
                    deployment = d.copy(status = runtime.supervisor.displayStatus(d)),
                    process = processes.firstOrNull { it.deploymentId == d.id },
                    healthy = runtime.supervisor.healthy(d),
                    nowMs = nowMs,
                    onOpen = { onOpenDetail(d.id) },
                    onStart = { runtime.supervisor.start(d) },
                    onStop = { runtime.supervisor.stop(d.id) },
                    onRestart = { runtime.supervisor.restart(d) },
                    onLongPress = if (deployMenu != null) {
                        { menuFor = d; confirmDelete = null }
                    } else null,
                    dragOffsetY = if (draggingId == d.id) dragY else 0f,
                    onSized = { cardHeights[d.id] = it },
                    dragHandle = if (deployMenu?.dragReorder == true) {
                        Modifier.pointerInput(d.id) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { draggingId = d.id; dragY = 0f },
                                onDragEnd = {
                                    val ids = shown.map { it.id }
                                    val from = ids.indexOf(d.id)
                                    val h = (cardHeights[d.id] ?: 0).takeIf { it > 0 } ?: 1
                                    val shift = (dragY / h).roundToInt()
                                    val to = (from + shift).coerceIn(0, ids.size - 1)
                                    if (from >= 0 && to != from) {
                                        persistOrder(OrderLogic.dragged(storedOrder, ids, from, to))
                                    }
                                    draggingId = null
                                    dragY = 0f
                                },
                                onDragCancel = { draggingId = null; dragY = 0f }
                            ) { _, dragAmount -> dragY += dragAmount.y }
                        }
                    } else Modifier
                )
                Spacer(Modifier.height(10.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        GoldIconButton(
            IconKind.Plus, "New Deployment",
            onClick = onNew,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun DeploymentCard(
    deployment: Deployment,
    process: ProcessRecord?,
    healthy: Boolean,
    nowMs: Long,
    onOpen: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    dragOffsetY: Float = 0f,
    onSized: (Int) -> Unit = {},
    dragHandle: Modifier = Modifier
) {
    val running = deployment.status == "running"
    // Under the supervisor's hand: restart and stop apply, not start.
    val active = running || deployment.status == "starting" ||
        deployment.status == "crash-looping"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .offset { IntOffset(0, dragOffsetY.roundToInt()) }
            .onSizeChanged { onSized(it.height) }
            .clip(RoundedCornerShape(18.dp))
            .background(AgtColors.Surface)
            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(18.dp))
            .then(
                if (onLongPress != null) {
                    Modifier.combinedClickable(onClick = onOpen, onLongClick = onLongPress)
                } else {
                    Modifier.clickable(onClick = onOpen)
                }
            )
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(AgtColors.SurfaceHigh)
                    .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
                    .then(dragHandle),
                contentAlignment = Alignment.Center
            ) {
                LineIcon(deploymentIcon(deployment), AgtColors.Gold, Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(deployment.name, color = AgtColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "${runtimeLabel(deployment)} · ${sourceLabel(deployment)}",
                    color = AgtColors.TextDim, fontSize = 12.5.sp
                )
            }
            TintedPill(
                when {
                    deployment.status == "crash-looping" -> "CRASH-LOOPING"
                    running && healthy -> "RUNNING"
                    running -> "STARTING"
                    deployment.status == "starting" -> "STARTING"
                    else -> "STOPPED"
                },
                when {
                    running && healthy -> AgtColors.Emerald
                    running -> AgtColors.Amber
                    deployment.status == "starting" -> AgtColors.Amber
                    else -> AgtColors.Danger
                },
                pulsing = running && healthy
            )
        }
        Spacer(Modifier.height(12.dp))
        Row {
            if (deployment.port > 0) {
                Text("port", color = AgtColors.TextDim, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(8.dp))
                Text("${deployment.port}", color = AgtColors.TextPrimary, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(16.dp))
            }
            Text(
                subdomainOf(deployment),
                color = AgtColors.TextPrimary, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace
            )
        }
        Spacer(Modifier.height(4.dp))
        Row {
            Text("restarts", color = AgtColors.TextDim, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.width(8.dp))
            Text("${process?.restarts ?: 0}", color = AgtColors.TextPrimary, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
            if (deployment.batteryGuard) {
                Spacer(Modifier.width(16.dp))
                Text("battery guard on", color = AgtColors.TextDim, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    running && process != null -> "up ${formatUptimeShort(nowMs - process.startedAt)}"
                    deployment.status == "crash-looping" -> "crash-looping"
                    deployment.status == "starting" -> "starting"
                    else -> "stopped"
                },
                color = AgtColors.TextDim, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.weight(1f))
            if (active) {
                RoundAction(IconKind.Refresh, AgtColors.TextPrimary) { onRestart() }
                Spacer(Modifier.width(10.dp))
                RoundStop { onStop() }
            } else {
                RoundAction(IconKind.Play, AgtColors.Emerald) { onStart() }
            }
        }
    }
}

@Composable
private fun RoundAction(icon: IconKind, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(AgtColors.SurfaceHigh)
            .border(1.dp, AgtColors.Stroke, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        LineIcon(icon, tint, Modifier.size(18.dp))
    }
}

@Composable
private fun RoundStop(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(AgtColors.SurfaceHigh)
            .border(1.dp, AgtColors.Stroke, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(11.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(AgtColors.TextPrimary)
        )
    }
}
