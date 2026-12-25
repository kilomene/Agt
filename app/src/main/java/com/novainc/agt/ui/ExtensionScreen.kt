package com.novainc.agt.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.features.FeatureGrammar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The compiled Extension surface. The published spec carries the
 * full Extension screen as data, and that screen wins whenever a
 * spec is active. This native surface is what the Extension tab
 * opens before any spec is active, so a fresh node shows the
 * exact five tabs with a real Extension behind the fifth one from
 * the first second, never a Templates tab and never a dead end.
 * It mirrors the spec screen's server status card with live local
 * values and carries the family pairing door, which belongs to
 * the Extension section.
 */
@Composable
fun ExtensionScreen() {
    val context = LocalContext.current
    val runtime = remember { AgtRuntime.get(context) }
    var pairing by remember { mutableStateOf(false) }
    if (pairing) {
        MeshPairingScreen(onBack = { pairing = false })
        return
    }
    val spec by runtime.featureHost.currentFlow.collectAsState()
    var device by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var jobs by remember { mutableStateOf(0) }
    var addons by remember { mutableStateOf(0) }
    VisibleLaunchedEffect(Unit) {
        while (true) {
            val snap = withContext(Dispatchers.IO) {
                val deployments = runtime.store.loadDeployments()
                    .filter { it.deletedAt == null }
                listOf(
                    runtime.deviceId(),
                    deployments.count {
                        runtime.supervisor.displayStatus(it) == "running"
                    }.toString(),
                    deployments.size.toString(),
                    runtime.store.loadJobs().size.toString(),
                    runtime.addons.list().size.toString()
                )
            }
            device = snap[0]
            running = snap[1].toInt()
            total = snap[2].toInt()
            jobs = snap[3].toInt()
            addons = snap[4].toInt()
            delay(5000)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AgtColors.MatteBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 20.dp)
    ) {
        Text(
            "Extension",
            color = AgtColors.TextPrimary,
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(16.dp))
        AgtCard {
            SectionTitle("SERVER STATUS")
            Spacer(Modifier.height(10.dp))
            StatusRow("Device", device.ifEmpty { "starting" })
            StatusRow("Deployments running", running.toString())
            StatusRow("Deployments total", total.toString())
            StatusRow("Jobs recorded", jobs.toString())
            StatusRow("Addons installed", addons.toString())
            StatusRow(
                "Spec version",
                when {
                    spec == null -> "bundled shell"
                    spec!!.deviceId == FeatureGrammar.BOOTSTRAP_DEVICE_ID ->
                        spec!!.specVersion.toString() + " (bundled)"
                    else -> spec!!.specVersion.toString()
                }
            )
        }
        Spacer(Modifier.height(18.dp))
        SectionTitle("FLEET")
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(AgtColors.Surface)
                .border(1.dp, AgtColors.Stroke, RoundedCornerShape(16.dp))
                .clickable { pairing = true }
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LineIcon(IconKind.Squares, AgtColors.Gold, Modifier.size(21.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "Join fleet",
                    color = AgtColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Mother phone adds a phone. Fleet phone joins for its own tunnel and address",
                    color = AgtColors.TextDim,
                    fontSize = 12.sp
                )
            }
            LineIcon(
                IconKind.ChevronRight, AgtColors.TextDim, Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(AgtColors.Surface)
                .border(1.dp, AgtColors.Stroke, RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Text(
                "The full Extension sections arrive with the signed " +
                    "spec for this device. This node already runs " +
                    "the bundled signed shell, and the first spec " +
                    "published for it replaces the bundle on its own.",
                color = AgtColors.TextDim,
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = AgtColors.TextDim,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f)
        )
        Text(
            value,
            color = AgtColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
    }
}
