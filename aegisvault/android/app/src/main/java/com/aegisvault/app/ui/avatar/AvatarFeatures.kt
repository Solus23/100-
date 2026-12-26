package com.aegisvault.app.ui.avatar

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shared facial/body feature painters used by the humanoid styles
 * (anime, solarpunk, gradient). Style-specific painters live in
 * AvatarStyles.kt and reuse these where the look is compatible.
 */

internal val INK = Color(0xFF26221F)

internal fun DrawScope.drawNeck(m: FaceMetrics, skin: Color) {
    drawRect(
        shade(skin, Color.Black, 0.08f),
        topLeft = Offset(m.cx - m.headR * 0.28f, m.chinY - m.headR * 0.35f),
        size = Size(m.headR * 0.56f, m.u * 0.08f),
    )
}

internal fun DrawScope.drawClothing(m: FaceMetrics, cfg: AvatarConfig, skin: Color) {
    val color = CLOTHING_COLORS[cfg.clothingColor]
    val left = m.cx - m.u * 0.30f
    val top = m.neckY - m.u * 0.015f
    drawRoundRect(
        color,
        topLeft = Offset(left, top),
        size = Size(m.u * 0.60f, m.u * 0.42f),
        cornerRadius = CornerRadius(m.u * 0.13f),
    )
    // Soft shadow where the chin meets the collar.
    drawOval(
        Color.Black.copy(alpha = 0.14f),
        topLeft = Offset(m.cx - m.u * 0.085f, m.neckY - m.u * 0.038f),
        size = Size(m.u * 0.17f, m.u * 0.05f),
    )
    when (cfg.clothing) {
        1 -> { // hoodie: pocket + drawstrings
            drawRoundRect(
                shade(color, Color.Black, 0.16f),
                topLeft = Offset(m.cx - m.u * 0.09f, m.u * 0.82f),
                size = Size(m.u * 0.18f, m.u * 0.11f),
                cornerRadius = CornerRadius(m.u * 0.03f),
            )
            val string = Color.White.copy(alpha = 0.85f)
            drawLine(string, Offset(m.cx - m.u * 0.025f, m.neckY + m.u * 0.02f), Offset(m.cx - m.u * 0.04f, m.neckY + m.u * 0.11f), m.u * 0.008f, StrokeCap.Round)
            drawLine(string, Offset(m.cx + m.u * 0.025f, m.neckY + m.u * 0.02f), Offset(m.cx + m.u * 0.04f, m.neckY + m.u * 0.11f), m.u * 0.008f, StrokeCap.Round)
        }
        2 -> { // jacket: zipper + collar wings
            drawLine(
                Color.White.copy(alpha = 0.8f),
                Offset(m.cx, m.neckY + m.u * 0.03f), Offset(m.cx, m.u),
                m.u * 0.009f, StrokeCap.Round,
            )
            val darker = shade(color, Color.Black, 0.22f)
            drawPath(Path().apply {
                moveTo(m.cx - m.u * 0.11f, m.neckY - m.u * 0.01f)
                lineTo(m.cx - m.u * 0.015f, m.neckY + m.u * 0.05f)
                lineTo(m.cx - m.u * 0.13f, m.neckY + m.u * 0.09f)
                close()
            }, darker)
            drawPath(Path().apply {
                moveTo(m.cx + m.u * 0.11f, m.neckY - m.u * 0.01f)
                lineTo(m.cx + m.u * 0.015f, m.neckY + m.u * 0.05f)
                lineTo(m.cx + m.u * 0.13f, m.neckY + m.u * 0.09f)
                close()
            }, darker)
        }
        3 -> { // turtleneck band
            drawRoundRect(
                shade(color, Color.Black, 0.12f),
                topLeft = Offset(m.cx - m.headR * 0.52f, m.neckY - m.u * 0.05f),
                size = Size(m.headR * 1.04f, m.u * 0.075f),
                cornerRadius = CornerRadius(m.u * 0.03f),
            )
        }
        4 -> { // collared shirt: shirt V + buttons
            drawPath(Path().apply {
                moveTo(m.cx - m.u * 0.09f, m.neckY)
                lineTo(m.cx, m.neckY + m.u * 0.14f)
                lineTo(m.cx + m.u * 0.09f, m.neckY)
                close()
            }, skin)
            val shirt = Color.White.copy(alpha = 0.92f)
            drawPath(Path().apply {
                moveTo(m.cx - m.u * 0.11f, m.neckY - m.u * 0.005f)
                lineTo(m.cx, m.neckY + m.u * 0.1f)
                lineTo(m.cx - m.u * 0.02f, m.neckY + m.u * 0.12f)
                lineTo(m.cx - m.u * 0.14f, m.neckY + m.u * 0.03f)
                close()
            }, shirt)
            drawPath(Path().apply {
                moveTo(m.cx + m.u * 0.11f, m.neckY - m.u * 0.005f)
                lineTo(m.cx, m.neckY + m.u * 0.1f)
                lineTo(m.cx + m.u * 0.02f, m.neckY + m.u * 0.12f)
                lineTo(m.cx + m.u * 0.14f, m.neckY + m.u * 0.03f)
                close()
            }, shirt)
            listOf(0.2f, 0.3f).forEach { dy ->
                drawCircle(Color.White.copy(alpha = 0.8f), m.u * 0.008f, Offset(m.cx, m.neckY + m.u * dy))
            }
        }
        5 -> { // tank top: bare shoulders
            drawRoundRect(
                skin,
                topLeft = Offset(left + m.u * 0.01f, top - m.u * 0.01f),
                size = Size(m.u * 0.13f, m.u * 0.12f),
                cornerRadius = CornerRadius(m.u * 0.05f),
            )
            drawRoundRect(
                skin,
                topLeft = Offset(left + m.u * 0.46f, top - m.u * 0.01f),
                size = Size(m.u * 0.13f, m.u * 0.12f),
                cornerRadius = CornerRadius(m.u * 0.05f),
            )
        }
        else -> { // tee: crew neckline
            drawArc(
                skin, 0f, 180f, false,
                topLeft = Offset(m.cx - m.u * 0.075f, m.neckY - m.u * 0.045f),
                size = Size(m.u * 0.15f, m.u * 0.09f),
                style = Stroke(m.u * 0.012f, cap = StrokeCap.Round),
            )
        }
    }
}

