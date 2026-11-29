package com.novainc.agt.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.widget.VideoView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.Image
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.google.zxing.qrcode.QRCodeWriter
import com.novainc.agt.addons.AddonManifest
import com.novainc.agt.core.AgtRuntime
import com.novainc.agt.core.Deployment
import com.novainc.agt.features.ActionModifiers
import com.novainc.agt.features.AvatarGroup
import com.novainc.agt.features.Badge
import com.novainc.agt.features.Banner
import com.novainc.agt.features.CalendarNode
import com.novainc.agt.features.Caption
import com.novainc.agt.features.CardNode
import com.novainc.agt.features.Carousel
import com.novainc.agt.features.ChartNode
import com.novainc.agt.features.ChipRow
import com.novainc.agt.features.Collapsible
import com.novainc.agt.features.ColumnNode
import com.novainc.agt.features.Conditional
import com.novainc.agt.features.CopyText
import com.novainc.agt.features.DataEnv
import com.novainc.agt.features.EmptyStateNode
import com.novainc.agt.features.ErrorStateNode
import com.novainc.agt.features.ExportButton
import com.novainc.agt.features.FileBrowser
import com.novainc.agt.features.FlowNode
import com.novainc.agt.features.FormNode
import com.novainc.agt.features.Gen2Value
import com.novainc.agt.features.GridNode
import com.novainc.agt.features.Heading
import com.novainc.agt.features.IconLabel
import com.novainc.agt.features.ImageNode
import com.novainc.agt.features.LabeledDivider
import com.novainc.agt.features.LinkText
import com.novainc.agt.features.ListNode
import com.novainc.agt.features.LogView
import com.novainc.agt.features.MediaPlayer as MediaPlayerNode
import com.novainc.agt.features.MonoText
import com.novainc.agt.features.Progress
import com.novainc.agt.features.QrCode
import com.novainc.agt.features.Quote
import com.novainc.agt.features.RowNode
import com.novainc.agt.features.ScreenTabs
import com.novainc.agt.features.ScreenshotView
import com.novainc.agt.features.SensitiveValue
import com.novainc.agt.features.SimpleList
import com.novainc.agt.features.Skeleton
import com.novainc.agt.features.SpacerNode
import com.novainc.agt.features.StatusDot
import com.novainc.agt.features.StickyFooter
import com.novainc.agt.features.TableNode
import com.novainc.agt.features.TimelineNode
import com.novainc.agt.features.UseNode
import com.novainc.agt.features.EvalScope
import com.novainc.agt.features.ExprEval
import com.novainc.agt.features.FeatureAction
import com.novainc.agt.features.FeatureNode
import com.novainc.agt.features.FormRules
import com.novainc.agt.features.OrderLogic
import com.novainc.agt.features.Query
import com.novainc.agt.features.QueryEngine
import com.novainc.agt.features.QueryResult
import com.novainc.agt.features.ValidatedFeature
import com.novainc.agt.features.ValidatedSpec
import com.novainc.agt.features.ValueResolve
import com.novainc.agt.features.ValueSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Grammar generation 2 renderer. Renders every node the gen2
 * grammar admits, for feature tabs and shell screens alike. All
 * actions flow through [RenderEnv.runAction] into the screen's
 * prepare, confirm and execute pipeline; nothing here executes
 * anything directly except purely local display effects (copying
 * visible text, sharing a CSV of visible rows, playing a media
 * file the spec points at).
 *
 * Data nodes read through the injected [DataEnv] on the IO
 * dispatcher, keyed by the screen's refresh tick and field state,
 * so a filter bound to a field re-queries as the field changes.
 */

/** Screen-level gen2 UI state shared between the node tree and
 * the screen's outcome handler: open dialog and menu, the item
 * menu raised by a list long-press, a text file viewer, and the
 * refresh tick outcomes can bump. */
class Gen2UiState {
    var openDialogId by mutableStateOf<String?>(null)
    var openMenuId by mutableStateOf<String?>(null)
    var itemMenu by mutableStateOf<ItemMenuState?>(null)
    var fileViewer by mutableStateOf<Pair<String, String>?>(null)
    var refreshTick by mutableStateOf(0)

    /** The current full display id order per list key, published
     * by rendered lists so the screen's MoveInList outcome can
     * move an item inside the complete order, not just inside
     * the persisted fragment of it. */
    val listDisplayIds = mutableMapOf<String, List<String>>()

    class ItemMenuState(
        val title: String?,
        val items: List<com.novainc.agt.features.MenuItemDef>,
        val itemValues: Map<String, String>
    )
}

/** Everything the renderer needs from its host screen. */
class RenderEnv(
    val runtime: AgtRuntime,
    val owner: ValidatedFeature,
    val spec: ValidatedSpec?,
    val fields: Map<String, String>,
    val onField: (String, String) -> Unit,
    val data: DataEnv,
    val deployments: List<Deployment>,
    val addons: List<AddonManifest.Installed>,
    val ui: Gen2UiState,
    val tick: Int,
    val item: Map<String, Any?>? = null,
    val activeForm: String? = null,
    val formAttempted: Set<String> = emptySet(),
    val runAction: (FeatureAction, ActionModifiers, Map<String, String>) -> Unit,
    val embed: @Composable (String) -> Unit,
    /** Grammar generation 4: the params the screen was opened
     * with. Every scope the renderer builds carries them, so
     * param.<name> resolves in bindings, filters, expressions
     * and text templates. */
    val params: Map<String, String> = emptyMap()
) {
    val scope: EvalScope get() = EvalScope(fields, item, params)

    fun withItem(newItem: Map<String, Any?>?): RenderEnv = RenderEnv(
        runtime, owner, spec, fields, onField, data, deployments, addons,
        ui, tick, newItem, activeForm, formAttempted, runAction, embed, params
    )

    fun withForm(formId: String?, attempted: Set<String>): RenderEnv = RenderEnv(
        runtime, owner, spec, fields, onField, data, deployments, addons,
        ui, tick, item, formId, attempted, runAction, embed, params
    )

    /** The item context as the flat string map actions consume. */
    fun itemValues(): Map<String, String> =
        item?.mapValues { ExprEval.asText(it.value) } ?: emptyMap()

    fun textOf(value: com.novainc.agt.features.Gen2Value?): String =
        if (value == null) "" else ValueResolve.resolveText(value, scope, data)
}

/**
 * The screen body for a node list: sticky footers are lifted out
 * of the scroll area and pinned under it; dialogs, menus, the
 * item menu and the file viewer overlay the whole body.
 */
@Composable
fun SpecScreenBody(nodes: List<FeatureNode>, env: RenderEnv) {
    val footers = nodes.filterIsInstance<StickyFooter>()
    val body = nodes - footers.toSet()
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            SpecNodes(body, env)
        }
        for (footer in footers) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(AgtColors.Surface)
                    .border(1.dp, AgtColors.Stroke)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Column { SpecNodes(footer.children, env) }
            }
        }
    }
    Gen2Overlays(env)
}

