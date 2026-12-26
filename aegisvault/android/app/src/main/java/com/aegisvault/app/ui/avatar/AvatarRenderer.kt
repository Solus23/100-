package com.aegisvault.app.ui.avatar

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Procedural Canvas renderer for [AvatarConfig]. All drawing is vector
 * primitives computed from the config indices — no image assets — so any
 * of the 76 billion combinations renders crisply at any size and the
 * memory cost is one canvas path-list.
 */
@Composable
fun VaultAvatar(config: AvatarConfig, modifier: Modifier = Modifier) {
    Canvas(modifier.aspectRatio(1f)) {
        drawAvatarArt(config, size.minDimension)
    }
}

/** Hi-res PNG-ready render for export (drawn off-screen at [px]×[px]). */
fun renderAvatarBitmap(config: AvatarConfig, px: Int = 1024): Bitmap {
    val bitmap = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
    val androidCanvas = android.graphics.Canvas(bitmap)
    val scope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
    scope.draw(
        density = androidx.compose.ui.unit.Density(1f),
        layoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr,
        size = Size(px.toFloat(), px.toFloat()),
        canvas = androidx.compose.ui.graphics.Canvas(androidCanvas),
    ) {
        drawAvatarArt(config, px.toFloat())
    }
    return bitmap
}

// ---------------------------------------------------------------------------
// Palettes (index-addressed; counts must match AvatarConfig category sizes)
// ---------------------------------------------------------------------------

internal val SKIN_TONES = listOf(
    Color(0xFFFFE0BD), Color(0xFFF1C27D), Color(0xFFE0AC69),
    Color(0xFFC68642), Color(0xFF8D5524), Color(0xFF5F3B1F),
)
internal val FUR_TONES = listOf(
    Color(0xFFF5E6CC), Color(0xFFEE9B4C), Color(0xFF9AA3AD),
    Color(0xFF8A5A33), Color(0xFFF2F2F2), Color(0xFF3A3A40),
)
internal val HAIR_COLORS = listOf(
    Color(0xFF26221F), Color(0xFF6B4423), Color(0xFFB55232), Color(0xFFD9A441),
    Color(0xFFC7CCD6), Color(0xFFFF6B9D), Color(0xFF35C4B5), Color(0xFF7C5CFF),
)
internal val EYE_COLORS = listOf(
    Color(0xFF3B2A20), Color(0xFF2E7D5B), Color(0xFF2F6FB2), Color(0xFF7A4EA3),
)
internal val CLOTHING_COLORS = listOf(
    Color(0xFF4361EE), Color(0xFFEF476F), Color(0xFF06B98A),
    Color(0xFFFFC53D), Color(0xFF9B5DE5), Color(0xFF2B2D42),
)
internal val METAL_TONES = listOf(
    Color(0xFFD8DEE9), Color(0xFFAEBAD0), Color(0xFF8FA3BF),
    Color(0xFFC9B18C), Color(0xFF9FB8AD), Color(0xFFB8A7C9),
)

/** Background gradient pairs + pattern flavour per background index. */
private val BACKGROUNDS = listOf(
    Color(0xFF141E3C) to Color(0xFF2E4A8F),
    Color(0xFFFF9A56) to Color(0xFFFF5E7A),
    Color(0xFF7AE7C3) to Color(0xFF2FB3A6),
    Color(0xFFC3A6FF) to Color(0xFF7C5CFF),
    Color(0xFFFFD1A9) to Color(0xFFFF8FAB),
    Color(0xFF3A3F4B) to Color(0xFF171A21),
    Color(0xFF53C7F0) to Color(0xFF2F6FB2),
    Color(0xFFFF9DE2) to Color(0xFF8F6BFF),
)

/** Shared geometry: head centred slightly above middle; body below. */
internal class FaceMetrics(u: Float) {
    val u: Float = u
    val cx: Float = u * 0.5f
    val headCy: Float = u * 0.44f
    val headR: Float = u * 0.205f
    val eyeY: Float = headCy - headR * 0.05f
    val eyeDx: Float = headR * 0.44f
    val mouthY: Float = headCy + headR * 0.44f
    val chinY: Float = headCy + headR
    val neckY: Float = u * 0.615f
}

// ---------------------------------------------------------------------------
// Scene composition
// ---------------------------------------------------------------------------

internal fun DrawScope.drawAvatarArt(config: AvatarConfig, u: Float) {
    val cfg = config.normalized()
    val frame = framePath(cfg.frame, u)
    if (frame != null) {
        clipPath(frame) { drawScene(cfg, u) }
        drawPath(frame, Color.White.copy(alpha = 0.92f), style = Stroke(width = u * 0.016f))
        if (cfg.frame == 4) drawBadgeDots(cfg, u)
    } else {
        drawScene(cfg, u)
    }
}