/** Hair mass behind the head (bob / long / twin-tails). */
internal fun DrawScope.drawHairBack(m: FaceMetrics, cfg: AvatarConfig, hair: Color) {
    val hx = m.cx
    val hy = m.headCy
    val r = m.headR
    when (cfg.hair) {
        1 -> drawRoundRect( // bob
            hair,
            topLeft = Offset(hx - r * 1.24f, hy - r * 1.12f),
            size = Size(r * 2.48f, r * 2.6f),
            cornerRadius = CornerRadius(r * 1.1f),
        )
        2 -> drawRoundRect( // long
            hair,
            topLeft = Offset(hx - r * 1.16f, hy - r * 1.05f),
            size = Size(r * 2.32f, m.u * 0.92f - hy),
            cornerRadius = CornerRadius(r * 0.9f),
        )
        3 -> { // twin tails
            drawOval(
                hair,
                topLeft = Offset(hx - r * 1.62f, hy - r * 0.55f),
                size = Size(r * 0.72f, r * 1.85f),
            )
            drawOval(
                hair,
                topLeft = Offset(hx + r * 0.9f, hy - r * 0.55f),
                size = Size(r * 0.72f, r * 1.85f),
            )
            val tie = CLOTHING_COLORS[cfg.clothingColor]
            drawCircle(tie, r * 0.17f, Offset(hx - r * 1.14f, hy - r * 0.62f))
            drawCircle(tie, r * 0.17f, Offset(hx + r * 1.14f, hy - r * 0.62f))
        }
        else -> Unit
    }
}

