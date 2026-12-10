package com.novainc.agt.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke

/**
 * Hand drawn line icons, drawn with Canvas strokes in the AGT style.
 * No emoji, no stock glyph fonts.
 */
enum class IconKind {
    Bolt, Cloud, Database, Shield, Pulse, Battery, Storage, Memory, Clock, Console,
    Bell, Flame, Home, Layers, Squares, Lock, Refresh, Grid, Plus, Download,
    Cpu, Thermometer, Signal,
    Send, Chat, Robot, Globe, Gamepad, Coin, Gauge, Search, Key, Gear,
    ChevronLeft, ChevronRight, ChevronUp, ChevronDown, Check, Upload, Branch,
    Play, Server, Square, Close, Menu,
    Folder, File, FileText, FilePdf, Image, Code, Archive, Monitor, Phone
}

@Composable
fun LineIcon(kind: IconKind, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // The approved preview stroke: 1.8 units on a 24 unit grid,
        // with round caps and joins.
        val stroke = Stroke(
            width = w * 0.075f, cap = StrokeCap.Round, join = StrokeJoin.Round
        )
        when (kind) {
            IconKind.Bolt -> {
                val p = Path().apply {
                    moveTo(w * 0.55f, h * 0.05f)
                    lineTo(w * 0.25f, h * 0.55f)
                    lineTo(w * 0.47f, h * 0.55f)
                    lineTo(w * 0.42f, h * 0.95f)
                    lineTo(w * 0.78f, h * 0.42f)
                    lineTo(w * 0.55f, h * 0.42f)
                    close()
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Cloud -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.78f)
                    lineTo(w * 0.78f, h * 0.78f)
                    cubicTo(w * 0.95f, h * 0.78f, w * 0.95f, h * 0.5f, w * 0.78f, h * 0.48f)
                    cubicTo(w * 0.72f, h * 0.28f, w * 0.42f, h * 0.22f, w * 0.34f, h * 0.44f)
                    cubicTo(w * 0.16f, h * 0.46f, w * 0.08f, h * 0.78f, w * 0.22f, h * 0.78f)
                    close()
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Database -> {
                drawOval(
                    color = color,
                    topLeft = Offset(w * 0.15f, h * 0.1f),
                    size = Size(w * 0.7f, h * 0.22f),
                    style = stroke
                )
                drawLine(color, Offset(w * 0.15f, h * 0.21f), Offset(w * 0.15f, h * 0.79f), strokeWidth = w * 0.07f)
                drawLine(color, Offset(w * 0.85f, h * 0.21f), Offset(w * 0.85f, h * 0.79f), strokeWidth = w * 0.07f)
                val p = Path().apply {
                    moveTo(w * 0.15f, h * 0.79f)
                    cubicTo(w * 0.3f, h * 0.95f, w * 0.7f, h * 0.95f, w * 0.85f, h * 0.79f)
                }
                drawPath(p, color, style = stroke)
                val mid = Path().apply {
                    moveTo(w * 0.15f, h * 0.5f)
                    cubicTo(w * 0.3f, h * 0.66f, w * 0.7f, h * 0.66f, w * 0.85f, h * 0.5f)
                }
                drawPath(mid, color, style = stroke)
            }
            IconKind.Shield -> {
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.06f)
                    lineTo(w * 0.85f, h * 0.18f)
                    lineTo(w * 0.85f, h * 0.48f)
                    cubicTo(w * 0.85f, h * 0.75f, w * 0.68f, h * 0.88f, w * 0.5f, h * 0.95f)
                    cubicTo(w * 0.32f, h * 0.88f, w * 0.15f, h * 0.75f, w * 0.15f, h * 0.48f)
                    lineTo(w * 0.15f, h * 0.18f)
                    close()
                }
                drawPath(p, color, style = stroke)
                val check = Path().apply {
                    moveTo(w * 0.34f, h * 0.5f)
                    lineTo(w * 0.46f, h * 0.62f)
                    lineTo(w * 0.67f, h * 0.38f)
                }
                drawPath(check, color, style = stroke)
            }
            IconKind.Pulse -> {
                val p = Path().apply {
                    moveTo(w * 0.05f, h * 0.55f)
                    lineTo(w * 0.32f, h * 0.55f)
                    lineTo(w * 0.44f, h * 0.28f)
                    lineTo(w * 0.58f, h * 0.78f)
                    lineTo(w * 0.68f, h * 0.55f)
                    lineTo(w * 0.95f, h * 0.55f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Battery -> {
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.08f, h * 0.28f),
                    size = Size(w * 0.74f, h * 0.44f),
                    style = stroke
                )
                drawLine(color, Offset(w * 0.88f, h * 0.4f), Offset(w * 0.88f, h * 0.6f), strokeWidth = w * 0.09f)
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.15f, h * 0.35f),
                    size = Size(w * 0.4f, h * 0.3f)
                )
            }
            IconKind.Storage -> {
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.12f, h * 0.15f),
                    size = Size(w * 0.76f, h * 0.3f),
                    style = stroke
                )
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.12f, h * 0.55f),
                    size = Size(w * 0.76f, h * 0.3f),
                    style = stroke
                )
                drawCircle(color = color, center = Offset(w * 0.26f, h * 0.3f), radius = w * 0.045f)
                drawCircle(color = color, center = Offset(w * 0.26f, h * 0.7f), radius = w * 0.045f)
            }
            IconKind.Memory -> {
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.18f, h * 0.22f),
                    size = Size(w * 0.64f, h * 0.56f),
                    style = stroke
                )
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.36f, h * 0.4f),
                    size = Size(w * 0.28f, h * 0.2f),
                    style = stroke
                )
                for (i in 0..2) {
                    val x = w * (0.3f + i * 0.2f)
                    drawLine(color, Offset(x, h * 0.05f), Offset(x, h * 0.22f), strokeWidth = w * 0.06f)
                    drawLine(color, Offset(x, h * 0.78f), Offset(x, h * 0.95f), strokeWidth = w * 0.06f)
                }
            }
            IconKind.Clock -> {
                drawCircle(color = color, center = Offset(w / 2, h / 2), radius = w * 0.42f, style = stroke)
                drawLine(color, Offset(w / 2, h / 2), Offset(w / 2, h * 0.24f), strokeWidth = w * 0.07f)
                drawLine(color, Offset(w / 2, h / 2), Offset(w * 0.68f, h * 0.58f), strokeWidth = w * 0.07f)
            }
            IconKind.Console -> {
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.08f, h * 0.14f),
                    size = Size(w * 0.84f, h * 0.72f),
                    style = stroke
                )
                val p = Path().apply {
                    moveTo(w * 0.24f, h * 0.36f)
                    lineTo(w * 0.42f, h * 0.5f)
                    lineTo(w * 0.24f, h * 0.64f)
                }
                drawPath(p, color, style = stroke)
                drawLine(color, Offset(w * 0.52f, h * 0.66f), Offset(w * 0.76f, h * 0.66f), strokeWidth = w * 0.07f)
            }
            IconKind.Bell -> {
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.1f)
                    cubicTo(w * 0.68f, h * 0.1f, w * 0.76f, h * 0.26f, w * 0.76f, h * 0.44f)
                    lineTo(w * 0.76f, h * 0.62f)
                    lineTo(w * 0.84f, h * 0.76f)
                    lineTo(w * 0.16f, h * 0.76f)
                    lineTo(w * 0.24f, h * 0.62f)
                    lineTo(w * 0.24f, h * 0.44f)
                    cubicTo(w * 0.24f, h * 0.26f, w * 0.32f, h * 0.1f, w * 0.5f, h * 0.1f)
                    close()
                }
                drawPath(p, color, style = stroke)
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.86f), radius = w * 0.05f)
            }
            IconKind.Flame -> {
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.05f)
                    cubicTo(w * 0.62f, h * 0.24f, w * 0.8f, h * 0.38f, w * 0.8f, h * 0.6f)
                    cubicTo(w * 0.8f, h * 0.8f, w * 0.66f, h * 0.94f, w * 0.5f, h * 0.94f)
                    cubicTo(w * 0.34f, h * 0.94f, w * 0.2f, h * 0.8f, w * 0.2f, h * 0.6f)
                    cubicTo(w * 0.2f, h * 0.46f, w * 0.3f, h * 0.36f, w * 0.38f, h * 0.28f)
                    cubicTo(w * 0.4f, h * 0.42f, w * 0.44f, h * 0.5f, w * 0.5f, h * 0.54f)
                    cubicTo(w * 0.52f, h * 0.4f, w * 0.5f, h * 0.2f, w * 0.5f, h * 0.05f)
                    close()
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Home -> {
                val p = Path().apply {
                    moveTo(w * 0.12f, h * 0.48f)
                    lineTo(w * 0.5f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.48f)
                }
                drawPath(p, color, style = stroke)
                val body = Path().apply {
                    moveTo(w * 0.24f, h * 0.4f)
                    lineTo(w * 0.24f, h * 0.88f)
                    lineTo(w * 0.76f, h * 0.88f)
                    lineTo(w * 0.76f, h * 0.4f)
                }
                drawPath(body, color, style = stroke)
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.42f, h * 0.62f),
                    size = Size(w * 0.16f, h * 0.26f),
                    style = stroke
                )
            }
            IconKind.Layers -> {
                fun diamond(cy: Float) {
                    val p = Path().apply {
                        moveTo(w * 0.5f, cy - h * 0.13f)
                        lineTo(w * 0.88f, cy)
                        lineTo(w * 0.5f, cy + h * 0.13f)
                        lineTo(w * 0.12f, cy)
                        close()
                    }
                    drawPath(p, color, style = stroke)
                }
                diamond(h * 0.28f)
                diamond(h * 0.52f)
                diamond(h * 0.76f)
            }
            IconKind.Squares -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.34f, h * 0.1f),
                    size = Size(w * 0.56f, h * 0.56f),
                    cornerRadius = CornerRadius(w * 0.1f),
                    style = stroke
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.1f, h * 0.34f),
                    size = Size(w * 0.56f, h * 0.56f),
                    cornerRadius = CornerRadius(w * 0.1f),
                    style = stroke
                )
            }
            IconKind.Lock -> {
                val shackle = Path().apply {
                    moveTo(w * 0.3f, h * 0.44f)
                    lineTo(w * 0.3f, h * 0.32f)
                    cubicTo(w * 0.3f, h * 0.14f, w * 0.7f, h * 0.14f, w * 0.7f, h * 0.32f)
                    lineTo(w * 0.7f, h * 0.44f)
                }
                drawPath(shackle, color, style = stroke)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.18f, h * 0.44f),
                    size = Size(w * 0.64f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.08f),
                    style = stroke
                )
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.66f), radius = w * 0.05f)
            }
            IconKind.Refresh -> {
                val arc = Path().apply {
                    moveTo(w * 0.82f, h * 0.3f)
                    cubicTo(w * 0.72f, h * 0.14f, w * 0.4f, h * 0.08f, w * 0.24f, h * 0.26f)
                    cubicTo(w * 0.06f, h * 0.46f, w * 0.12f, h * 0.76f, w * 0.34f, h * 0.88f)
                    cubicTo(w * 0.56f, h * 1.0f, w * 0.86f, h * 0.9f, w * 0.93f, h * 0.66f)
                }
                drawPath(arc, color, style = stroke)
                val head = Path().apply {
                    moveTo(w * 0.6f, h * 0.3f)
                    lineTo(w * 0.84f, h * 0.3f)
                    lineTo(w * 0.82f, h * 0.54f)
                }
                drawPath(head, color, style = stroke)
            }
            IconKind.Grid -> {
                for (r in 0..1) {
                    for (c in 0..1) {
                        drawRoundRect(
                            color = color,
                            topLeft = Offset(w * (0.1f + c * 0.44f), h * (0.1f + r * 0.44f)),
                            size = Size(w * 0.36f, h * 0.36f),
                            cornerRadius = CornerRadius(w * 0.09f),
                            style = stroke
                        )
                    }
                }
            }
            IconKind.Plus -> {
                drawLine(color, Offset(w * 0.5f, h * 0.16f), Offset(w * 0.5f, h * 0.84f), strokeWidth = w * 0.08f)
                drawLine(color, Offset(w * 0.16f, h * 0.5f), Offset(w * 0.84f, h * 0.5f), strokeWidth = w * 0.08f)
            }
            IconKind.Download -> {
                drawLine(color, Offset(w * 0.5f, h * 0.1f), Offset(w * 0.5f, h * 0.62f), strokeWidth = w * 0.08f)
                val head = Path().apply {
                    moveTo(w * 0.28f, h * 0.42f)
                    lineTo(w * 0.5f, h * 0.66f)
                    lineTo(w * 0.72f, h * 0.42f)
                }
                drawPath(head, color, style = stroke)
                drawLine(color, Offset(w * 0.14f, h * 0.86f), Offset(w * 0.86f, h * 0.86f), strokeWidth = w * 0.08f)
            }
            IconKind.Cpu -> {
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.24f, h * 0.24f),
                    size = Size(w * 0.52f, h * 0.52f),
                    style = stroke
                )
                drawRect(
                    color = color,
                    topLeft = Offset(w * 0.4f, h * 0.4f),
                    size = Size(w * 0.2f, h * 0.2f),
                    style = stroke
                )
                for (i in 0..2) {
                    val t = w * (0.34f + i * 0.16f)
                    drawLine(color, Offset(t, h * 0.06f), Offset(t, h * 0.24f), strokeWidth = w * 0.06f)
                    drawLine(color, Offset(t, h * 0.76f), Offset(t, h * 0.94f), strokeWidth = w * 0.06f)
                    drawLine(color, Offset(w * 0.06f, t), Offset(w * 0.24f, t), strokeWidth = w * 0.06f)
                    drawLine(color, Offset(w * 0.76f, t), Offset(w * 0.94f, t), strokeWidth = w * 0.06f)
                }
            }
            IconKind.Thermometer -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.4f, h * 0.06f),
                    size = Size(w * 0.2f, h * 0.62f),
                    cornerRadius = CornerRadius(w * 0.1f),
                    style = stroke
                )
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.8f), radius = w * 0.17f, style = stroke)
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.8f), radius = w * 0.06f)
                drawLine(color, Offset(w * 0.66f, h * 0.2f), Offset(w * 0.78f, h * 0.2f), strokeWidth = w * 0.06f)
                drawLine(color, Offset(w * 0.66f, h * 0.36f), Offset(w * 0.78f, h * 0.36f), strokeWidth = w * 0.06f)
            }
            IconKind.Signal -> {
                val heights = listOf(0.22f, 0.42f, 0.62f, 0.84f)
                for (i in 0..3) {
                    val x = w * (0.1f + i * 0.22f)
                    drawLine(
                        color,
                        Offset(x, h * 0.9f),
                        Offset(x, h * (0.9f - heights[i])),
                        strokeWidth = w * 0.1f
                    )
                }
            }
            IconKind.Send -> {
                val p = Path().apply {
                    moveTo(w * 0.12f, h * 0.52f)
                    lineTo(w * 0.88f, h * 0.12f)
                    lineTo(w * 0.6f, h * 0.88f)
                    lineTo(w * 0.46f, h * 0.6f)
                    close()
                }
                drawPath(p, color, style = stroke)
                drawLine(color, Offset(w * 0.46f, h * 0.6f), Offset(w * 0.88f, h * 0.12f), strokeWidth = w * 0.07f)
            }
            IconKind.Chat -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.1f, h * 0.14f),
                    size = Size(w * 0.8f, h * 0.58f),
                    cornerRadius = CornerRadius(w * 0.12f),
                    style = stroke
                )
                val tail = Path().apply {
                    moveTo(w * 0.3f, h * 0.72f)
                    lineTo(w * 0.3f, h * 0.9f)
                    lineTo(w * 0.5f, h * 0.72f)
                }
                drawPath(tail, color, style = stroke)
                for (i in 0..2) {
                    drawCircle(color = color, center = Offset(w * (0.3f + i * 0.2f), h * 0.43f), radius = w * 0.045f)
                }
            }
            IconKind.Robot -> {
                drawLine(color, Offset(w * 0.5f, h * 0.2f), Offset(w * 0.5f, h * 0.08f), strokeWidth = w * 0.07f)
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.06f), radius = w * 0.04f)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.16f, h * 0.2f),
                    size = Size(w * 0.68f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.1f),
                    style = stroke
                )
                drawRect(color = color, topLeft = Offset(w * 0.05f, h * 0.38f), size = Size(w * 0.11f, h * 0.2f), style = stroke)
                drawRect(color = color, topLeft = Offset(w * 0.84f, h * 0.38f), size = Size(w * 0.11f, h * 0.2f), style = stroke)
                drawCircle(color = color, center = Offset(w * 0.36f, h * 0.44f), radius = w * 0.05f)
                drawCircle(color = color, center = Offset(w * 0.64f, h * 0.44f), radius = w * 0.05f)
                drawLine(color, Offset(w * 0.38f, h * 0.6f), Offset(w * 0.62f, h * 0.6f), strokeWidth = w * 0.07f)
                drawLine(color, Offset(w * 0.3f, h * 0.86f), Offset(w * 0.7f, h * 0.86f), strokeWidth = w * 0.07f)
            }
            IconKind.Globe -> {
                drawCircle(color = color, center = Offset(w / 2, h / 2), radius = w * 0.4f, style = stroke)
                val left = Path().apply {
                    moveTo(w * 0.5f, h * 0.1f)
                    cubicTo(w * 0.28f, h * 0.3f, w * 0.28f, h * 0.7f, w * 0.5f, h * 0.9f)
                }
                drawPath(left, color, style = stroke)
                val right = Path().apply {
                    moveTo(w * 0.5f, h * 0.1f)
                    cubicTo(w * 0.72f, h * 0.3f, w * 0.72f, h * 0.7f, w * 0.5f, h * 0.9f)
                }
                drawPath(right, color, style = stroke)
                drawLine(color, Offset(w * 0.12f, h * 0.5f), Offset(w * 0.88f, h * 0.5f), strokeWidth = w * 0.07f)
            }
            IconKind.Gamepad -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.06f, h * 0.28f),
                    size = Size(w * 0.88f, h * 0.46f),
                    cornerRadius = CornerRadius(w * 0.2f),
                    style = stroke
                )
                drawLine(color, Offset(w * 0.28f, h * 0.4f), Offset(w * 0.28f, h * 0.62f), strokeWidth = w * 0.07f)
                drawLine(color, Offset(w * 0.17f, h * 0.51f), Offset(w * 0.39f, h * 0.51f), strokeWidth = w * 0.07f)
                drawCircle(color = color, center = Offset(w * 0.68f, h * 0.44f), radius = w * 0.045f)
                drawCircle(color = color, center = Offset(w * 0.8f, h * 0.57f), radius = w * 0.045f)
            }
            IconKind.Coin -> {
                drawCircle(color = color, center = Offset(w / 2, h / 2), radius = w * 0.4f, style = stroke)
                drawCircle(color = color, center = Offset(w / 2, h / 2), radius = w * 0.25f, style = stroke)
                drawLine(color, Offset(w * 0.5f, h * 0.32f), Offset(w * 0.5f, h * 0.42f), strokeWidth = w * 0.06f)
                drawLine(color, Offset(w * 0.5f, h * 0.58f), Offset(w * 0.5f, h * 0.68f), strokeWidth = w * 0.06f)
            }
            IconKind.Gauge -> {
                val arc = Path().apply {
                    moveTo(w * 0.12f, h * 0.74f)
                    cubicTo(w * 0.16f, h * 0.32f, w * 0.84f, h * 0.32f, w * 0.88f, h * 0.74f)
                }
                drawPath(arc, color, style = stroke)
                drawLine(color, Offset(w * 0.5f, h * 0.7f), Offset(w * 0.68f, h * 0.44f), strokeWidth = w * 0.08f)
                drawCircle(color = color, center = Offset(w * 0.5f, h * 0.7f), radius = w * 0.05f)
                drawLine(color, Offset(w * 0.08f, h * 0.84f), Offset(w * 0.92f, h * 0.84f), strokeWidth = w * 0.07f)
            }
            IconKind.Search -> {
                drawCircle(color = color, center = Offset(w * 0.44f, h * 0.44f), radius = w * 0.28f, style = stroke)
                drawLine(color, Offset(w * 0.64f, h * 0.64f), Offset(w * 0.88f, h * 0.88f), strokeWidth = w * 0.09f)
            }
            IconKind.Key -> {
                drawCircle(color = color, center = Offset(w * 0.34f, h * 0.66f), radius = w * 0.2f, style = stroke)
                drawLine(color, Offset(w * 0.48f, h * 0.52f), Offset(w * 0.86f, h * 0.14f), strokeWidth = w * 0.08f)
                drawLine(color, Offset(w * 0.66f, h * 0.34f), Offset(w * 0.78f, h * 0.46f), strokeWidth = w * 0.08f)
                drawLine(color, Offset(w * 0.79f, h * 0.21f), Offset(w * 0.89f, h * 0.31f), strokeWidth = w * 0.08f)
            }
            IconKind.Gear -> {
                drawCircle(color = color, center = Offset(w / 2, h / 2), radius = w * 0.17f, style = stroke)
                for (i in 0..7) {
                    val a = i * kotlin.math.PI / 4.0
                    val c = kotlin.math.cos(a).toFloat()
                    val s = kotlin.math.sin(a).toFloat()
                    drawLine(
                        color,
                        Offset(w * (0.5f + 0.25f * c), h * (0.5f + 0.25f * s)),
                        Offset(w * (0.5f + 0.4f * c), h * (0.5f + 0.4f * s)),
                        strokeWidth = w * 0.08f
                    )
                }
            }
            IconKind.ChevronLeft -> {
                val p = Path().apply {
                    moveTo(w * 0.62f, h * 0.18f)
                    lineTo(w * 0.34f, h * 0.5f)
                    lineTo(w * 0.62f, h * 0.82f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.ChevronRight -> {
                val p = Path().apply {
                    moveTo(w * 0.38f, h * 0.18f)
                    lineTo(w * 0.66f, h * 0.5f)
                    lineTo(w * 0.38f, h * 0.82f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.ChevronUp -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.64f)
                    lineTo(w * 0.5f, h * 0.36f)
                    lineTo(w * 0.82f, h * 0.64f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.ChevronDown -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.36f)
                    lineTo(w * 0.5f, h * 0.64f)
                    lineTo(w * 0.82f, h * 0.36f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Check -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.54f)
                    lineTo(w * 0.4f, h * 0.78f)
                    lineTo(w * 0.86f, h * 0.24f)
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Upload -> {
                drawLine(color, Offset(w * 0.5f, h * 0.86f), Offset(w * 0.5f, h * 0.38f), strokeWidth = w * 0.08f)
                val head = Path().apply {
                    moveTo(w * 0.28f, h * 0.58f)
                    lineTo(w * 0.5f, h * 0.34f)
                    lineTo(w * 0.72f, h * 0.58f)
                }
                drawPath(head, color, style = stroke)
                drawLine(color, Offset(w * 0.14f, h * 0.9f), Offset(w * 0.86f, h * 0.9f), strokeWidth = w * 0.08f)
            }
            IconKind.Branch -> {
                drawCircle(color = color, center = Offset(w * 0.3f, h * 0.18f), radius = w * 0.09f, style = stroke)
                drawCircle(color = color, center = Offset(w * 0.3f, h * 0.82f), radius = w * 0.09f, style = stroke)
                drawCircle(color = color, center = Offset(w * 0.72f, h * 0.32f), radius = w * 0.09f, style = stroke)
                drawLine(color, Offset(w * 0.3f, h * 0.27f), Offset(w * 0.3f, h * 0.73f), strokeWidth = w * 0.07f)
                val curve = Path().apply {
                    moveTo(w * 0.3f, h * 0.52f)
                    cubicTo(w * 0.58f, h * 0.52f, w * 0.72f, h * 0.52f, w * 0.72f, h * 0.41f)
                }
                drawPath(curve, color, style = stroke)
            }
            IconKind.Play -> {
                val p = Path().apply {
                    moveTo(w * 0.34f, h * 0.22f)
                    lineTo(w * 0.34f, h * 0.78f)
                    lineTo(w * 0.76f, h * 0.5f)
                    close()
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.Close -> {
                drawLine(color, Offset(w * 0.22f, h * 0.22f), Offset(w * 0.78f, h * 0.78f), strokeWidth = w * 0.09f)
                drawLine(color, Offset(w * 0.78f, h * 0.22f), Offset(w * 0.22f, h * 0.78f), strokeWidth = w * 0.09f)
            }
            IconKind.Square -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.28f, h * 0.28f),
                    size = Size(w * 0.44f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.06f),
                    style = stroke
                )
            }
            IconKind.Menu -> {
                // Three hand drawn lines, the drawer button glyph
                // generation 3's shell frame uses.
                drawLine(color, Offset(w * 0.16f, h * 0.3f), Offset(w * 0.84f, h * 0.3f), strokeWidth = w * 0.08f)
                drawLine(color, Offset(w * 0.16f, h * 0.5f), Offset(w * 0.84f, h * 0.5f), strokeWidth = w * 0.08f)
                drawLine(color, Offset(w * 0.16f, h * 0.7f), Offset(w * 0.84f, h * 0.7f), strokeWidth = w * 0.08f)
            }
            IconKind.Server -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.12f, h * 0.12f),
                    size = Size(w * 0.76f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.07f),
                    style = stroke
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.12f, h * 0.56f),
                    size = Size(w * 0.76f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.07f),
                    style = stroke
                )
                drawCircle(color = color, center = Offset(w * 0.27f, h * 0.28f), radius = w * 0.04f)
                drawCircle(color = color, center = Offset(w * 0.27f, h * 0.72f), radius = w * 0.04f)
            }
            IconKind.Folder -> {
                val p = Path().apply {
                    moveTo(w * 0.146f, h * 0.292f)
                    cubicTo(w * 0.146f, h * 0.242f, w * 0.187f, h * 0.217f, w * 0.237f, h * 0.217f)
                    lineTo(w * 0.383f, h * 0.217f)
                    lineTo(w * 0.467f, h * 0.321f)
                    lineTo(w * 0.779f, h * 0.321f)
                    cubicTo(w * 0.829f, h * 0.321f, w * 0.854f, h * 0.354f, w * 0.854f, h * 0.396f)
                    lineTo(w * 0.854f, h * 0.721f)
                    cubicTo(w * 0.854f, h * 0.771f, w * 0.821f, h * 0.796f, w * 0.779f, h * 0.796f)
                    lineTo(w * 0.221f, h * 0.796f)
                    cubicTo(w * 0.171f, h * 0.796f, w * 0.146f, h * 0.771f, w * 0.146f, h * 0.721f)
                    close()
                }
                drawPath(p, color, style = stroke)
            }
            IconKind.File, IconKind.FileText, IconKind.FilePdf -> {
                val p = Path().apply {
                    moveTo(w * 0.271f, h * 0.158f)
                    lineTo(w * 0.575f, h * 0.158f)
                    lineTo(w * 0.783f, h * 0.367f)
                    lineTo(w * 0.783f, h * 0.779f)
                    cubicTo(w * 0.783f, h * 0.821f, w * 0.758f, h * 0.842f, w * 0.721f, h * 0.842f)
                    lineTo(w * 0.271f, h * 0.842f)
                    cubicTo(w * 0.229f, h * 0.842f, w * 0.208f, h * 0.821f, w * 0.208f, h * 0.779f)
                    lineTo(w * 0.208f, h * 0.221f)
                    cubicTo(w * 0.208f, h * 0.179f, w * 0.229f, h * 0.158f, w * 0.271f, h * 0.158f)
                    close()
                }
                drawPath(p, color, style = stroke)
                val fold = Path().apply {
                    moveTo(w * 0.575f, h * 0.158f)
                    lineTo(w * 0.575f, h * 0.367f)
                    lineTo(w * 0.783f, h * 0.367f)
                }
                drawPath(fold, color, style = stroke)
                if (kind == IconKind.FileText) {
                    drawLine(color, Offset(w * 0.346f, h * 0.542f), Offset(w * 0.654f, h * 0.542f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
                    drawLine(color, Offset(w * 0.346f, h * 0.675f), Offset(w * 0.563f, h * 0.675f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
                }
                if (kind == IconKind.FilePdf) {
                    drawCircle(color = color, center = Offset(w * 0.492f, h * 0.617f), radius = w * 0.113f, style = stroke)
                }
            }
            IconKind.Image -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.146f, h * 0.208f),
                    size = Size(w * 0.708f, h * 0.583f),
                    cornerRadius = CornerRadius(w * 0.083f),
                    style = stroke
                )
                drawCircle(color = color, center = Offset(w * 0.375f, h * 0.417f), radius = w * 0.067f, style = stroke)
                val hills = Path().apply {
                    moveTo(w * 0.167f, h * 0.729f)
                    lineTo(w * 0.417f, h * 0.521f)
                    lineTo(w * 0.563f, h * 0.646f)
                    lineTo(w * 0.688f, h * 0.542f)
                    lineTo(w * 0.833f, h * 0.667f)
                }
                drawPath(hills, color, style = stroke)
            }
            IconKind.Code -> {
                val left = Path().apply {
                    moveTo(w * 0.354f, h * 0.313f)
                    lineTo(w * 0.167f, h * 0.5f)
                    lineTo(w * 0.354f, h * 0.688f)
                }
                drawPath(left, color, style = stroke)
                val right = Path().apply {
                    moveTo(w * 0.646f, h * 0.313f)
                    lineTo(w * 0.833f, h * 0.5f)
                    lineTo(w * 0.646f, h * 0.688f)
                }
                drawPath(right, color, style = stroke)
            }
            IconKind.Archive -> {
                val box = Path().apply {
                    moveTo(w * 0.5f, h * 0.133f)
                    lineTo(w * 0.825f, h * 0.308f)
                    lineTo(w * 0.825f, h * 0.692f)
                    lineTo(w * 0.5f, h * 0.867f)
                    lineTo(w * 0.175f, h * 0.692f)
                    lineTo(w * 0.175f, h * 0.308f)
                    close()
                }
                drawPath(box, color, style = stroke)
                val lid = Path().apply {
                    moveTo(w * 0.175f, h * 0.308f)
                    lineTo(w * 0.5f, h * 0.483f)
                    lineTo(w * 0.825f, h * 0.308f)
                }
                drawPath(lid, color, style = stroke)
                drawLine(color, Offset(w * 0.5f, h * 0.483f), Offset(w * 0.5f, h * 0.867f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
            }
            IconKind.Monitor -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.146f, h * 0.188f),
                    size = Size(w * 0.708f, h * 0.479f),
                    cornerRadius = CornerRadius(w * 0.083f),
                    style = stroke
                )
                drawLine(color, Offset(w * 0.396f, h * 0.833f), Offset(w * 0.604f, h * 0.833f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.5f, h * 0.667f), Offset(w * 0.5f, h * 0.833f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
            }
            IconKind.Phone -> {
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.292f, h * 0.125f),
                    size = Size(w * 0.417f, h * 0.75f),
                    cornerRadius = CornerRadius(w * 0.1f),
                    style = stroke
                )
                drawLine(color, Offset(w * 0.45f, h * 0.758f), Offset(w * 0.55f, h * 0.758f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
            }
        }
    }
}