private fun DrawScope.drawScene(cfg: AvatarConfig, u: Float) {
    drawBackground(cfg, u)
    if (cfg.effect == 2) drawGlowEffect(u)
    drawCharacter(cfg, u)
    when (cfg.effect) {
        1 -> drawSparkleEffect(u)
        3 -> drawOrbitEffect(u)
        else -> Unit
    }
}

private fun framePath(kind: Int, u: Float): Path? {
    val inset = u * 0.035f
    val s = u - inset * 2
    return when (kind) {
        1, 4 -> Path().apply {
            addOval(Rect(inset, inset, inset + s, inset + s))
        }
        2 -> Path().apply {
            addRoundRect(
                androidx.compose.ui.geometry.RoundRect(
                    Rect(inset, inset, inset + s, inset + s),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(u * 0.16f),
                ),
            )
        }
        3 -> Path().apply {
            val cx = u / 2f
            val cy = u / 2f
            val r = s / 2f
            for (i in 0 until 6) {
                val a = (PI / 180.0) * (60.0 * i - 90.0)
                val x = cx + (r * cos(a)).toFloat()
                val y = cy + (r * sin(a)).toFloat()
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
        else -> null
    }
}

private fun DrawScope.drawBadgeDots(cfg: AvatarConfig, u: Float) {
    val cx = u / 2f
    val cy = u / 2f
    val r = u * 0.465f
    val color = CLOTHING_COLORS[cfg.clothingColor]
    listOf(0f, 90f, 180f, 270f).forEach { deg ->
        val a = (PI / 180.0) * deg
        drawCircle(color, u * 0.02f, Offset(cx + (r * cos(a)).toFloat(), cy + (r * sin(a)).toFloat()))
    }
}

// ---------------------------------------------------------------------------
// Backgrounds + patterns
// ---------------------------------------------------------------------------

private fun DrawScope.drawBackground(cfg: AvatarConfig, u: Float) {
    val (top, bottom) = BACKGROUNDS[cfg.background]
    drawRect(
        brush = Brush.linearGradient(
            colors = listOf(top, bottom),
            start = Offset(0f, 0f),
            end = Offset(u, u),
        ),
        size = Size(u, u),
    )
    val ink = Color.White.copy(alpha = 0.14f)
    when (cfg.background % 8) {
        0 -> { // stars
            val pts = listOf(0.14f to 0.16f, 0.82f to 0.12f, 0.24f to 0.78f, 0.88f to 0.66f, 0.68f to 0.3f, 0.08f to 0.48f)
            pts.forEach { (fx, fy) -> drawSparkle(Offset(u * fx, u * fy), u * 0.03f, ink) }
        }
        1 -> { // sun rays from a corner
            val origin = Offset(u * 0.85f, u * 0.1f)
            for (i in 0..5) {
                val a = (PI / 180.0) * (150.0 + i * 22.0)
                drawLine(
                    ink, origin,
                    Offset(origin.x + (u * cos(a)).toFloat(), origin.y + (u * sin(a)).toFloat()),
                    strokeWidth = u * 0.02f, cap = StrokeCap.Round,
                )
            }
            drawCircle(Color.White.copy(alpha = 0.25f), u * 0.09f, origin)
        }
        2 -> { // dot grid
            val step = u / 9f
            for (gx in 1..7) for (gy in 1..7) {
                drawCircle(ink, u * 0.012f, Offset(step * gx + u * 0.03f, step * gy + u * 0.03f))
            }
        }
        3 -> { // plus sparkles
            val pts = listOf(0.16f to 0.2f, 0.8f to 0.18f, 0.86f to 0.72f, 0.12f to 0.8f, 0.5f to 0.08f)
            pts.forEach { (fx, fy) ->
                val c = Offset(u * fx, u * fy)
                val r = u * 0.028f
                drawLine(ink, Offset(c.x - r, c.y), Offset(c.x + r, c.y), u * 0.008f, StrokeCap.Round)
                drawLine(ink, Offset(c.x, c.y - r), Offset(c.x, c.y + r), u * 0.008f, StrokeCap.Round)
            }
        }
        4 -> { // waves (arcs along the bottom)
            for (row in 0..2) {
                val y = u * (0.8f + row * 0.07f)
                for (col in 0..3) {
                    val x = u * (0.08f + col * 0.24f)
                    drawArc(
                        ink, 180f, 180f, false,
                        topLeft = Offset(x, y - u * 0.05f),
                        size = Size(u * 0.16f, u * 0.1f),
                        style = Stroke(u * 0.012f, cap = StrokeCap.Round),
                    )
                }
            }
        }
        5 -> { // blueprint grid
            val step = u / 8f
            for (i in 1..7) {
                drawLine(ink.copy(alpha = 0.08f), Offset(step * i, 0f), Offset(step * i, u), u * 0.006f)
                drawLine(ink.copy(alpha = 0.08f), Offset(0f, step * i), Offset(u, step * i), u * 0.006f)
            }
        }
        6 -> { // bubbles
            val pts = listOf(
                Triple(0.16f, 0.18f, 0.045f), Triple(0.84f, 0.24f, 0.06f),
                Triple(0.78f, 0.8f, 0.04f), Triple(0.14f, 0.82f, 0.055f),
                Triple(0.5f, 0.1f, 0.03f),
            )
            pts.forEach { (fx, fy, fr) ->
                drawCircle(ink, u * fr, Offset(u * fx, u * fy), style = Stroke(u * 0.01f))
            }
        }
        else -> { // confetti dashes
            val pts = listOf(
                Triple(0.15f, 0.15f, 30f), Triple(0.83f, 0.2f, -35f),
                Triple(0.88f, 0.7f, 15f), Triple(0.12f, 0.74f, -20f),
                Triple(0.5f, 0.86f, 40f), Triple(0.3f, 0.1f, -10f),
            )
            pts.forEach { (fx, fy, deg) ->
                val a = (PI / 180.0) * deg
                val c = Offset(u * fx, u * fy)
                val half = u * 0.035f
                drawLine(
                    ink, Offset(c.x - (half * cos(a)).toFloat(), c.y - (half * sin(a)).toFloat()),
                    Offset(c.x + (half * cos(a)).toFloat(), c.y + (half * sin(a)).toFloat()),
                    u * 0.014f, StrokeCap.Round,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Effects
// ---------------------------------------------------------------------------

private fun DrawScope.drawGlowEffect(u: Float) {
    val m = FaceMetrics(u)
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color.White.copy(alpha = 0.34f), Color.Transparent),
            center = Offset(m.cx, m.headCy),
            radius = u * 0.42f,
        ),
        radius = u * 0.42f,
        center = Offset(m.cx, m.headCy),
    )
}

private fun DrawScope.drawSparkleEffect(u: Float) {
    val color = Color.White.copy(alpha = 0.85f)
    val pts = listOf(
        Triple(0.1f, 0.12f, 0.035f), Triple(0.9f, 0.16f, 0.028f),
        Triple(0.86f, 0.86f, 0.04f), Triple(0.12f, 0.9f, 0.026f),
    )
    pts.forEach { (fx, fy, fr) -> drawSparkle(Offset(u * fx, u * fy), u * fr, color) }
}

private fun DrawScope.drawOrbitEffect(u: Float) {
    val m = FaceMetrics(u)
    val ringW = m.headR * 2.5f
    val ringH = m.headR * 0.85f
    val topLeft = Offset(m.cx - ringW / 2, m.headCy - ringH / 2)
    drawOval(
        Color.White.copy(alpha = 0.5f),
        topLeft = topLeft,
        size = Size(ringW, ringH),
        style = Stroke(u * 0.008f),
    )
    listOf(20f, 140f, 260f).forEach { deg ->
        val a = (PI / 180.0) * deg
        val x = m.cx + ((ringW / 2) * cos(a)).toFloat()
        val y = m.headCy + ((ringH / 2) * sin(a)).toFloat()
        drawCircle(Color.White.copy(alpha = 0.9f), u * 0.014f, Offset(x, y))
    }
}

/** Four-point sparkle/star centred at [center]. */
internal fun DrawScope.drawSparkle(center: Offset, r: Float, color: Color) {
    val path = Path().apply {
        moveTo(center.x, center.y - r)
        quadraticBezierTo(center.x, center.y, center.x + r, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y + r)
        quadraticBezierTo(center.x, center.y, center.x - r, center.y)
        quadraticBezierTo(center.x, center.y, center.x, center.y - r)
        close()
    }
    drawPath(path, color)
}

/** n-point star polygon (used for star pupils, clips, badges). */
internal fun starPath(center: Offset, rOuter: Float, rInner: Float, points: Int = 5, rotationDeg: Double = -90.0): Path =
    Path().apply {
        for (i in 0 until points * 2) {
            val r = if (i % 2 == 0) rOuter else rInner
            val a = (PI / 180.0) * (rotationDeg + i * 180.0 / points)
            val x = center.x + (r * cos(a)).toFloat()
            val y = center.y + (r * sin(a)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

internal fun shade(color: Color, toward: Color, fraction: Float): Color = lerp(color, toward, fraction)