/** Dialogs, menus and viewers for the active spec, if any. */
@Composable
internal fun Gen2Overlays(env: RenderEnv) {
    val gen2 = env.spec?.gen2
    // Dialog: a bottom sheet card with the dialog's own nodes.
    env.ui.openDialogId?.let { dialogId ->
        val dialog = gen2?.dialogs?.get(dialogId)
        OverlayScrim(onDismiss = { env.ui.openDialogId = null }) {
            Column {
                dialog?.title?.let {
                    Text(it, color = AgtColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                }
                if (dialog != null) {
                    SpecNodes(dialog.nodes, env)
                } else {
                    Text("This dialog is no longer available.", color = AgtColors.TextDim, fontSize = 13.sp)
                }
            }
        }
    }
    // Menu: a sheet of tappable rows.
    env.ui.openMenuId?.let { menuId ->
        val menu = gen2?.menus?.get(menuId)
        OverlayScrim(onDismiss = { env.ui.openMenuId = null }) {
            Column {
                if (menu != null) {
                    for (item in menu.items) MenuRow(item.label, item.destructive) {
                        env.ui.openMenuId = null
                        env.runAction(item.action, item.modifiers, env.itemValues())
                    }
                } else {
                    Text("This menu is no longer available.", color = AgtColors.TextDim, fontSize = 13.sp)
                }
            }
        }
    }
    // Item menu raised by a list long-press.
    env.ui.itemMenu?.let { state ->
        OverlayScrim(onDismiss = { env.ui.itemMenu = null }) {
            Column {
                state.title?.let {
                    Text(it, color = AgtColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                }
                for (item in state.items) MenuRow(item.label, item.destructive) {
                    env.ui.itemMenu = null
                    env.runAction(item.action, item.modifiers, state.itemValues)
                }
            }
        }
    }
    // Text file viewer from the file browser.
    env.ui.fileViewer?.let { (title, text) ->
        OverlayScrim(onDismiss = { env.ui.fileViewer = null }) {
            Column {
                Text(title, color = AgtColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(text, color = AgtColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun OverlayScrim(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xB3000000))
            .clickable { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(AgtColors.Surface)
                .border(1.dp, AgtColors.Stroke, RoundedCornerShape(16.dp))
                .clickable { }
                .padding(16.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun MenuRow(label: String, danger: Boolean, onTap: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onTap() }
            .padding(horizontal = 10.dp, vertical = 12.dp)
    ) {
        Text(
            label,
            color = if (danger) AgtColors.Danger else AgtColors.TextPrimary,
            fontSize = 15.sp
        )
    }
}

/** The node dispatcher: every node type in the grammar. */
@Composable
fun SpecNodes(nodes: List<FeatureNode>, env: RenderEnv) {
    for (node in nodes) {
        when (node) {
            // Generation 1 nodes.
            is FeatureNode.Section -> {
                Spacer(Modifier.height(10.dp))
                SectionTitle(node.title.uppercase())
                Spacer(Modifier.height(8.dp))
            }
            is FeatureNode.Text -> {
                Text(node.text, color = AgtColors.TextPrimary, fontSize = 14.sp)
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
                StatusRow(node.binding, env.deployments, env.addons)
                Spacer(Modifier.height(10.dp))
            }
            is FeatureNode.KeyValue -> {
                Gen2KeyValueRow(node, env)
                Spacer(Modifier.height(10.dp))
            }
            is FeatureNode.Field -> {
                Gen2Field(node, env)
                Spacer(Modifier.height(12.dp))
            }
            is FeatureNode.Button -> {
                ButtonRow(
                    node = node,
                    enabled = true,
                    description = (node.action as? FeatureAction.CapabilityInvoke)
                        ?.let { env.runtime.featureExecutor.capabilityDescription(it.capabilityId) },
                    specIcons = env.spec?.icons ?: emptyMap(),
                    onTap = { env.runAction(node.action, node.modifiers, env.itemValues()) }
                )
                Spacer(Modifier.height(10.dp))
            }
            is FeatureNode.Embed -> {
                Box(Modifier.fillMaxWidth().height(480.dp)) { env.embed(node.target) }
                Spacer(Modifier.height(10.dp))
            }
            // Generation 2 nodes: everything else in the sealed
            // grammar is a gen2 node class.
            else -> Gen2NodeContent(node, env)
        }
    }
}

/** KeyValue across every value source, gen2 bindings included. */
@Composable
private fun Gen2KeyValueRow(node: FeatureNode.KeyValue, env: RenderEnv) {
    val gen2Text = (node.value as? ValueSource.Gen2)
        ?.let { ValueResolve.resolveText(it.value, env.scope, env.data) }
    KeyValueRow(node, env.fields, env.deployments, env.addons, gen2Text)
}


/** Every generation 2 node class. */
@Composable
private fun Gen2NodeContent(node: FeatureNode, env: RenderEnv) {
    when (node) {
        // Display
        is Heading -> {
            val size = when (node.level) { 1 -> 20.sp; 2 -> 17.sp; else -> 15.sp }
            Text(env.textOf(node.text), color = AgtColors.TextPrimary, fontSize = size, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
        }
        is Caption -> {
            Text(env.textOf(node.text), color = AgtColors.TextDim, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
        }
        is MonoText -> {
            Text(env.textOf(node.text), color = AgtColors.TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(10.dp))
        }
        is Quote -> {
            Row {
                Box(Modifier.width(3.dp).height(34.dp).background(AgtColors.Gold))
                Spacer(Modifier.width(10.dp))
                Text(env.textOf(node.text), color = AgtColors.TextDim, fontSize = 14.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        is LinkText -> {
            Text(
                env.textOf(node.text),
                color = AgtColors.GoldSoft,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable { env.runAction(node.action, node.modifiers, env.itemValues()) }
            )
            Spacer(Modifier.height(10.dp))
        }
        is CopyText -> {
            val context = LocalContext.current
            var copied by remember { mutableStateOf(false) }
            val text = env.textOf(node.text)
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("AGT", text))
                        copied = true
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text, color = AgtColors.TextPrimary, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(8.dp))
                Text(if (copied) "Copied" else "Copy", color = AgtColors.Gold, fontSize = 12.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        is SimpleList -> {
            Column {
                node.items.forEachIndexed { i, item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        when (node.kind) {
                            "numberList" -> Text("${i + 1}.", color = AgtColors.Gold, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            "checkList" -> LineIcon(IconKind.Check, AgtColors.Emerald, Modifier.size(16.dp))
                            else -> Text("•", color = AgtColors.Gold, fontSize = 14.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(env.textOf(item), color = AgtColors.TextPrimary, fontSize = 14.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        is StatusDot -> {
            val value = env.textOf(node.value)
            val color = statusColorOf(value)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(8.dp))
                Text(node.label ?: value, color = AgtColors.TextPrimary, fontSize = 14.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        is LabeledDivider -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).height(1.dp).background(AgtColors.Stroke))
                Spacer(Modifier.width(10.dp))
                Text(node.label.uppercase(), color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f).height(1.dp).background(AgtColors.Stroke))
            }
            Spacer(Modifier.height(10.dp))
        }
        is SpacerNode -> {
            Spacer(Modifier.height(when (node.size) { "small" -> 6.dp; "large" -> 28.dp; else -> 14.dp }))
        }
        is IconLabel -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AgtIcon(
                    node.icon, AgtColors.Gold, Modifier.size(18.dp),
                    env.spec?.icons ?: emptyMap()
                )
                Spacer(Modifier.width(8.dp))
                Text(env.textOf(node.text), color = AgtColors.TextPrimary, fontSize = 14.sp)
            }
            Spacer(Modifier.height(10.dp))
        }
        is AvatarGroup -> {
            Row {
                node.values.take(8).forEachIndexed { i, v ->
                    val name = env.textOf(v)
                    val initials = name.split(" ").filter { it.isNotEmpty() }
                        .take(2).joinToString("") { it.first().uppercase() }
                    Box(
                        Modifier
                            .offset { IntOffset(if (i == 0) 0 else -8 * i, 0) }
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(AgtColors.SurfaceHigh)
                            .border(1.dp, AgtColors.Stroke, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(initials.ifEmpty { "?" }, color = AgtColors.GoldSoft, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        is ImageNode -> {
            Gen2Image(node, env)
            Spacer(Modifier.height(10.dp))
        }
        is Badge -> {
            TintedPill(env.textOf(node.text), toneColor(node.tone))
            Spacer(Modifier.height(10.dp))
        }
        is ChipRow -> {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (chip in node.chips) {
                    val action = chip.action
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(AgtColors.SurfaceHigh)
                            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(20.dp))
                            .then(if (action != null) Modifier.clickable {
                                env.runAction(action, chip.modifiers, env.itemValues())
                            } else Modifier)
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(env.textOf(chip.text), color = AgtColors.TextPrimary, fontSize = 13.sp)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        is Progress -> {
            Gen2Progress(node, env)
            Spacer(Modifier.height(10.dp))
        }
        is Banner -> {
            val color = when (node.kind) {
                "warning" -> AgtColors.Amber
                "danger" -> AgtColors.Danger
                else -> AgtColors.Gold
            }
            AgtCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(3.dp).height(30.dp).background(color))
                    Spacer(Modifier.width(10.dp))
                    Text(env.textOf(node.text), color = AgtColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    val action = node.action
                    if (action != null) {
                        Text(
                            "Open",
                            color = AgtColors.Gold,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { env.runAction(action, node.modifiers, env.itemValues()) }
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        is Skeleton -> {
            Column {
                repeat(3) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(AgtColors.SurfaceHigh)
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        is EmptyStateNode -> {
            EmptyState(env.textOf(node.text))
            Spacer(Modifier.height(10.dp))
        }
        is ErrorStateNode -> {
            Column {
                Text(env.textOf(node.text), color = AgtColors.Danger, fontSize = 14.sp)
                val action = node.action
                if (action != null) {
                    Spacer(Modifier.height(8.dp))
                    GhostButton("Retry", onClick = { env.runAction(action, node.modifiers, env.itemValues()) })
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        // Layout
        is RowNode -> {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (child in node.children) {
                    Box(Modifier.weight(1f)) { SpecNodes(listOf(child), env) }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        is ColumnNode -> {
            Column { SpecNodes(node.children, env) }
        }
        is GridNode -> {
            Column {
                for (chunk in node.children.chunked(node.columns.coerceAtLeast(1))) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (child in chunk) {
                            Box(Modifier.weight(1f)) { SpecNodes(listOf(child), env) }
                        }
                        repeat(node.columns - chunk.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        is CardNode -> {
            AgtCard { SpecNodes(node.children, env) }
            Spacer(Modifier.height(10.dp))
        }
        is Collapsible -> {
            var open by remember(node.title) { mutableStateOf(node.startsOpen) }
            Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { open = !open }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(node.title, color = AgtColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    LineIcon(if (open) IconKind.ChevronUp else IconKind.ChevronDown, AgtColors.TextDim, Modifier.size(18.dp))
                }
                if (open) SpecNodes(node.children, env)
            }
            Spacer(Modifier.height(6.dp))
        }
        is ScreenTabs -> {
            var selected by remember { mutableStateOf(0) }
            Column {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    node.tabs.forEachIndexed { i, tab ->
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(if (i == selected) AgtColors.Gold else AgtColors.SurfaceHigh)
                                .clickable { selected = i }
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                tab.label,
                                color = if (i == selected) AgtColors.MatteBlack else AgtColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                node.tabs.getOrNull(selected)?.let { SpecNodes(it.children, env) }
            }
        }
        is Carousel -> {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                for (page in node.pages) {
                    Box(Modifier.width(280.dp)) { SpecNodes(page, env) }
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        is StickyFooter -> {
            // A footer nested below the top level renders inline
            // as a surface block; top-level footers are pinned by
            // SpecScreenBody and never reach here.
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(AgtColors.Surface)
                    .border(1.dp, AgtColors.Stroke)
                    .padding(12.dp)
            ) {
                Column { SpecNodes(node.children, env) }
            }
            Spacer(Modifier.height(10.dp))
        }
        is Conditional -> {
            if (ExprEval.evalBool(node.whenExpr, env.scope)) {
                SpecNodes(node.children, env)
            }
        }
        // Data nodes and structure nodes live below.
        is ListNode -> Gen2List(node, env)
        is TableNode -> Gen2Table(node, env)
        is ChartNode -> Gen2Chart(node, env)
        is LogView -> Gen2LogView(node, env)
        is TimelineNode -> Gen2Timeline(node, env)
        is CalendarNode -> Gen2Calendar(node, env)
        is FileBrowser -> Gen2FileBrowser(node, env)
        is ExportButton -> Gen2ExportButton(node, env)
        is SensitiveValue -> Gen2SensitiveValue(node, env)
        is QrCode -> Gen2QrCode(node, env)
        is MediaPlayerNode -> Gen2MediaPlayer(node, env)
        is ScreenshotView -> Gen2Screenshot(node, env)
        is com.novainc.agt.features.TerminalNode -> {
            // Grammar generation 4: the live shell console
            // component, placed like any other node. Among other
            // nodes it takes a fixed-height block, the way the
            // embed it replaces did; as a screen's only node the
            // shell screen renders it full-size instead.
            Box(Modifier.fillMaxWidth().height(480.dp)) { TerminalConsole() }
            Spacer(Modifier.height(10.dp))
        }
        is FormNode -> Gen2Form(node, env)
        is FlowNode -> Gen2Flow(node, env)
        is UseNode -> Unit // expanded by the validator; never rendered
        else -> Unit
    }
}

private fun statusColorOf(value: String): Color {
    val v = value.lowercase()
    return when {
        v.contains("run") || v.contains("online") || v.contains("ok") ||
            v.contains("connected") || v.contains("live") -> AgtColors.Emerald
        v.contains("error") || v.contains("fail") || v.contains("stop") ||
            v.contains("down") || v.contains("dead") -> AgtColors.Danger
        v.contains("warn") || v.contains("pending") || v.contains("wait") -> AgtColors.Amber
        else -> AgtColors.TextDim
    }
}

private fun toneColor(tone: String): Color = when (tone) {
    "gold" -> AgtColors.Gold
    "emerald" -> AgtColors.Emerald
    "amber" -> AgtColors.Amber
    "danger" -> AgtColors.Danger
    else -> AgtColors.TextDim
}

/** An image from a data source path or an allowlisted remote
 * host. Anything else renders a placeholder: a spec can only
 * show images the phone already holds or hosts the publisher
 * named in the spec's imageHosts. */
@Composable
private fun Gen2Image(node: ImageNode, env: RenderEnv) {
    val context = LocalContext.current
    val raw = env.textOf(node.value).trim()
    var bitmap by remember(raw) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember(raw) { mutableStateOf(false) }
    LaunchedEffect(raw) {
        if (raw.isEmpty()) { failed = true; return@LaunchedEffect }
        val loaded = withContext(Dispatchers.IO) {
            try {
                when {
                    raw.startsWith("https://") || raw.startsWith("http://") -> {
                        val host = android.net.Uri.parse(raw).host?.lowercase() ?: ""
                        val allowed = env.spec?.gen2?.imageHosts?.any {
                            host == it.lowercase() || host.endsWith("." + it.lowercase())
                        } == true
                        if (!allowed) null
                        else {
                            val conn = java.net.URL(raw).openConnection() as java.net.HttpURLConnection
                            conn.connectTimeout = 8000
                            conn.readTimeout = 8000
                            conn.inputStream.use { BitmapFactory.decodeStream(it) }
                        }
                    }
                    else -> {
                        val f = File(raw)
                        val root = context.filesDir.canonicalPath
                        if (f.canonicalPath.startsWith(root) && f.isFile) {
                            BitmapFactory.decodeFile(f.absolutePath)
                        } else null
                    }
                }
            } catch (e: Exception) { null }
        }
        if (loaded != null) bitmap = loaded else failed = true
    }
    val height = (node.heightDp ?: 180).dp
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(12.dp))
        )
    } else {
        Box(
            Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(12.dp))
                .background(AgtColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Text(if (failed) "Image unavailable" else "Loading image", color = AgtColors.TextDim, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Gen2Progress(node: Progress, env: RenderEnv) {
    val value = ValueResolve.resolveDouble(node.value, env.scope, env.data) ?: node.min
    val range = (node.max - node.min).takeIf { it > 0 } ?: 1.0
    val fraction = ((value - node.min) / range).toFloat().coerceIn(0f, 1f)
    val color = when {
        fraction >= 0.9f -> AgtColors.Danger
        fraction >= 0.7f -> AgtColors.Amber
        else -> AgtColors.Emerald
    }
    when (node.kind) {
        "progressRing" -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(56.dp)) {
                        drawArc(AgtColors.Stroke, -90f, 360f, false, style = Stroke(width = 6f))
                        drawArc(color, -90f, 360f * fraction, false, style = Stroke(width = 6f))
                    }
                    Text("${(fraction * 100).roundToInt()}%", color = AgtColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                node.label?.let {
                    Spacer(Modifier.width(12.dp))
                    Text(it, color = AgtColors.TextDim, fontSize = 13.sp)
                }
            }
        }
        else -> {
            Column {
                node.label?.let {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(it, color = AgtColors.TextDim, fontSize = 12.sp)
                        Text(ExprEval.asText(value), color = AgtColors.TextPrimary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(AgtColors.SurfaceHigh)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(fraction)
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(color)
                    )
                }
            }
        }
    }
}


/** The OS credential prompt (biometric, PIN or pattern) that
 * an action carrying the auth modifier must pass before it
 * executes. The executor never sees the result; the UI owns the
 * Activity and simply does not run the prepared action when the
 * prompt fails or is unavailable. Fails closed below API 30,
 * where the combined biometric-or-credential prompt does not
 * exist in the framework API. */
fun authenticateWithDevice(
    context: Context,
    onSuccess: () -> Unit,
    onError: (String) -> Unit
) {
    if (android.os.Build.VERSION.SDK_INT < 30) {
        onError("Device unlock is not available on this phone.")
        return
    }
    try {
        val builder = android.hardware.biometrics.BiometricPrompt.Builder(context)
            .setTitle("Confirm it's you")
            .setSubtitle("Unlock to run this action")
            .setAllowedAuthenticators(
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        val prompt = builder.build()
        prompt.authenticate(
            android.os.CancellationSignal(),
            context.mainExecutor,
            object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(
                    result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult
                ) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(errString.toString())
                }
            }
        )
    } catch (e: Exception) {
        onError("Device unlock is not available on this phone.")
    }
}

// ---- Fields, forms, flows ----

/** A styled text input mirroring AgtField, with the keyboard and
 * transformation options generation 2 field kinds need. */
@Composable
private fun AgtTextInput(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    placeholder: String = "",
    singleLine: Boolean = true,
    monospace: Boolean = false,
    password: Boolean = false,
    numeric: Boolean = false
) {
    Column {
        Text(label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.size(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = singleLine,
            textStyle = TextStyle(
                color = AgtColors.TextPrimary,
                fontSize = 15.sp,
                fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(AgtColors.Gold),
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = if (numeric) androidx.compose.ui.text.input.KeyboardType.Number
                else androidx.compose.ui.text.input.KeyboardType.Text
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(AgtColors.SurfaceHigh)
                .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { inner ->
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(placeholder, color = AgtColors.TextDim, fontSize = 15.sp)
                }
                inner()
            }
        )
    }
}

private fun formatNumber(d: Double): String =
    if (d == d.roundToInt().toDouble() && kotlin.math.abs(d) < 1e15) d.roundToInt().toString()
    else d.toString()

/** Every field kind in the grammar (FeatureGrammar.GEN2_FIELD_KINDS
 * plus the generation 1 kinds). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Gen2Field(node: FeatureNode.Field, env: RenderEnv) {
    val value = env.fields[node.id] ?: ""
    val set: (String) -> Unit = { env.onField(node.id, it) }
    val extras = node.extras
    val options = extras?.options ?: emptyList()
    Column {
        when (node.kind) {
            "multiline" -> AgtField(value, set, node.label, singleLine = false, placeholder = node.initial ?: "")
            "number" -> AgtTextInput(value, { v -> set(v.filter { c -> c.isDigit() || c == '.' || c == '-' }) }, node.label, node.initial ?: "", numeric = true)
            "password" -> AgtTextInput(value, set, node.label, "", password = true)
            "otp" -> AgtTextInput(value, { v -> set(v.filter { it.isDigit() }.take(8)) }, node.label, "000000", monospace = true, numeric = true)
            "toggle" -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(node.label, color = AgtColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Switch(
                        checked = value == "true",
                        onCheckedChange = { set(if (it) "true" else "false") },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AgtColors.MatteBlack,
                            checkedTrackColor = AgtColors.Gold,
                            uncheckedThumbColor = AgtColors.TextDim,
                            uncheckedTrackColor = AgtColors.SurfaceHigh
                        )
                    )
                }
            }
            "checkbox", "multiSelect" -> {
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                if (options.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = value == "true",
                            onCheckedChange = { set(if (it) "true" else "false") },
                            colors = CheckboxDefaults.colors(checkedColor = AgtColors.Gold, uncheckedColor = AgtColors.TextDim)
                        )
                        Text(node.label, color = AgtColors.TextPrimary, fontSize = 14.sp)
                    }
                } else {
                    val selected = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    for (opt in options) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = opt in selected,
                                onCheckedChange = { checked ->
                                    val next = if (checked) selected + opt else selected - opt
                                    set(options.filter { it in next }.joinToString(","))
                                },
                                colors = CheckboxDefaults.colors(checkedColor = AgtColors.Gold, uncheckedColor = AgtColors.TextDim)
                            )
                            Text(opt, color = AgtColors.TextPrimary, fontSize = 14.sp)
                        }
                    }
                }
            }
            "radio" -> {
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                for (opt in options) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = value == opt,
                            onClick = { set(opt) },
                            colors = RadioButtonDefaults.colors(selectedColor = AgtColors.Gold, unselectedColor = AgtColors.TextDim)
                        )
                        Text(opt, color = AgtColors.TextPrimary, fontSize = 14.sp)
                    }
                }
            }
            "select" -> {
                var open by remember { mutableStateOf(false) }
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AgtColors.SurfaceHigh)
                        .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
                        .clickable { open = true }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(value.ifEmpty { "Choose" }, color = if (value.isEmpty()) AgtColors.TextDim else AgtColors.TextPrimary, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        LineIcon(IconKind.ChevronDown, AgtColors.TextDim, Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        for (opt in options) {
                            DropdownMenuItem(
                                text = { Text(opt) },
                                onClick = { set(opt); open = false }
                            )
                        }
                    }
                }
            }
            "slider" -> {
                val min = extras?.min ?: 0.0
                val max = extras?.max ?: 100.0
                val step = extras?.step ?: 0.0
                val current = value.toDoubleOrNull() ?: min
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Slider(
                        value = current.toFloat(),
                        onValueChange = { set(formatNumber(it.toDouble())) },
                        valueRange = min.toFloat()..max.toFloat(),
                        steps = if (step > 0) (((max - min) / step).toInt() - 1).coerceAtLeast(0) else 0,
                        colors = SliderDefaults.colors(thumbColor = AgtColors.Gold, activeTrackColor = AgtColors.Gold, inactiveTrackColor = AgtColors.SurfaceHigh),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(formatNumber(current), color = AgtColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            "stepper" -> {
                val min = extras?.min ?: 0.0
                val max = extras?.max ?: 999999.0
                val step = extras?.step ?: 1.0
                val current = value.toDoubleOrNull() ?: (node.initial?.toDoubleOrNull() ?: min)
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StepperButton("-") { set(formatNumber((current - step).coerceAtLeast(min))) }
                    Spacer(Modifier.width(14.dp))
                    Text(formatNumber(current), color = AgtColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.width(14.dp))
                    StepperButton("+") { set(formatNumber((current + step).coerceAtMost(max))) }
                }
            }
            "date" -> {
                var open by remember { mutableStateOf(false) }
                AgtTextInput(value, set, node.label, "yyyy-MM-dd", monospace = true)
                Text(
                    "Pick a date",
                    color = AgtColors.Gold,
                    fontSize = 12.sp,
                    modifier = Modifier.clickable { open = true }.padding(top = 6.dp)
                )
                if (open) {
                    val state = rememberDatePickerState(
                        initialSelectedDateMillis = parseDateMillis(value) ?: System.currentTimeMillis()
                    )
                    DatePickerDialog(
                        onDismissRequest = { open = false },
                        confirmButton = {
                            TextButton(onClick = {
                                state.selectedDateMillis?.let { ms ->
                                    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                                    fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
                                    set(fmt.format(Date(ms)))
                                }
                                open = false
                            }) { Text("OK", color = AgtColors.Gold) }
                        }
                    ) { DatePicker(state = state) }
                }
            }
            "time" -> {
                var open by remember { mutableStateOf(false) }
                AgtTextInput(value, set, node.label, "HH:mm", monospace = true)
                Text(
                    "Pick a time",
                    color = AgtColors.Gold,
                    fontSize = 12.sp,
                    modifier = Modifier.clickable { open = true }.padding(top = 6.dp)
                )
                if (open) {
                    val parts = value.split(":")
                    val state = rememberTimePickerState(
                        initialHour = parts.getOrNull(0)?.toIntOrNull() ?: 12,
                        initialMinute = parts.getOrNull(1)?.toIntOrNull() ?: 0,
                        is24Hour = true
                    )
                    DatePickerDialog(
                        onDismissRequest = { open = false },
                        confirmButton = {
                            TextButton(onClick = {
                                set("%02d:%02d".format(state.hour, state.minute))
                                open = false
                            }) { Text("OK", color = AgtColors.Gold) }
                        }
                    ) { TimePicker(state = state) }
                }
            }
            "chips" -> {
                var draft by remember(node.id) { mutableStateOf("") }
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                val chips = value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (chips.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (chip in chips) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(AgtColors.SurfaceHigh)
                                    .border(1.dp, AgtColors.Stroke, RoundedCornerShape(20.dp))
                                    .clickable { set((chips - chip).joinToString(",")) }
                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                            ) {
                                Text("$chip  ×", color = AgtColors.TextPrimary, fontSize = 13.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        AgtTextInput(draft, { draft = it }, "", "Add")
                    }
                    Spacer(Modifier.width(8.dp))
                    StepperButton("+") {
                        val t = draft.trim()
                        if (t.isNotEmpty() && t !in chips) set((chips + t).joinToString(","))
                        draft = ""
                    }
                }
            }
            "autocomplete" -> {
                AgtField(value, set, node.label, placeholder = node.initial ?: "")
                val source = extras?.source
                if (source != null && value.isNotEmpty()) {
                    val result = rememberQueryRows(Query(source = source), env)
                    val suggestions = result?.rows
                        ?.mapNotNull { row -> (row["name"] ?: row["title"] ?: row["id"])?.let { ExprEval.asText(it) } }
                        ?.filter { it.contains(value, ignoreCase = true) && !it.equals(value, ignoreCase = true) }
                        ?.take(6) ?: emptyList()
                    for (s in suggestions) {
                        Text(
                            s,
                            color = AgtColors.GoldSoft,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { set(s) }
                                .padding(vertical = 6.dp)
                        )
                    }
                }
            }
            "envRows" -> {
                // Grammar generation 4: a repeatable key/value
                // editor. The field value is the rows serialized
                // as one JSON object string; rows live in local
                // state while editing so a duplicate key (a form
                // error, flagged by FormRules) never collapses a
                // row mid-typing.
                var rows by remember(node.id) {
                    mutableStateOf(parseEnvRows(value))
                }
                LaunchedEffect(value) {
                    if (serializeEnvRows(rows) != value) {
                        rows = parseEnvRows(value)
                    }
                }
                fun write(next: List<Pair<String, String>>) {
                    rows = next
                    set(serializeEnvRows(next))
                }
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                rows.forEachIndexed { i, row ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            EnvCell(row.first, "KEY") { nk ->
                                write(rows.toMutableList().also {
                                    it[i] = nk to row.second
                                })
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f)) {
                            EnvCell(row.second, "value") { nv ->
                                write(rows.toMutableList().also {
                                    it[i] = row.first to nv
                                })
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        StepperButton("-") {
                            write(rows.filterIndexed { j, _ -> j != i })
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StepperButton("+") { write(rows + ("" to "")) }
                    Spacer(Modifier.width(8.dp))
                    Text("Add variable", color = AgtColors.TextDim, fontSize = 13.sp)
                }
            }
            "file" -> {
                // Grammar generation 4: the bundle picker. The
                // pick is a user gesture; the chosen file is
                // copied into app-private staging and the field
                // value becomes the staged path the create action
                // consumes. The spec never reads device storage.
                val context = LocalContext.current
                val pickerScope = androidx.compose.runtime.rememberCoroutineScope()
                val launcher = rememberLauncherForActivityResult(
                    ActivityResultContracts.GetContent()
                ) { uri ->
                    if (uri != null) {
                        pickerScope.launch(Dispatchers.IO) {
                            try {
                                val dir = java.io.File(
                                    context.filesDir, "features/staging"
                                ).apply { mkdirs() }
                                val staged = java.io.File(
                                    dir,
                                    "bundle-${System.currentTimeMillis()}.zip"
                                )
                                context.contentResolver.openInputStream(uri)
                                    ?.use { input ->
                                        staged.outputStream().use { out ->
                                            input.copyTo(out)
                                        }
                                    }
                                withContext(Dispatchers.Main) {
                                    set(staged.absolutePath)
                                }
                            } catch (e: Exception) {
                                // A failed copy leaves the field
                                // unset; the form says so at submit.
                            }
                        }
                    }
                }
                Text(node.label, color = AgtColors.TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AgtColors.SurfaceHigh)
                        .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
                        .clickable { launcher.launch("application/zip") }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LineIcon(IconKind.Upload, AgtColors.Gold, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(
                            if (value.isEmpty()) {
                                "Pick a bundle (.zip)"
                            } else {
                                java.io.File(value).name
                            },
                            color = if (value.isEmpty()) {
                                AgtColors.TextDim
                            } else {
                                AgtColors.TextPrimary
                            },
                            fontSize = 14.sp
                        )
                    }
                }
            }
            else -> AgtField(value, set, node.label, placeholder = node.initial ?: "")
        }
        // Live validation: shown once the enclosing form has been
        // submitted at least once (the executor re-checks at
        // execution time regardless).
        if (env.activeForm != null && env.activeForm in env.formAttempted) {
            val error = FormRules.validateField(node, value)
            if (error != null) {
                Spacer(Modifier.height(6.dp))
                Text(extras?.errorText ?: error, color = AgtColors.Danger, fontSize = 12.sp)
            }
        }
    }
}

/** One cell of the envRows editor: a borderless-feel input in
 * the field chrome, without the label line AgtTextInput draws. */
@Composable
private fun EnvCell(value: String, placeholder: String, onChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(
            color = AgtColors.TextPrimary,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace
        ),
        cursorBrush = androidx.compose.ui.graphics.SolidColor(AgtColors.Gold),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(AgtColors.SurfaceHigh)
            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 11.dp),
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text(placeholder, color = AgtColors.TextDim, fontSize = 14.sp)
            }
            inner()
        }
    )
}

/** The envRows field value as editable rows. A value that does
 * not parse as a JSON object of strings reads as no rows; the
 * form rules flag it at submit time. */
private fun parseEnvRows(raw: String): List<Pair<String, String>> {
    if (raw.isBlank()) return emptyList()
    return try {
        val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
        obj.entrySet().map { (k, v) ->
            k to if (v.isJsonPrimitive) v.asString else ""
        }
    } catch (e: Exception) {
        emptyList()
    }
}

/** Rows back to the field value: a JSON object string, built by
 * hand so duplicate keys survive serialization and FormRules
 * can flag them instead of an overwrite hiding them. */
private fun serializeEnvRows(rows: List<Pair<String, String>>): String =
    rows.joinToString(",", "{", "}") { (k, v) ->
        com.google.gson.JsonPrimitive(k).toString() + ":" +
            com.google.gson.JsonPrimitive(v).toString()
    }

@Composable
private fun StepperButton(label: String, onTap: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(AgtColors.SurfaceHigh)
            .border(1.dp, AgtColors.Stroke, CircleShape)
            .clickable { onTap() },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = AgtColors.Gold, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

private fun parseDateMillis(value: String): Long? = try {
    val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
    fmt.parse(value)?.time
} catch (e: Exception) { null }

/** A form: live-validated fields plus a submit that runs the
 * submit action wrapped in a FormSubmit, which the executor
 * gates on the same rules again at prepare and execution time. */
@Composable
private fun Gen2Form(node: FormNode, env: RenderEnv) {
    var attempted by remember(node.id) { mutableStateOf(false) }
    var firstError by remember(node.id) { mutableStateOf<String?>(null) }
    val formEnv = env.withForm(node.id, if (attempted) setOf(node.id) else emptySet())
    Column {
        SpecNodes(node.children, formEnv)
        val submit = node.submitAction
        if (submit != null) {
            Spacer(Modifier.height(6.dp))
            GoldIconButton(
                IconKind.Check,
                node.submitLabel ?: "Submit",
                onClick = {
                    attempted = true
                    val errors = FormRules.validate(node, env.fields)
                    if (errors.isEmpty()) {
                        firstError = null
                        env.runAction(
                            com.novainc.agt.features.FormSubmit(node.id, submit, node.submitModifiers),
                            node.submitModifiers,
                            emptyMap()
                        )
                    } else {
                        firstError = errors.values.first()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            firstError?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = AgtColors.Danger, fontSize = 12.sp)
            }
        }
    }
}

/** A multi-step flow: one step at a time, forward gated by the
 * step's expression, with a progress header. Flow state is
 * local to the screen, like a wizard's. */
@Composable
private fun Gen2Flow(node: FlowNode, env: RenderEnv) {
    var stepIndex by remember(node.id) { mutableStateOf(0) }
    var done by remember(node.id) { mutableStateOf(false) }
    val step = node.steps.getOrNull(stepIndex)
    Column {
        Text(
            "STEP ${stepIndex + 1} OF ${node.steps.size}",
            color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(AgtColors.SurfaceHigh)
        ) {
            Box(
                Modifier.fillMaxWidth(((stepIndex + 1).toFloat() / node.steps.size.coerceAtLeast(1)))
                    .height(6.dp).clip(RoundedCornerShape(3.dp)).background(AgtColors.Gold)
            )
        }
        Spacer(Modifier.height(12.dp))
        if (done) {
            EmptyState("Flow complete.")
        } else if (step != null) {
            Text(step.title, color = AgtColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            SpecNodes(step.children, env)
            Spacer(Modifier.height(10.dp))
            val canNext = step.nextWhen?.let { ExprEval.evalBool(it, env.scope) } ?: true
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (stepIndex > 0) {
                    GhostButton("Back", onClick = { stepIndex-- }, modifier = Modifier.weight(1f))
                }
                val last = stepIndex >= node.steps.size - 1
                GoldIconButton(
                    IconKind.Check,
                    if (last) "Finish" else "Next",
                    onClick = { if (last) done = true else stepIndex++ },
                    modifier = Modifier.weight(1f),
                    enabled = canNext
                )
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}


// ---- Data nodes ----

/** Runs a query through the data layer on the IO dispatcher.
 * Re-runs when the screen ticks, when an outcome bumps the
 * refresh tick, or when field state changes (a filter may be
 * bound to a field). Null while the first load is in flight. */
@Composable
fun rememberQueryRows(query: Query, env: RenderEnv): QueryResult? {
    var result by remember(query.toString(), env.owner.id) { mutableStateOf<QueryResult?>(null) }
    LaunchedEffect(query.toString(), env.tick, env.ui.refreshTick, env.fields) {
        val scope = env.scope
        val r = withContext(Dispatchers.IO) {
            try {
                QueryEngine.apply(env.data.rows(query), query, scope, env.data)
            } catch (e: Exception) {
                QueryResult(emptyList())
            }
        }
        result = r
    }
    return result
}

private fun rowText(row: Map<String, Any?>, field: String): String =
    ExprEval.asText(ExprEval.rowValue(row, field))

private fun rowDouble(row: Map<String, Any?>, field: String): Double? =
    ExprEval.asDouble(ExprEval.rowValue(row, field))

private fun fmtTime(v: Any?): String = when (v) {
    is Number -> SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(v.toLong()))
    is String -> v
    else -> ""
}

@Composable
private fun Gen2List(node: ListNode, env: RenderEnv) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val result = rememberQueryRows(node.query, env)
    var search by remember(node.listKey) { mutableStateOf("") }
    var storedOrder by remember(node.listKey) {
        mutableStateOf(env.runtime.orderStore.order(node.listKey))
    }
    LaunchedEffect(env.ui.refreshTick) {
        storedOrder = withContext(Dispatchers.IO) { env.runtime.orderStore.order(node.listKey) }
    }
    Column {
        if (node.searchable) {
            AgtTextInput(search, { search = it }, "Search")
            Spacer(Modifier.height(10.dp))
        }
        val res = result
        if (res == null) {
            Text("Loading", color = AgtColors.TextDim, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            return@Column
        }
        fun display(rows: List<Map<String, Any?>>): List<Map<String, Any?>> {
            val searched = if (search.isBlank()) rows else rows.filter { row ->
                row.values.any { ExprEval.asText(it).contains(search, ignoreCase = true) }
            }
            val ids = searched.map { ExprEval.asText(it["id"]) }
            val ordered = OrderLogic.applied(storedOrder, ids)
            val byId = searched.associateBy { ExprEval.asText(it["id"]) }
            return ordered.mapNotNull { byId[it] }
        }
        LaunchedEffect(res) {
            env.ui.listDisplayIds[node.listKey] =
                display(res.rows).map { ExprEval.asText(it["id"]) }
        }
        // Drag reorder: relocate inside the displayed rows, then
        // persist the full new order through OrderLogic (which
        // merges the stored order with the visible ids first).
        fun applyDrag(displayRows: List<Map<String, Any?>>, from: Int, to: Int) {
            val ids = displayRows.map { ExprEval.asText(it["id"]) }
            val next = OrderLogic.dragged(storedOrder, ids, from, to)
            if (next != storedOrder) {
                storedOrder = next
                scope.launch(Dispatchers.IO) {
                    env.runtime.orderStore.setOrder(node.listKey, next)
                }
            }
        }
        val groups = res.groups
        if (groups != null) {
            if (groups.all { it.second.isEmpty() }) {
                EmptyState(node.emptyText ?: "Nothing here yet.")
            }
            for ((key, rows) in groups) {
                SectionTitle(key.uppercase())
                Spacer(Modifier.height(8.dp))
                val groupRows = display(rows)
                groupRows.forEachIndexed { index, row ->
                    Gen2ListRow(node, env, row, index, groupRows.size) { from, to ->
                        applyDrag(groupRows, from, to)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        } else {
            val rows = display(res.rows)
            if (rows.isEmpty()) {
                EmptyState(node.emptyText ?: "Nothing here yet.")
            }
            rows.forEachIndexed { index, row ->
                Gen2ListRow(node, env, row, index, rows.size) { from, to ->
                    applyDrag(rows, from, to)
                }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun Gen2ListRow(
    node: ListNode,
    env: RenderEnv,
    row: Map<String, Any?>,
    index: Int,
    siblingCount: Int,
    onDragReorder: (fromIndex: Int, toIndex: Int) -> Unit
) {
    val density = LocalDensity.current
    var swipeX by remember(node.listKey, row["id"]) { mutableStateOf(0f) }
    var dragY by remember(node.listKey, row["id"]) { mutableStateOf(0f) }
    var rowHeightPx by remember(node.listKey, row["id"]) { mutableStateOf(0) }
    var dragging by remember(node.listKey, row["id"]) { mutableStateOf(false) }
    val itemEnv = env.withItem(row)
    val itemValues = itemEnv.itemValues()
    val swipeThreshold = with(density) { 110.dp.toPx() }
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                when {
                    swipeX < -8f -> AgtColors.Danger
                    swipeX > 8f -> AgtColors.Gold
                    else -> Color.Transparent
                }
            )
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .offset { IntOffset(swipeX.roundToInt(), if (dragging) dragY.roundToInt() else 0) }
                .background(AgtColors.MatteBlack)
                .onSizeChanged { rowHeightPx = it.height }
                .then(
                    if (node.swipeLeft != null || node.swipeRight != null) {
                        Modifier.pointerInput(node.listKey, row["id"]) {
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    when {
                                        swipeX < -swipeThreshold && node.swipeLeft != null ->
                                            env.runAction(node.swipeLeft, ActionModifiers.NONE, itemValues)
                                        swipeX > swipeThreshold && node.swipeRight != null ->
                                            env.runAction(node.swipeRight, ActionModifiers.NONE, itemValues)
                                    }
                                    swipeX = 0f
                                },
                                onDragCancel = { swipeX = 0f }
                            ) { _, dragAmount -> swipeX += dragAmount }
                        }
                    } else Modifier
                )
                .then(
                    if (node.dragReorder) {
                        Modifier.pointerInput(node.listKey, row["id"]) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { dragging = true; dragY = 0f },
                                onDragEnd = {
                                    dragging = false
                                    val h = rowHeightPx.takeIf { it > 0 } ?: 1
                                    val shift = (dragY / h).roundToInt()
                                    val to = (index + shift).coerceIn(0, siblingCount - 1)
                                    if (to != index) onDragReorder(index, to)
                                    dragY = 0f
                                },
                                onDragCancel = { dragging = false; dragY = 0f }
                            ) { _, dragAmount -> dragY += dragAmount.y }
                        }
                    } else Modifier
                )
                .then(
                    if (node.tapAction != null || node.menu != null) {
                        Modifier.combinedClickable(
                            onClick = {
                                node.tapAction?.let {
                                    env.runAction(it, node.tapModifiers, itemValues)
                                }
                            },
                            onLongClick = {
                                node.menu?.let { items ->
                                    env.ui.itemMenu = Gen2UiState.ItemMenuState(
                                        title = rowText(row, "name").ifEmpty { rowText(row, "id") },
                                        items = items,
                                        itemValues = itemValues
                                    )
                                }
                            }
                        )
                    } else Modifier
                )
                .padding(vertical = 2.dp)
        ) {
            Column { SpecNodes(node.itemTemplate, itemEnv) }
        }
    }
}

@Composable
private fun Gen2Table(node: TableNode, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    Column {
        Row(Modifier.fillMaxWidth()) {
            for (col in node.columns) {
                Text(
                    col.label.uppercase(),
                    color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        val rows = result?.rows ?: emptyList()
        if (result != null && rows.isEmpty()) {
            EmptyState("Nothing here yet.")
        }
        for (row in rows) {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                for (col in node.columns) {
                    Text(
                        rowText(row, col.field),
                        color = AgtColors.TextPrimary, fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(AgtColors.Stroke))
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2Chart(node: ChartNode, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    val rows = result?.rows ?: emptyList()
    val scalar = result?.scalar
    val pairs = rows.map { row ->
        (node.labelField?.let { rowText(row, it) } ?: "") to (rowDouble(row, node.valueField) ?: 0.0)
    }
    val palette = listOf(AgtColors.Gold, AgtColors.Emerald, AgtColors.Amber, AgtColors.GoldSoft, AgtColors.TextDim, AgtColors.Danger)
    Column {
        when (node.kind) {
            "bar" -> {
                val max = pairs.maxOfOrNull { it.second } ?: 0.0
                for ((label, v) in pairs) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, color = AgtColors.TextDim, fontSize = 12.sp, modifier = Modifier.width(90.dp))
                        Box(
                            Modifier.weight(1f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(AgtColors.SurfaceHigh)
                        ) {
                            val f = if (max > 0) (v / max).toFloat().coerceIn(0f, 1f) else 0f
                            Box(Modifier.fillMaxWidth(f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(AgtColors.Gold))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(formatNumber(v), color = AgtColors.TextPrimary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
            "line", "sparkline" -> {
                val values = pairs.map { it.second }
                val max = values.maxOrNull() ?: 0.0
                val min = values.minOrNull() ?: 0.0
                Canvas(Modifier.fillMaxWidth().height(if (node.kind == "line") 120.dp else 48.dp)) {
                    if (values.size >= 2) {
                        val range = (max - min).takeIf { it > 0 } ?: 1.0
                        val path = Path()
                        values.forEachIndexed { i, v ->
                            val x = size.width * i / (values.size - 1)
                            val y = size.height - ((v - min) / range).toFloat() * (size.height - 8f) - 4f
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(path, AgtColors.Gold, style = Stroke(width = 3f))
                    }
                }
                if (node.kind == "line") {
                    Spacer(Modifier.height(4.dp))
                    Text("min ${formatNumber(min)} · max ${formatNumber(max)}", color = AgtColors.TextDim, fontSize = 11.sp)
                }
            }
            "pie" -> {
                val total = pairs.sumOf { it.second }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(140.dp)) {
                        if (total > 0) {
                            var start = -90f
                            pairs.forEachIndexed { i, (_, v) ->
                                val sweep = (v / total).toFloat() * 360f
                                drawArc(palette[i % palette.size], start, sweep, true)
                                start += sweep
                            }
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column {
                        pairs.forEachIndexed { i, (label, v) ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(9.dp).clip(CircleShape).background(palette[i % palette.size]))
                                Spacer(Modifier.width(6.dp))
                                Text("$label ${formatNumber(v)}", color = AgtColors.TextPrimary, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            }
            "gauge" -> {
                val v = (scalar as? Number)?.toDouble() ?: pairs.firstOrNull()?.second ?: 0.0
                val max = node.dangerAbove ?: (pairs.maxOfOrNull { it.second } ?: 100.0)
                val fraction = if (max > 0) (v / max).toFloat().coerceIn(0f, 1f) else 0f
                val danger = node.dangerAbove != null && v >= node.dangerAbove
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(150.dp)) {
                        drawArc(AgtColors.Stroke, 180f, 180f, false, style = Stroke(width = 14f))
                        drawArc(if (danger) AgtColors.Danger else AgtColors.Gold, 180f, 180f * fraction, false, style = Stroke(width = 14f))
                    }
                    Text(formatNumber(v), color = AgtColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            }
            "heatmap" -> {
                val max = pairs.maxOfOrNull { it.second } ?: 0.0
                Column {
                    for (chunk in pairs.chunked(6)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for ((label, v) in chunk) {
                                val alpha = if (max > 0) (0.15f + 0.85f * (v / max).toFloat()).coerceIn(0f, 1f) else 0.15f
                                Box(
                                    Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(8.dp))
                                        .background(AgtColors.Gold.copy(alpha = alpha)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, color = AgtColors.MatteBlack, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            repeat(6 - chunk.size) { Spacer(Modifier.weight(1f)) }
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
            else -> Text("Unknown chart", color = AgtColors.TextDim, fontSize = 13.sp)
        }
        if (result != null && pairs.isEmpty() && node.kind != "gauge") {
            EmptyState("No data yet.")
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2LogView(node: LogView, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    val lines = result?.rows?.map { rowText(it, "text") } ?: emptyList()
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size, env.tick) { scroll.scrollTo(scroll.maxValue) }
    Box(
        Modifier
            .fillMaxWidth()
            .height(260.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(AgtColors.Surface)
            .border(1.dp, AgtColors.Stroke, RoundedCornerShape(12.dp))
            .verticalScroll(scroll)
            .padding(12.dp)
    ) {
        Text(
            if (lines.isEmpty()) "No log lines yet." else lines.joinToString("\n"),
            color = AgtColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace
        )
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2Timeline(node: TimelineNode, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    val rows = result?.rows ?: emptyList()
    Column {
        if (result != null && rows.isEmpty()) EmptyState("Nothing here yet.")
        rows.forEachIndexed { i, row ->
            Row {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(AgtColors.Gold))
                    if (i < rows.size - 1) Box(Modifier.width(1.dp).height(30.dp).background(AgtColors.Stroke))
                }
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        rowText(row, "title").ifEmpty { rowText(row, "text") }.ifEmpty { rowText(row, "name") },
                        color = AgtColors.TextPrimary, fontSize = 14.sp
                    )
                    val at = fmtTime(row["at"] ?: row["time"] ?: row["createdAt"])
                    if (at.isNotEmpty()) Text(at, color = AgtColors.TextDim, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun Gen2Calendar(node: CalendarNode, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    val rows = result?.rows ?: emptyList()
    var yearMonth by remember { mutableStateOf(Calendar.getInstance().let { it.get(Calendar.YEAR) to it.get(Calendar.MONTH) }) }
    val (year, month) = yearMonth
    val marked = remember(rows, node.dateField) {
        rows.mapNotNull { row ->
            val v = ExprEval.rowValue(row, node.dateField)
            val cal = Calendar.getInstance()
            when (v) {
                is Number -> { cal.timeInMillis = v.toLong(); cal }
                is String -> parseDateMillis(v)?.let { ms -> cal.timeInMillis = ms; cal }
                else -> null
            }
        }.filter { it.get(Calendar.YEAR) == year && it.get(Calendar.MONTH) == month }
            .map { it.get(Calendar.DAY_OF_MONTH) }.toSet()
    }
    val cal = Calendar.getInstance().apply { set(year, month, 1) }
    val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
    val firstDow = ((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7) // Monday = 0
    val monthName = SimpleDateFormat("MMMM yyyy", Locale.US).format(cal.time)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepperButton("<") {
                yearMonth = if (month == 0) (year - 1) to 11 else year to (month - 1)
            }
            Spacer(Modifier.weight(1f))
            Text(monthName, color = AgtColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            StepperButton(">") {
                yearMonth = if (month == 11) (year + 1) to 0 else year to (month + 1)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row {
            for (d in listOf("Mo", "Tu", "We", "Th", "Fr", "Sa", "Su")) {
                Text(d, color = AgtColors.TextDim, fontSize = 11.sp, modifier = Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(6.dp))
        val cells = (List(firstDow) { 0 } + (1..daysInMonth).toList())
        for (week in cells.chunked(7)) {
            Row {
                for (day in week) {
                    Box(Modifier.weight(1f).height(38.dp), contentAlignment = Alignment.Center) {
                        if (day > 0) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(day.toString(), color = AgtColors.TextPrimary, fontSize = 13.sp)
                                if (day in marked) {
                                    Box(Modifier.size(5.dp).clip(CircleShape).background(AgtColors.Gold))
                                }
                            }
                        }
                    }
                }
                repeat(7 - week.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2FileBrowser(node: FileBrowser, env: RenderEnv) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val result = rememberQueryRows(node.query, env)
    val rows = result?.rows ?: emptyList()
    Column {
        if (result != null && rows.isEmpty()) EmptyState("No files here.")
        for (row in rows) {
            val name = rowText(row, "name").ifEmpty { rowText(row, "path").substringAfterLast("/") }
            val path = rowText(row, "path")
            val isDir = row["dir"] == true || row["isDir"] == true || row["kind"] == "dir"
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !isDir) {
                        val root = node.query.root
                        if (root != null) {
                            env.ui.fileViewer = name to "Loading"
                            scope.launch {
                                val text = withContext(Dispatchers.IO) {
                                    try { env.data.fileText(root, path) } catch (e: Exception) { null }
                                }
                                if (env.ui.fileViewer?.first == name) {
                                    env.ui.fileViewer = name to (text ?: "This file cannot be shown as text.")
                                }
                            }
                        }
                    }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LineIcon(if (isDir) IconKind.Layers else IconKind.Grid, if (isDir) AgtColors.Gold else AgtColors.TextDim, Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, color = AgtColors.TextPrimary, fontSize = 14.sp)
                    if (path.isNotEmpty() && path != name) {
                        Text(path, color = AgtColors.TextDim, fontSize = 11.sp)
                    }
                }
                val size = row["size"]
                if (size is Number) Text(formatBytes(size.toLong()), color = AgtColors.TextDim, fontSize = 11.sp)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(AgtColors.Stroke))
        }
    }
    Spacer(Modifier.height(10.dp))
}

private fun formatBytes(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "${b / 1024} KB"
    else -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
}

@Composable
private fun Gen2ExportButton(node: ExportButton, env: RenderEnv) {
    val context = LocalContext.current
    val result = rememberQueryRows(node.query, env)
    GhostButton(node.label, onClick = {
        val rows = result?.rows ?: emptyList()
        if (rows.isEmpty()) return@GhostButton
        val cols = rows.take(200).flatMap { it.keys }.distinct()
        val csv = buildString {
            append(cols.joinToString(",") { csvCell(it) }).append("\n")
            for (row in rows) {
                append(cols.joinToString(",") { csvCell(ExprEval.asText(row[it])) }).append("\n")
            }
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_TEXT, csv)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(intent, node.label).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { }
    })
    Spacer(Modifier.height(10.dp))
}

private fun csvCell(s: String): String =
    if (s.contains(",") || s.contains("\"") || s.contains("\n")) "\"" + s.replace("\"", "\"\"") + "\"" else s

@Composable
private fun Gen2SensitiveValue(node: SensitiveValue, env: RenderEnv) {
    var revealed by remember(env.spec?.specVersion, node.label) { mutableStateOf(false) }
    val value = env.textOf(node.value)
    AgtCard {
        Text(node.label.uppercase(), color = AgtColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            if (revealed) value else "••••••••••",
            color = AgtColors.TextPrimary, fontSize = 14.sp, fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(10.dp))
        GhostButton(if (revealed) "Hide" else "Show", onClick = { revealed = !revealed })
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2QrCode(node: QrCode, env: RenderEnv) {
    val text = env.textOf(node.value)
    var bitmap by remember(text) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(text) {
        bitmap = withContext(Dispatchers.IO) {
            try {
                val matrix = QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
                val bmp = android.graphics.Bitmap.createBitmap(512, 512, android.graphics.Bitmap.Config.RGB_565)
                for (x in 0 until 512) for (y in 0 until 512) {
                    bmp.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                }
                bmp
            } catch (e: Exception) { null }
        }
    }
    val bmp = bitmap
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (bmp != null) {
            Image(bitmap = bmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(180.dp))
        } else {
            Text("QR unavailable", color = AgtColors.TextDim, fontSize = 12.sp)
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2MediaPlayer(node: MediaPlayerNode, env: RenderEnv) {
    val context = LocalContext.current
    val path = env.textOf(node.value).trim()
    val file = remember(path) {
        val f = File(path)
        try {
            if (f.canonicalPath.startsWith(context.filesDir.canonicalPath) && f.isFile) f else null
        } catch (e: Exception) { null }
    }
    if (file == null) {
        Text("Media unavailable", color = AgtColors.TextDim, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        return
    }
    if (node.kind == "video") {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoPath(file.absolutePath)
                    val controller = android.widget.MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                }
            },
            modifier = Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(12.dp))
        )
    } else {
        var playing by remember(file.absolutePath) { mutableStateOf(false) }
        val player = remember(file.absolutePath) {
            MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                setOnCompletionListener { playing = false }
            }
        }
        DisposableEffect(file.absolutePath) {
            onDispose { try { player.release() } catch (e: Exception) { } }
        }
        AgtCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                GoldIconButton(
                    if (playing) IconKind.Square else IconKind.Play,
                    if (playing) "Stop" else "Play",
                    onClick = {
                        if (playing) { player.pause(); player.seekTo(0); playing = false }
                        else { player.start(); playing = true }
                    },
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(12.dp))
                Text(file.name, color = AgtColors.TextDim, fontSize = 12.sp)
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Composable
private fun Gen2Screenshot(node: ScreenshotView, env: RenderEnv) {
    val result = rememberQueryRows(node.query, env)
    val row = result?.rows?.firstOrNull()
    var bitmap by remember(row?.get("path"), env.tick) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(row?.get("path"), env.tick) {
        val path = row?.let { rowText(it, "path") } ?: ""
        val root = node.query.root
        bitmap = withContext(Dispatchers.IO) {
            try {
                if (root != null && path.isNotEmpty()) {
                    env.data.fileBytes(root, path)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                } else null
            } catch (e: Exception) { null }
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(bitmap = bmp.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)))
    } else {
        Box(
            Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(12.dp)).background(AgtColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Text("No screenshot yet", color = AgtColors.TextDim, fontSize = 12.sp)
        }
    }
    Spacer(Modifier.height(10.dp))
}
