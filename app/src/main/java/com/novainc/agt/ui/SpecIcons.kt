package com.novainc.agt.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novainc.agt.features.DataEnv
import com.novainc.agt.features.EvalScope
import com.novainc.agt.features.QueryEngine
import com.novainc.agt.features.SpecIcon
import com.novainc.agt.features.TabBadge
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Grammar generation 3 spec icons: icons a spec defines itself
 * as SVG path data, drawn with the same stroke style, stroke
 * width and tint rules as the built-in hand-drawn set, so a spec
 * icon sits in the design system exactly like a built-in one.
 *
 * Path data reaching this file was already validated character
 * by character (the admitted command set, the bounds); the
 * parser below is still total and defensive, because it runs at
 * render time: malformed data draws what it can and never throws.
 */

/** An icon by name: a spec icon when the active document defines
 * one under that name, the built-in hand-drawn icon otherwise. */
@Composable
fun AgtIcon(
    name: String?,
    color: Color,
    modifier: Modifier = Modifier,
    specIcons: Map<String, SpecIcon> = emptyMap()
) {
    val spec = name?.let { specIcons[it] }
    if (spec != null) {
        SpecIconCanvas(spec, color, modifier)
    } else {
        LineIcon(iconFor(name), color, modifier)
    }
}

@Composable
fun SpecIconCanvas(icon: SpecIcon, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val scaleX = size.width / icon.viewBox.toFloat()
        val scaleY = size.height / icon.viewBox.toFloat()
        val stroke = Stroke(
            width = size.width * 0.075f,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
            join = androidx.compose.ui.graphics.StrokeJoin.Round
        )
        for (data in icon.paths) {
            drawPath(parseSpecIconPath(data, scaleX, scaleY), color, style = stroke)
        }
    }
}

/** The current count of a bound badge, or null when evaluation
 * fails: a badge binding that fails to evaluate renders nothing,
 * never an error (GRAMMAR-GEN3 section 2). */
fun evaluateBoundBadge(badge: TabBadge.Bound, data: DataEnv): Int? = try {
    val v = QueryEngine.scalar(data.rows(badge.query), badge.query, EvalScope(), data)
    (v as? Number)?.toInt()
} catch (e: Exception) {
    null
}

private fun badgeToneColor(tone: String): Color = when (tone) {
    "gold" -> AgtColors.Gold
    "amber" -> AgtColors.Amber
    "danger" -> AgtColors.Danger
    "emerald" -> AgtColors.Emerald
    else -> AgtColors.TextDim
}

/** The design system pill a tab or drawer badge renders as: a
 * dot, or a count pill. A zero count with hideWhenZero renders
 * nothing, and so does a bound badge whose count is not known. */