/** Hair over the crown/forehead. */
internal fun DrawScope.drawHairTop(m: FaceMetrics, cfg: AvatarConfig, hair: Color) {
    val hx = m.cx
    val hy = m.headCy
    val r = m.headR
    fun cap(bottomFrac: Float) {
        drawOval(
            hair,
            topLeft = Offset(hx - r * 1.06f, hy - r * 1.24f),
            size = Size(r * 2.12f, r * (1.24f + bottomFrac)),
        )
    }
    when (cfg.hair) {
        0 -> { // spiky zigzag crown
            val path = Path()
            path.moveTo(hx - r * 1.02f, hy - r * 0.08f)
            val spikes = 9
            for (i in 0..spikes) {
                val a = Math.PI * (1.0 + i.toDouble() / spikes) // 180..360 deg
                val rad = if (i % 2 == 0) r * 1.3f else r * 0.92f
                path.lineTo(hx + (rad * cos(a)).toFloat(), hy + (rad * sin(a)).toFloat())
            }
            path.lineTo(hx + r * 1.02f, hy - r * 0.08f)
            path.close()
            drawPath(path, hair)
        }
        1 -> cap(-0.22f) // bob fringe
        2 -> { // long: cap + front strands
            cap(-0.05f)
            drawRoundRect(
                hair,
                topLeft = Offset(hx - r * 1.08f, hy - r * 0.2f),
                size = Size(r * 0.34f, r * 1.05f),
                cornerRadius = CornerRadius(r * 0.16f),
            )
            drawRoundRect(
                hair,
                topLeft = Offset(hx + r * 0.74f, hy - r * 0.2f),
                size = Size(r * 0.34f, r * 1.05f),
                cornerRadius = CornerRadius(r * 0.16f),
            )
        }
        3 -> cap(-0.3f) // twin-tails fringe
        4 -> { // bun
            cap(-0.32f)
            drawCircle(hair, r * 0.44f, Offset(hx, hy - r * 1.28f))
            drawCircle(CLathe(cfg), r * 0.13f, Offset(hx, hy - r * 1.28f))
        }
        5 -> { // mohawk fin
            cap(-0.55f)
            val path = Path().apply {
                moveTo(hx - r * 0.2f, hy - r * 0.7f)
                lineTo(hx - r * 0.3f, hy - r * 1.5f)
                lineTo(hx - r * 0.05f, hy - r * 1.18f)
                lineTo(hx + r * 0.12f, hy - r * 1.62f)
                lineTo(hx + r * 0.26f, hy - r * 1.2f)
                lineTo(hx + r * 0.34f, hy - r * 1.48f)
                lineTo(hx + r * 0.2f, hy - r * 0.7f)
                close()
            }
            drawPath(path, hair)
        }
        6 -> { // curly puffs along the crown
            cap(-0.45f)
            for (i in 0..6) {
                val a = Math.PI * (1.15 + i * 0.7 / 6.0)
                val px = hx + (r * 0.92f * cos(a)).toFloat()
                val py = hy + (r * 0.92f * sin(a)).toFloat()
                drawCircle(hair, r * 0.34f, Offset(px, py))
            }
        }
        else -> { // buzz cut band
            drawArc(
                hair, 180f, 180f, false,
                topLeft = Offset(hx - r, hy - r),
                size = Size(r * 2, r * 2),
                style = Stroke(r * 0.36f, cap = StrokeCap.Round),
            )
        }
    }
}

/** Tiny helper so the bun tie can use the clothing colour without a cycle. */
private fun CLathe(cfg: AvatarConfig): Color = CLOTHING_COLORS[cfg.clothingColor]

internal fun DrawScope.drawEyes(m: FaceMetrics, cfg: AvatarConfig, ink: Color = INK) {
    val iris = EYE_COLORS[cfg.eyeColor]
    val ew = m.headR * 0.3f
    val eh = m.headR * 0.44f
    listOf(m.cx - m.eyeDx, m.cx + m.eyeDx).forEachIndexed { idx, ex ->
        val variant = when (cfg.eyes) {
            2 -> if (idx == 0) 0 else 1 // wink: sparkle left, happy-arc right
            else -> cfg.eyes
        }
        when (variant) {
            1 -> drawArc( // happy closed eye (top arc)
                ink, 180f, 180f, false,
                topLeft = Offset(ex - ew / 2, m.eyeY - eh * 0.45f),
                size = Size(ew, eh * 0.9f),
                style = Stroke(m.u * 0.012f, cap = StrokeCap.Round),
            )
            3 -> drawCircle(ink, ew * 0.24f, Offset(ex, m.eyeY)) // simple dot
            4 -> { // sleepy: lid arc + lower lid line
                drawArc(
                    ink, 180f, 180f, false,
                    topLeft = Offset(ex - ew / 2, m.eyeY - eh * 0.42f),
                    size = Size(ew, eh * 0.85f),
                    style = Stroke(m.u * 0.011f, cap = StrokeCap.Round),
                )
                drawLine(ink, Offset(ex - ew * 0.3f, m.eyeY + eh * 0.28f), Offset(ex + ew * 0.3f, m.eyeY + eh * 0.28f), m.u * 0.009f, StrokeCap.Round)
            }
            5 -> drawPath( // star pupil
                starPath(Offset(ex, m.eyeY), ew * 0.58f, ew * 0.26f, points = 5),
                iris,
            )
            else -> { // sparkle eye
                drawOval(
                    Color.White,
                    topLeft = Offset(ex - ew / 2, m.eyeY - eh / 2),
                    size = Size(ew, eh),
                )
                drawCircle(iris, ew * 0.3f, Offset(ex, m.eyeY))
                drawCircle(ink, ew * 0.15f, Offset(ex, m.eyeY))
                drawCircle(Color.White, ew * 0.1f, Offset(ex - ew * 0.12f, m.eyeY - eh * 0.16f))
            }
        }
    }
}

internal fun DrawScope.drawMouth(m: FaceMetrics, cfg: AvatarConfig, ink: Color = INK) {
    val mw = m.headR * 0.52f
    val mh = m.headR * 0.3f
    when (cfg.mouth) {
        1 -> { // open smile
            drawOval(
                Color(0xFF7A2E2E),
                topLeft = Offset(m.cx - mw / 2, m.mouthY - mh * 0.3f),
                size = Size(mw, mh * 1.15f),
            )
            drawOval(
                Color(0xFFFF8FA3),
                topLeft = Offset(m.cx - mw * 0.28f, m.mouthY + mh * 0.28f),
                size = Size(mw * 0.56f, mh * 0.5f),
            )
        }
        2 -> { // toothy grin
            drawRoundRect(
                Color.White,
                topLeft = Offset(m.cx - mw / 2, m.mouthY - mh * 0.4f),
                size = Size(mw, mh * 0.95f),
                cornerRadius = CornerRadius(mh * 0.4f),
            )
            drawRoundRect(
                ink,
                topLeft = Offset(m.cx - mw / 2, m.mouthY - mh * 0.4f),
                size = Size(mw, mh * 0.95f),
                cornerRadius = CornerRadius(mh * 0.4f),
                style = Stroke(m.u * 0.008f),
            )
            listOf(-0.17f, 0f, 0.17f).forEach { dx ->
                drawLine(
                    ink,
                    Offset(m.cx + m.headR * dx, m.mouthY - mh * 0.32f),
                    Offset(m.cx + m.headR * dx, m.mouthY + mh * 0.45f),
                    m.u * 0.006f,
                )
            }
        }
        3 -> drawArc( // smirk
            ink, 15f, 120f, false,
            topLeft = Offset(m.cx - mw * 0.28f, m.mouthY - mh * 0.55f),
            size = Size(mw * 0.85f, mh * 1.15f),
            style = Stroke(m.u * 0.011f, cap = StrokeCap.Round),
        )
        else -> drawArc( // gentle smile
            ink, 15f, 150f, false,
            topLeft = Offset(m.cx - mw / 2, m.mouthY - mh * 0.75f),
            size = Size(mw, mh * 1.5f),
            style = Stroke(m.u * 0.011f, cap = StrokeCap.Round),
        )
    }
}