@Composable
fun BadgePill(
    badge: TabBadge,
    boundCount: Int?,
    modifier: Modifier = Modifier
) {
    val text: String? = when (badge) {
        is TabBadge.Dot -> null
        is TabBadge.Count -> {
            if (badge.count == 0 && badge.hideWhenZero) return
            badge.count.toString()
        }
        is TabBadge.Bound -> {
            val n = boundCount ?: return
            if (n == 0 && badge.hideWhenZero) return
            n.toString()
        }
    }
    val bg = badgeToneColor(badge.tone)
    if (text == null) {
        Box(
            modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(bg)
        )
    } else {
        Box(
            modifier
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .padding(horizontal = 5.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text,
                color = if (badge.tone == "danger") {
                    AgtColors.TextPrimary
                } else {
                    Color.Black
                },
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

// ---- SVG path data parsing ----

/** A cursor over path data: separators, command letters and
 * numbers, tokenized the SVG way (a sign or a second dot starts
 * a new number). */
private class PathCursor(private val data: String) {
    var i = 0

    fun skipSeparators() {
        while (i < data.length && (data[i] == ',' || data[i].isWhitespace())) i++
    }

    fun atEnd(): Boolean {
        skipSeparators()
        return i >= data.length
    }

    fun peekCommand(): Char? {
        skipSeparators()
        return if (i < data.length && data[i].isLetter()) data[i] else null
    }

    fun takeCommand(): Char = data[i++]

    fun hasNumber(): Boolean {
        skipSeparators()
        return i < data.length &&
            (data[i].isDigit() || data[i] == '+' || data[i] == '-' || data[i] == '.')
    }

    fun number(): Float {
        skipSeparators()
        val start = i
        if (i < data.length && (data[i] == '+' || data[i] == '-')) i++
        var dot = false
        while (i < data.length &&
            (data[i].isDigit() || (data[i] == '.' && !dot))
        ) {
            if (data[i] == '.') dot = true
            i++
        }
        return data.substring(start, i).toFloatOrNull() ?: 0f
    }

    /** Arc flags are a single 0 or 1 digit each. */
    fun flag(): Boolean {
        skipSeparators()
        if (i < data.length && (data[i] == '0' || data[i] == '1')) {
            return data[i++] == '1'
        }
        return false
    }
}

/** Parse one validated path data string into a Compose [Path],
 * scaled from the icon's viewBox into canvas units. Supports
 * the full admitted command set, absolute and relative, with
 * implicit command repetition and smooth-curve reflection. */
fun parseSpecIconPath(data: String, scaleX: Float, scaleY: Float): Path {
    val path = Path()
    val cur = PathCursor(data)
    var cx = 0f
    var cy = 0f
    var sx = 0f
    var sy = 0f
    var pcx = 0f
    var pcy = 0f
    var hasPc = false
    var pqx = 0f
    var pqy = 0f
    var hasPq = false
    var cmd = ' '
    fun px(x: Float) = x * scaleX
    fun py(y: Float) = y * scaleY
    while (!cur.atEnd()) {
        val c = cur.peekCommand()
        if (c != null) {
            cmd = cur.takeCommand()
        } else if (cmd == ' ') {
            break
        }
        when (cmd) {
            'M', 'm' -> {
                val rel = cmd == 'm'
                if (!cur.hasNumber()) break
                val x = cur.number()
                if (!cur.hasNumber()) break
                val y = cur.number()
                val nx = if (rel) cx + x else x
                val ny = if (rel) cy + y else y
                path.moveTo(px(nx), py(ny))
                cx = nx; cy = ny; sx = nx; sy = ny
                hasPc = false; hasPq = false
                cmd = if (rel) 'l' else 'L'
            }
            'L', 'l' -> {
                val rel = cmd == 'l'
                if (!cur.hasNumber()) break
                val x = cur.number()
                if (!cur.hasNumber()) break
                val y = cur.number()
                val nx = if (rel) cx + x else x
                val ny = if (rel) cy + y else y
                path.lineTo(px(nx), py(ny))
                cx = nx; cy = ny
                hasPc = false; hasPq = false
            }
            'H', 'h' -> {
                if (!cur.hasNumber()) break
                val x = cur.number()
                val nx = if (cmd == 'h') cx + x else x
                path.lineTo(px(nx), py(cy))
                cx = nx
                hasPc = false; hasPq = false
            }
            'V', 'v' -> {
                if (!cur.hasNumber()) break
                val y = cur.number()
                val ny = if (cmd == 'v') cy + y else y
                path.lineTo(px(cx), py(ny))
                cy = ny
                hasPc = false; hasPq = false
            }
            'C', 'c' -> {
                val rel = cmd == 'c'
                val nums = FloatArray(6)
                var ok = true
                for (k in 0..5) {
                    if (!cur.hasNumber()) { ok = false; break }
                    nums[k] = cur.number()
                }
                if (!ok) break
                val x1 = if (rel) cx + nums[0] else nums[0]
                val y1 = if (rel) cy + nums[1] else nums[1]
                val x2 = if (rel) cx + nums[2] else nums[2]
                val y2 = if (rel) cy + nums[3] else nums[3]
                val x = if (rel) cx + nums[4] else nums[4]
                val y = if (rel) cy + nums[5] else nums[5]
                path.cubicTo(px(x1), py(y1), px(x2), py(y2), px(x), py(y))
                pcx = x2; pcy = y2; hasPc = true; hasPq = false
                cx = x; cy = y
            }
            'S', 's' -> {
                val rel = cmd == 's'
                val x1 = if (hasPc) 2 * cx - pcx else cx
                val y1 = if (hasPc) 2 * cy - pcy else cy
                val nums = FloatArray(4)
                var ok = true
                for (k in 0..3) {
                    if (!cur.hasNumber()) { ok = false; break }
                    nums[k] = cur.number()
                }
                if (!ok) break
                val x2 = if (rel) cx + nums[0] else nums[0]
                val y2 = if (rel) cy + nums[1] else nums[1]
                val x = if (rel) cx + nums[2] else nums[2]
                val y = if (rel) cy + nums[3] else nums[3]
                path.cubicTo(px(x1), py(y1), px(x2), py(y2), px(x), py(y))
                pcx = x2; pcy = y2; hasPc = true; hasPq = false
                cx = x; cy = y
            }
            'Q', 'q' -> {
                val rel = cmd == 'q'
                val nums = FloatArray(4)
                var ok = true
                for (k in 0..3) {
                    if (!cur.hasNumber()) { ok = false; break }
                    nums[k] = cur.number()
                }
                if (!ok) break
                val x1 = if (rel) cx + nums[0] else nums[0]
                val y1 = if (rel) cy + nums[1] else nums[1]
                val x = if (rel) cx + nums[2] else nums[2]
                val y = if (rel) cy + nums[3] else nums[3]
                path.quadraticBezierTo(px(x1), py(y1), px(x), py(y))
                pqx = x1; pqy = y1; hasPq = true; hasPc = false
                cx = x; cy = y
            }
            'T', 't' -> {
                val rel = cmd == 't'
                val x1 = if (hasPq) 2 * cx - pqx else cx
                val y1 = if (hasPq) 2 * cy - pqy else cy
                if (!cur.hasNumber()) break
                val x0 = cur.number()
                if (!cur.hasNumber()) break
                val y0 = cur.number()
                val x = if (rel) cx + x0 else x0
                val y = if (rel) cy + y0 else y0
                path.quadraticBezierTo(px(x1), py(y1), px(x), py(y))
                pqx = x1; pqy = y1; hasPq = true; hasPc = false
                cx = x; cy = y
            }
            'A', 'a' -> {
                val rel = cmd == 'a'
                if (!cur.hasNumber()) break
                var rx = abs(cur.number())
                if (!cur.hasNumber()) break
                var ry = abs(cur.number())
                if (!cur.hasNumber()) break
                val rot = cur.number()
                val largeArc = cur.flag()
                val sweep = cur.flag()
                if (!cur.hasNumber()) break
                val x0 = cur.number()
                if (!cur.hasNumber()) break
                val y0 = cur.number()
                val x = if (rel) cx + x0 else x0
                val y = if (rel) cy + y0 else y0
                if (rx == 0f || ry == 0f || (x == cx && y == cy)) {
                    if (x != cx || y != cy) path.lineTo(px(x), py(y))
                } else {
                    appendArc(path, cx, cy, x, y, rx, ry, rot, largeArc, sweep, scaleX, scaleY)
                }
                cx = x; cy = y
                hasPc = false; hasPq = false
            }
            'Z', 'z' -> {
                path.close()
                cx = sx; cy = sy
                hasPc = false; hasPq = false
                cmd = ' '
            }
            else -> break
        }
    }
    return path
}

/** One elliptical arc, endpoint to center conversion (SVG spec
 * F.6), drawn as cubic segments of at most 90 degrees each. */
private fun appendArc(
    path: Path,
    x1: Float, y1: Float,
    x2: Float, y2: Float,
    rxIn: Float, ryIn: Float,
    rotationDeg: Float,
    largeArc: Boolean,
    sweep: Boolean,
    scaleX: Float, scaleY: Float
) {
    var rx = rxIn
    var ry = ryIn
    val phi = rotationDeg * PI / 180.0
    val cosPhi = cos(phi)
    val sinPhi = sin(phi)
    val dx = (x1 - x2) / 2.0
    val dy = (y1 - y2) / 2.0
    val x1p = cosPhi * dx + sinPhi * dy
    val y1p = -sinPhi * dx + cosPhi * dy
    val lambda = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry)
    if (lambda > 1) {
        val s = sqrt(lambda)
        rx = (rx * s).toFloat()
        ry = (ry * s).toFloat()
    }
    val rxd = rx.toDouble()
    val ryd = ry.toDouble()
    val num = rxd * rxd * ryd * ryd - rxd * rxd * y1p * y1p - ryd * ryd * x1p * x1p
    val den = rxd * rxd * y1p * y1p + ryd * ryd * x1p * x1p
    var co = if (den == 0.0) 0.0 else sqrt(max(0.0, num / den))
    if ((largeArc && sweep) || (!largeArc && !sweep)) co = -co
    val cxp = co * rxd * y1p / ryd
    val cyp = co * (-ryd) * x1p / rxd
    val ccx = cosPhi * cxp - sinPhi * cyp + (x1 + x2) / 2.0
    val ccy = sinPhi * cxp + cosPhi * cyp + (y1 + y2) / 2.0

    fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double {
        val dot = ux * vx + uy * vy
        val len = sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
        var a = kotlin.math.acos((dot / len).coerceIn(-1.0, 1.0))
        if (ux * vy - uy * vx < 0) a = -a
        return a
    }

    var theta = angle(1.0, 0.0, (x1p - cxp) / rxd, (y1p - cyp) / ryd)
    var dTheta = angle(
        (x1p - cxp) / rxd, (y1p - cyp) / ryd,
        (-x1p - cxp) / rxd, (-y1p - cyp) / ryd
    )
    if (!sweep && dTheta > 0) dTheta -= 2 * PI
    if (sweep && dTheta < 0) dTheta += 2 * PI

    fun point(t: Double): Pair<Double, Double> {
        val ex = rxd * cos(t)
        val ey = ryd * sin(t)
        return (cosPhi * ex - sinPhi * ey + ccx) to (sinPhi * ex + cosPhi * ey + ccy)
    }
    fun deriv(t: Double): Pair<Double, Double> {
        val ex = -rxd * sin(t)
        val ey = ryd * cos(t)
        return (cosPhi * ex - sinPhi * ey) to (sinPhi * ex + cosPhi * ey)
    }

    val segments = max(1, kotlin.math.ceil(abs(dTheta) / (PI / 2)).toInt())
    val step = dTheta / segments
    var t = theta
    repeat(segments) {
        val t2 = t + step
        val alpha = (4.0 / 3.0) * tan(step / 4.0)
        val p0 = point(t)
        val p3 = point(t2)
        val d0 = deriv(t)
        val d1 = deriv(t2)
        path.cubicTo(
            (p0.first + alpha * d0.first).toFloat() * scaleX,
            (p0.second + alpha * d0.second).toFloat() * scaleY,
            (p3.first - alpha * d1.first).toFloat() * scaleX,
            (p3.second - alpha * d1.second).toFloat() * scaleY,
            p3.first.toFloat() * scaleX,
            p3.second.toFloat() * scaleY
        )
        t = t2
    }
}