internal fun DrawScope.drawBlush(m: FaceMetrics, color: Color = Color(0xFFFF9DB0)) {
    val bw = m.headR * 0.42f
    val bh = m.headR * 0.22f
    val y = m.mouthY - m.headR * 0.12f
    drawOval(
        color.copy(alpha = 0.55f),
        topLeft = Offset(m.cx - m.eyeDx - bw / 2, y - bh / 2),
        size = Size(bw, bh),
    )
    drawOval(
        color.copy(alpha = 0.55f),
        topLeft = Offset(m.cx + m.eyeDx - bw / 2, y - bh / 2),
        size = Size(bw, bh),
    )
}

internal fun DrawScope.drawAccessory(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx
    val hy = m.headCy
    val r = m.headR
    when (cfg.accessory) {
        1 -> { // round glasses
            val gr = r * 0.36f
            val stroke = Stroke(m.u * 0.009f)
            listOf(hx - m.eyeDx, hx + m.eyeDx).forEach { ex ->
                drawCircle(INK, gr, Offset(ex, m.eyeY), style = stroke)
            }
            drawLine(INK, Offset(hx - m.eyeDx + gr, m.eyeY - gr * 0.2f), Offset(hx + m.eyeDx - gr, m.eyeY - gr * 0.2f), m.u * 0.009f)
            drawLine(INK, Offset(hx - m.eyeDx - gr, m.eyeY - gr * 0.2f), Offset(hx - r * 1.02f, m.eyeY - gr * 0.45f), m.u * 0.009f)
            drawLine(INK, Offset(hx + m.eyeDx + gr, m.eyeY - gr * 0.2f), Offset(hx + r * 1.02f, m.eyeY - gr * 0.45f), m.u * 0.009f)
        }
        2 -> { // square glasses
            val gw = r * 0.62f
            val gh = r * 0.5f
            listOf(hx - m.eyeDx, hx + m.eyeDx).forEach { ex ->
                drawRoundRect(
                    INK,
                    topLeft = Offset(ex - gw / 2, m.eyeY - gh / 2),
                    size = Size(gw, gh),
                    cornerRadius = CornerRadius(r * 0.14f),
                    style = Stroke(m.u * 0.009f),
                )
            }
            drawLine(INK, Offset(hx - m.eyeDx + gw / 2, m.eyeY - gh * 0.15f), Offset(hx + m.eyeDx - gw / 2, m.eyeY - gh * 0.15f), m.u * 0.009f)
        }
        3 -> drawPath( // star hair clip
            starPath(Offset(hx + r * 0.66f, hy - r * 0.52f), r * 0.24f, r * 0.11f, points = 5),
            Color(0xFFFFC53D),
        )
        4 -> { // headphones
            val band = CLOTHING_COLORS[cfg.clothingColor]
            drawArc(
                band, 180f, 180f, false,
                topLeft = Offset(hx - r * 1.12f, hy - r * 1.12f),
                size = Size(r * 2.24f, r * 2.24f),
                style = Stroke(m.u * 0.022f, cap = StrokeCap.Round),
            )
            drawRoundRect(
                shade(band, Color.Black, 0.18f),
                topLeft = Offset(hx - r * 1.24f, hy - r * 0.28f),
                size = Size(r * 0.34f, r * 0.68f),
                cornerRadius = CornerRadius(r * 0.16f),
            )
            drawRoundRect(
                shade(band, Color.Black, 0.18f),
                topLeft = Offset(hx + r * 0.9f, hy - r * 0.28f),
                size = Size(r * 0.34f, r * 0.68f),
                cornerRadius = CornerRadius(r * 0.16f),
            )
        }
        5 -> { // eyepatch
            drawLine(
                INK,
                Offset(hx - r * 0.95f, hy - r * 0.55f),
                Offset(hx + r * 0.95f, hy + r * 0.3f),
                m.u * 0.012f, StrokeCap.Round,
            )
            drawOval(
                INK,
                topLeft = Offset(hx + m.eyeDx - r * 0.3f, m.eyeY - r * 0.34f),
                size = Size(r * 0.6f, r * 0.68f),
            )
        }
        else -> Unit
    }
}

internal fun DrawScope.drawHeadwear(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx
    val hy = m.headCy
    val r = m.headR
    val c = CLOTHING_COLORS[cfg.clothingColor]
    when (cfg.headwear) {
        1 -> { // cap: brim + dome + button
            drawOval(
                shade(c, Color.Black, 0.15f),
                topLeft = Offset(hx - r * 1.28f, hy - r * 0.78f),
                size = Size(r * 2.56f, r * 0.42f),
            )
            drawArc(
                c, 180f, 180f, true,
                topLeft = Offset(hx - r * 1.06f, hy - r * 1.06f),
                size = Size(r * 2.12f, r * 2.12f),
            )
            drawCircle(shade(c, Color.Black, 0.15f), r * 0.13f, Offset(hx, hy - r * 1.06f))
        }
        2 -> { // beanie: dome + band + pompom
            drawArc(
                c, 180f, 180f, true,
                topLeft = Offset(hx - r * 1.08f, hy - r * 1.08f),
                size = Size(r * 2.16f, r * 2.16f),
            )
            drawRoundRect(
                shade(c, Color.Black, 0.18f),
                topLeft = Offset(hx - r * 1.1f, hy - r * 0.62f),
                size = Size(r * 2.2f, r * 0.34f),
                cornerRadius = CornerRadius(r * 0.16f),
            )
            drawCircle(Color.White.copy(alpha = 0.9f), r * 0.2f, Offset(hx, hy - r * 1.18f))
        }
        3 -> { // hood rim
            drawArc(
                shade(c, Color.Black, 0.1f), 165f, 210f, false,
                topLeft = Offset(hx - r * 1.22f, hy - r * 1.24f),
                size = Size(r * 2.44f, r * 2.48f),
                style = Stroke(r * 0.34f, cap = StrokeCap.Round),
            )
        }
        4 -> { // antenna with glowing tip
            val tip = Offset(hx + r * 0.34f, hy - r * 1.52f)
            drawLine(
                INK.copy(alpha = 0.85f),
                Offset(hx, hy - r * 1.0f), tip,
                m.u * 0.012f, StrokeCap.Round,
            )
            val glow = EYE_COLORS[cfg.eyeColor]
            drawCircle(glow.copy(alpha = 0.35f), r * 0.3f, tip)
            drawCircle(glow, r * 0.16f, tip)
        }
        5 -> { // flower band
            drawArc(
                shade(c, Color.Black, 0.05f), 185f, 170f, false,
                topLeft = Offset(hx - r * 1.04f, hy - r * 1.04f),
                size = Size(r * 2.08f, r * 2.08f),
                style = Stroke(m.u * 0.014f, cap = StrokeCap.Round),
            )
            val fc = Offset(hx + r * 0.78f, hy - r * 0.72f)
            val petal = Color(0xFFFF8FAB)
            for (i in 0..4) {
                val a = Math.PI * 2 * i / 5.0 - Math.PI / 2
                drawCircle(
                    petal, r * 0.16f,
                    Offset(fc.x + (r * 0.18f * cos(a)).toFloat(), fc.y + (r * 0.18f * sin(a)).toFloat()),
                )
            }
            drawCircle(Color(0xFFFFC53D), r * 0.12f, fc)
        }
        else -> Unit
    }
}
