package com.aegisvault.app.ui.avatar

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Per-style character painters. [FaceMetrics] fixes the head/body geometry
 * for every style so clothing, accessories and headwear stay registered
 * across the catalogue; each painter draws its own silhouette and adapts
 * the shared feature helpers to its look.
 */
internal fun DrawScope.drawCharacter(cfg: AvatarConfig, u: Float) {
    val m = FaceMetrics(u)
    when (cfg.style % AvatarConfig.STYLE_COUNT) {
        0 -> drawAnime(m, cfg, solarpunk = false)
        1 -> drawPixel(m, cfg)
        2 -> drawRobot(m, cfg)
        3 -> drawCyberpunk(m, cfg)
        4 -> drawAnimal(m, cfg)
        5 -> drawAstronaut(m, cfg)
        6 -> drawGeometric(m, cfg)
        7 -> drawAnime(m, cfg, solarpunk = true)
        8 -> drawGradient(m, cfg)
        else -> drawAbstract(m, cfg)
    }
}

// ---------------------------------------------------------------------------
// Anime + Solarpunk (shared humanoid; solarpunk adds freckles + warm blush)
// ---------------------------------------------------------------------------

private fun DrawScope.drawAnime(m: FaceMetrics, cfg: AvatarConfig, solarpunk: Boolean) {
    val skin = SKIN_TONES[cfg.skin]
    val hair = HAIR_COLORS[cfg.hairColor]
    drawHairBack(m, cfg, hair)
    drawClothing(m, cfg, skin)
    drawNeck(m, skin)
    // Ears peek out under most hairstyles.
    drawCircle(shade(skin, Color.Black, 0.08f), m.headR * 0.24f, Offset(m.cx - m.headR * 0.99f, m.headCy + m.headR * 0.08f))
    drawCircle(shade(skin, Color.Black, 0.08f), m.headR * 0.24f, Offset(m.cx + m.headR * 0.99f, m.headCy + m.headR * 0.08f))
    drawCircle(skin, m.headR, Offset(m.cx, m.headCy))
    drawHairTop(m, cfg, hair)
    drawEyes(m, cfg)
    drawMouth(m, cfg)
    drawBlush(m, if (solarpunk) Color(0xFFFF8F6B) else Color(0xFFFF9DB0))
    if (solarpunk) {
        // Freckles across the nose bridge.
        val dot = Color(0xFFB55232).copy(alpha = 0.55f)
        listOf(-0.3f, -0.15f, 0f, 0.15f, 0.3f).forEach { dx ->
            drawCircle(dot, m.u * 0.006f, Offset(m.cx + m.headR * dx, m.eyeY + m.headR * 0.34f + kotlin.math.abs(dx) * m.headR * 0.12f))
        }
        // A little sprout by the cheek for leafy variants of accessory 3.
        if (cfg.accessory == 3) {
            val leaf = Color(0xFF3E9B4F)
            val base = Offset(m.cx - m.headR * 0.62f, m.headCy - m.headR * 0.5f)
            drawPath(Path().apply {
                moveTo(base.x, base.y)
                quadraticBezierTo(base.x - m.headR * 0.22f, base.y - m.headR * 0.3f, base.x - m.headR * 0.05f, base.y - m.headR * 0.42f)
                quadraticBezierTo(base.x + m.headR * 0.08f, base.y - m.headR * 0.22f, base.x, base.y)
                close()
            }, leaf)
        }
    }
    drawAccessory(m, cfg)
    drawHeadwear(m, cfg)
}

// ---------------------------------------------------------------------------
// Pixel (16x16 grid blocks)
// ---------------------------------------------------------------------------

private fun DrawScope.drawPixel(m: FaceMetrics, cfg: AvatarConfig) {
    val s = m.u / 16f
    val skin = SKIN_TONES[cfg.skin]
    val hair = HAIR_COLORS[cfg.hairColor]
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    val iris = EYE_COLORS[cfg.eyeColor]
    fun px(x: Float, y: Float, w: Float, h: Float, c: Color) {
        drawRect(c, topLeft = Offset(x * s, y * s), size = Size(w * s, h * s))
    }
    // Body + neck
    px(3f, 12f, 10f, 4f, cloth)
    px(3f, 12f, 10f, 1f, shade(cloth, Color.Black, 0.15f))
    px(7f, 11f, 2f, 1f, shade(skin, Color.Black, 0.1f))
    // Hair behind (bob/long sides, twin puffs)
    when (cfg.hair) {
        1 -> { px(3f, 3f, 1f, 6f, hair); px(12f, 3f, 1f, 6f, hair) }
        2 -> { px(3f, 3f, 1f, 9f, hair); px(12f, 3f, 1f, 9f, hair) }
        3 -> { px(2f, 3f, 2f, 3f, hair); px(12f, 3f, 2f, 3f, hair); px(2f, 2f, 2f, 1f, cloth); px(12f, 2f, 2f, 1f, cloth) }
        else -> Unit
    }
    // Head
    px(4f, 3f, 8f, 8f, skin)
    px(4f, 3f, 8f, 1f, shade(skin, Color.Black, 0.06f))
    // Hair top
    when (cfg.hair) {
        0 -> { px(4f, 2f, 8f, 1f, hair); listOf(4f, 6f, 8f, 10f).forEach { x -> px(x, 1f, 1f, 1f, hair) } }
        1 -> px(3f, 2f, 10f, 2f, hair)
        2 -> px(3f, 2f, 10f, 2f, hair)
        3 -> px(4f, 2f, 8f, 1f, hair)
        4 -> { px(4f, 2f, 8f, 1f, hair); px(7f, 1f, 2f, 1f, hair) }
        5 -> { px(4f, 2f, 8f, 1f, hair); px(7f, 0f, 2f, 3f, hair) }
        6 -> { px(4f, 2f, 8f, 1f, hair); px(4f, 1f, 2f, 1f, hair); px(7f, 1f, 2f, 1f, hair); px(10f, 1f, 2f, 1f, hair) }
        else -> px(4f, 2f, 8f, 1f, hair.copy(alpha = 0.65f))
    }
    // Eyes (left x=5, right x=10, row y=6..7)
    fun eye(x: Float, variant: Int) {
        when (variant) {
            1 -> px(x, 6f, 2f, 1f, INK)
            3 -> px(x, 7f, 1f, 1f, INK)
            4 -> { px(x, 6f, 1f, 1f, INK); px(x, 7f, 1f, 1f, shade(skin, Color.Black, 0.2f)) }
            5 -> { px(x, 6f, 1f, 1f, iris); px(x, 7f, 1f, 1f, iris); px(x + 1f, 7f, 1f, 1f, iris) }
            else -> { px(x, 6f, 1f, 2f, Color.White); px(x, 7f, 1f, 1f, iris) }
        }
    }
    val rightVariant = if (cfg.eyes == 2) 1 else cfg.eyes
    eye(5f, cfg.eyes)
    eye(10f, rightVariant)
    // Mouth (y=9)
    when (cfg.mouth) {
        1 -> { px(7f, 9f, 2f, 1f, Color(0xFF7A2E2E)); px(7f, 10f, 2f, 1f, Color(0xFFFF8FA3)) }
        2 -> { px(7f, 9f, 2f, 1f, Color.White); px(7f, 10f, 2f, 1f, INK) }
        3 -> px(8f, 9f, 2f, 1f, INK)
        else -> px(7f, 9f, 2f, 1f, INK)
    }
    // Blush
    px(4f, 8f, 1f, 1f, Color(0xFFFF9DB0).copy(alpha = 0.8f))
    px(11f, 8f, 1f, 1f, Color(0xFFFF9DB0).copy(alpha = 0.8f))
    // Accessories (pixel-appropriate)
    when (cfg.accessory) {
        1, 2 -> {
            px(4f, 6f, 3f, 1f, INK); px(9f, 6f, 3f, 1f, INK); px(7f, 6f, 1f, 1f, INK)
            if (cfg.accessory == 2) { px(4f, 7f, 1f, 1f, INK); px(11f, 7f, 1f, 1f, INK) }
        }
        3 -> { px(11f, 3f, 1f, 1f, Color(0xFFFFC53D)); px(10f, 4f, 3f, 1f, Color(0xFFFFC53D)); px(11f, 5f, 1f, 1f, Color(0xFFFFC53D)) }
        4 -> { px(3f, 2f, 10f, 1f, cloth); px(3f, 5f, 1f, 3f, cloth); px(12f, 5f, 1f, 3f, cloth) }
        5 -> px(10f, 6f, 2f, 2f, INK)
        else -> Unit
    }
    // Headwear (pixel)
    when (cfg.headwear) {
        1 -> { px(3f, 1f, 10f, 2f, cloth); px(3f, 3f, 10f, 1f, shade(cloth, Color.Black, 0.15f)) }
        2 -> { px(3f, 1f, 10f, 2f, cloth); px(3f, 3f, 10f, 1f, Color.White.copy(alpha = 0.85f)); px(7f, 0f, 2f, 1f, Color.White) }
        3 -> { px(2f, 2f, 12f, 1f, cloth); px(2f, 3f, 2f, 8f, cloth); px(12f, 3f, 2f, 8f, cloth) }
        4 -> { px(8f, 1f, 1f, 2f, INK); px(8f, 0f, 1f, 1f, iris) }
        5 -> { px(11f, 2f, 2f, 2f, Color(0xFFFF8FAB)); px(11f, 2f, 1f, 1f, Color(0xFFFFC53D)) }
        else -> Unit
    }
}

// ---------------------------------------------------------------------------
// Robot
// ---------------------------------------------------------------------------

private fun DrawScope.drawRobot(m: FaceMetrics, cfg: AvatarConfig) {
    val metal = METAL_TONES[cfg.skin]
    val darkMetal = shade(metal, Color.Black, 0.28f)
    val neon = EYE_COLORS[cfg.eyeColor]
    val cloth = shade(metal, Color.Black, 0.12f)
    // Torso panel with chest core variants
    drawRoundRect(
        cloth,
        topLeft = Offset(m.cx - m.u * 0.27f, m.neckY + m.u * 0.03f),
        size = Size(m.u * 0.54f, m.u * 0.38f),
        cornerRadius = CornerRadius(m.u * 0.09f),
    )
    when (cfg.clothing) {
        1 -> { // core light
            drawCircle(neon.copy(alpha = 0.35f), m.u * 0.07f, Offset(m.cx, m.u * 0.8f))
            drawCircle(neon, m.u * 0.045f, Offset(m.cx, m.u * 0.8f))
        }
        2 -> listOf(0.76f, 0.83f, 0.9f).forEach { fy -> // vents
            drawRoundRect(darkMetal, topLeft = Offset(m.cx - m.u * 0.1f, m.u * fy), size = Size(m.u * 0.2f, m.u * 0.03f), cornerRadius = CornerRadius(m.u * 0.015f))
        }
        3 -> drawRoundRect( // light bar
            neon, topLeft = Offset(m.cx - m.u * 0.14f, m.u * 0.78f), size = Size(m.u * 0.28f, m.u * 0.045f), cornerRadius = CornerRadius(m.u * 0.02f),
        )
        4 -> listOf(-0.08f, 0f, 0.08f).forEach { dx -> // status dots
            drawCircle(neon, m.u * 0.02f, Offset(m.cx + m.u * dx, m.u * 0.82f))
        }
        else -> drawCircle(darkMetal, m.u * 0.055f, Offset(m.cx, m.u * 0.82f))
    }
    // Neck + bolts
    drawRect(darkMetal, topLeft = Offset(m.cx - m.u * 0.045f, m.chinY - m.u * 0.04f), size = Size(m.u * 0.09f, m.u * 0.07f))
    // Ear discs
    drawCircle(darkMetal, m.u * 0.055f, Offset(m.cx - m.u * 0.2f, m.headCy))
    drawCircle(darkMetal, m.u * 0.055f, Offset(m.cx + m.u * 0.2f, m.headCy))
    drawCircle(neon, m.u * 0.02f, Offset(m.cx - m.u * 0.2f, m.headCy))
    drawCircle(neon, m.u * 0.02f, Offset(m.cx + m.u * 0.2f, m.headCy))
    // Head shell + face screen
    val headW = m.u * 0.37f
    val headH = m.u * 0.35f
    val headTop = m.headCy - headH / 2
    drawRoundRect(metal, topLeft = Offset(m.cx - headW / 2, headTop), size = Size(headW, headH), cornerRadius = CornerRadius(m.u * 0.09f))
    drawRoundRect(
        shade(metal, Color.White, 0.35f),
        topLeft = Offset(m.cx - headW / 2, headTop), size = Size(headW, headH * 0.28f), cornerRadius = CornerRadius(m.u * 0.09f),
    )
    drawRoundRect(
        Color(0xFF10141C),
        topLeft = Offset(m.cx - headW * 0.4f, headTop + headH * 0.14f),
        size = Size(headW * 0.8f, headH * 0.68f),
        cornerRadius = CornerRadius(m.u * 0.06f),
    )
    val eyeY = headTop + headH * 0.42f
    val eyeDx = headW * 0.2f
    // Glowing eyes on the screen
    listOf(m.cx - eyeDx, m.cx + eyeDx).forEachIndexed { idx, ex ->
        val variant = when (cfg.eyes) { 2 -> if (idx == 0) 0 else 3; else -> cfg.eyes }
        when (variant) {
            1 -> drawArc(neon, 180f, 180f, false, topLeft = Offset(ex - m.u * 0.03f, eyeY - m.u * 0.03f), size = Size(m.u * 0.06f, m.u * 0.06f), style = Stroke(m.u * 0.012f, cap = StrokeCap.Round))
            3 -> drawRoundRect(neon, topLeft = Offset(ex - m.u * 0.032f, eyeY - m.u * 0.016f), size = Size(m.u * 0.064f, m.u * 0.032f), cornerRadius = CornerRadius(m.u * 0.016f))
            4 -> drawArc(neon.copy(alpha = 0.75f), 180f, 180f, false, topLeft = Offset(ex - m.u * 0.03f, eyeY - m.u * 0.026f), size = Size(m.u * 0.06f, m.u * 0.05f), style = Stroke(m.u * 0.01f, cap = StrokeCap.Round))
            5 -> { // heart eye
                drawCircle(neon, m.u * 0.016f, Offset(ex - m.u * 0.014f, eyeY - m.u * 0.008f))
                drawCircle(neon, m.u * 0.016f, Offset(ex + m.u * 0.014f, eyeY - m.u * 0.008f))
                drawPath(Path().apply {
                    moveTo(ex - m.u * 0.028f, eyeY - m.u * 0.002f)
                    lineTo(ex + m.u * 0.028f, eyeY - m.u * 0.002f)
                    lineTo(ex, eyeY + m.u * 0.034f)
                    close()
                }, neon)
            }
            else -> {
                drawCircle(neon.copy(alpha = 0.35f), m.u * 0.034f, Offset(ex, eyeY))
                drawCircle(neon, m.u * 0.02f, Offset(ex, eyeY))
                drawCircle(Color.White, m.u * 0.007f, Offset(ex - m.u * 0.007f, eyeY - m.u * 0.008f))
            }
        }
    }
    // LED mouth
    val mouthY = headTop + headH * 0.66f
    when (cfg.mouth) {
        1 -> drawRoundRect(neon, topLeft = Offset(m.cx - m.u * 0.035f, mouthY - m.u * 0.018f), size = Size(m.u * 0.07f, m.u * 0.036f), cornerRadius = CornerRadius(m.u * 0.018f))
        2 -> listOf(-0.03f, 0f, 0.03f).forEach { dx ->
            drawRoundRect(neon, topLeft = Offset(m.cx + m.u * dx - m.u * 0.006f, mouthY - m.u * 0.02f), size = Size(m.u * 0.012f, m.u * 0.04f), cornerRadius = CornerRadius(m.u * 0.006f))
        }
        3 -> listOf(-0.03f, 0f, 0.03f).forEach { dx ->
            drawCircle(neon, m.u * 0.008f, Offset(m.cx + m.u * dx, mouthY))
        }
        else -> for (i in 0..4) {
            val fx = -1f + i * 0.5f
            drawCircle(neon, m.u * 0.009f, Offset(m.cx + m.u * 0.045f * fx, mouthY + m.u * 0.012f * (1f - fx * fx)))
        }
    }
    // Hair index → head attachments
    val topY = headTop
    when (cfg.hair) {
        0 -> { drawLine(darkMetal, Offset(m.cx, topY), Offset(m.cx, topY - m.u * 0.07f), m.u * 0.014f, StrokeCap.Round); drawCircle(neon, m.u * 0.024f, Offset(m.cx, topY - m.u * 0.085f)) }
        1 -> listOf(-1f, 1f).forEach { dir ->
            drawLine(darkMetal, Offset(m.cx + m.u * 0.08f * dir, topY + m.u * 0.01f), Offset(m.cx + m.u * 0.13f * dir, topY - m.u * 0.06f), m.u * 0.012f, StrokeCap.Round)
            drawCircle(neon, m.u * 0.02f, Offset(m.cx + m.u * 0.13f * dir, topY - m.u * 0.06f))
        }
        2 -> drawRoundRect(darkMetal, topLeft = Offset(m.cx - m.u * 0.018f, topY - m.u * 0.09f), size = Size(m.u * 0.036f, m.u * 0.1f), cornerRadius = CornerRadius(m.u * 0.018f))
        3 -> drawArc(darkMetal, 180f, 180f, false, topLeft = Offset(m.cx - m.u * 0.07f, topY - m.u * 0.07f), size = Size(m.u * 0.14f, m.u * 0.1f), style = Stroke(m.u * 0.016f, cap = StrokeCap.Round))
        5 -> { // horns
            drawPath(Path().apply { moveTo(m.cx - m.u * 0.14f, topY + m.u * 0.02f); lineTo(m.cx - m.u * 0.17f, topY - m.u * 0.07f); lineTo(m.cx - m.u * 0.09f, topY - m.u * 0.01f); close() }, darkMetal)
            drawPath(Path().apply { moveTo(m.cx + m.u * 0.14f, topY + m.u * 0.02f); lineTo(m.cx + m.u * 0.17f, topY - m.u * 0.07f); lineTo(m.cx + m.u * 0.09f, topY - m.u * 0.01f); close() }, darkMetal)
        }
        6 -> drawRoundRect(metal, topLeft = Offset(m.cx - m.u * 0.19f, topY - m.u * 0.035f), size = Size(m.u * 0.38f, m.u * 0.04f), cornerRadius = CornerRadius(m.u * 0.02f))
        7 -> listOf(-0.06f, 0f, 0.06f).forEach { dx ->
            drawRoundRect(darkMetal, topLeft = Offset(m.cx + m.u * dx - m.u * 0.012f, topY - m.u * 0.045f), size = Size(m.u * 0.024f, m.u * 0.05f), cornerRadius = CornerRadius(m.u * 0.01f))
        }
        else -> drawRoundRect(neon, topLeft = Offset(m.cx - m.u * 0.08f, topY - m.u * 0.02f), size = Size(m.u * 0.16f, m.u * 0.022f), cornerRadius = CornerRadius(m.u * 0.011f))
    }
    // Accessory adaptations
    when (cfg.accessory) {
        1 -> drawCircle(neon, m.u * 0.045f, Offset(m.cx + eyeDx, eyeY), style = Stroke(m.u * 0.01f))
        3 -> drawPath(starPath(Offset(m.cx - headW * 0.28f, topY + headH * 0.1f), m.u * 0.03f, m.u * 0.014f), neon)
        4 -> { drawCircle(neon, m.u * 0.014f, Offset(m.cx - headW * 0.44f, headTop + headH * 0.3f)); drawCircle(neon, m.u * 0.014f, Offset(m.cx + headW * 0.44f, headTop + headH * 0.3f)) }
        5 -> drawRoundRect(neon.copy(alpha = 0.7f), topLeft = Offset(m.cx - headW * 0.46f, headTop + headH * 0.2f), size = Size(headW * 0.92f, m.u * 0.016f), cornerRadius = CornerRadius(m.u * 0.008f))
        else -> Unit
    }
    // Headwear as helmet accents
    when (cfg.headwear) {
        1 -> drawArc(metal, 180f, 180f, true, topLeft = Offset(m.cx - headW * 0.56f, topY - headH * 0.22f), size = Size(headW * 1.12f, headH * 0.7f))
        4 -> { drawLine(darkMetal, Offset(m.cx + headW * 0.4f, topY), Offset(m.cx + headW * 0.55f, topY - m.u * 0.1f), m.u * 0.012f, StrokeCap.Round); drawCircle(neon, m.u * 0.026f, Offset(m.cx + headW * 0.55f, topY - m.u * 0.1f)) }
        else -> Unit
    }
}

// ---------------------------------------------------------------------------
// Cyberpunk (neon on dark skin-tone base)
// ---------------------------------------------------------------------------

private fun DrawScope.drawCyberpunk(m: FaceMetrics, cfg: AvatarConfig) {
    val skin = shade(SKIN_TONES[cfg.skin], Color.Black, 0.12f)
    val neon = HAIR_COLORS[cfg.hairColor]
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    drawClothing(m, cfg, skin)
    // Neon piping on the jacket shoulders
    drawLine(neon, Offset(m.cx - m.u * 0.28f, m.neckY + m.u * 0.06f), Offset(m.cx - m.u * 0.1f, m.neckY + m.u * 0.02f), m.u * 0.008f, StrokeCap.Round)
    drawLine(neon, Offset(m.cx + m.u * 0.28f, m.neckY + m.u * 0.06f), Offset(m.cx + m.u * 0.1f, m.neckY + m.u * 0.02f), m.u * 0.008f, StrokeCap.Round)
    drawNeck(m, skin)
    // Choker
    drawRoundRect(Color(0xFF14161C), topLeft = Offset(m.cx - m.headR * 0.42f, m.neckY - m.u * 0.03f), size = Size(m.headR * 0.84f, m.u * 0.035f), cornerRadius = CornerRadius(m.u * 0.017f))
    drawCircle(neon, m.u * 0.012f, Offset(m.cx, m.neckY - m.u * 0.013f))
    // Head + neon rim
    drawCircle(skin, m.headR, Offset(m.cx, m.headCy))
    drawCircle(neon.copy(alpha = 0.85f), m.headR * 1.0f, Offset(m.cx, m.headCy), style = Stroke(m.u * 0.007f))
    // Forced neon mohawk (two-tone fin) + shaved side marking
    val hx = m.cx; val hy = m.headCy; val r = m.headR
    drawArc(shade(skin, Color.Black, 0.2f), 180f, 180f, false, topLeft = Offset(hx - r, hy - r), size = Size(r * 2, r * 2), style = Stroke(r * 0.2f, cap = StrokeCap.Round))
    val fin = Path().apply {
        moveTo(hx - r * 0.18f, hy - r * 0.72f)
        lineTo(hx - r * 0.26f, hy - r * 1.42f)
        lineTo(hx, hy - r * 1.05f)
        lineTo(hx + r * 0.14f, hy - r * 1.55f)
        lineTo(hx + r * 0.3f, hy - r * 1.08f)
        lineTo(hx + r * 0.34f, hy - r * 1.38f)
        lineTo(hx + r * 0.18f, hy - r * 0.72f)
        close()
    }
    drawPath(fin, neon)
    drawPath(Path().apply {
        moveTo(hx + r * 0.05f, hy - r * 1.02f)
        lineTo(hx + r * 0.14f, hy - r * 1.55f)
        lineTo(hx + r * 0.3f, hy - r * 1.08f)
        lineTo(hx + r * 0.22f, hy - r * 0.95f)
        close()
    }, shade(neon, Color.White, 0.35f))
    // Eyes: visor or geometric neon shapes
    val eyeY = m.eyeY
    if (cfg.eyes == 0) {
        drawRoundRect(
            Color(0xFF0B0E14),
            topLeft = Offset(hx - m.eyeDx - r * 0.3f, eyeY - r * 0.2f),
            size = Size(m.eyeDx * 2 + r * 0.6f, r * 0.4f),
            cornerRadius = CornerRadius(r * 0.2f),
        )
        drawLine(neon, Offset(hx - m.eyeDx - r * 0.18f, eyeY), Offset(hx + m.eyeDx + r * 0.18f, eyeY), m.u * 0.014f, StrokeCap.Round)
    } else {
        listOf(hx - m.eyeDx, hx + m.eyeDx).forEachIndexed { idx, ex ->
            val variant = when (cfg.eyes) { 2 -> if (idx == 0) 3 else 1; else -> cfg.eyes }
            when (variant) {
                1 -> drawArc(neon, 180f, 180f, false, topLeft = Offset(ex - r * 0.16f, eyeY - r * 0.2f), size = Size(r * 0.32f, r * 0.34f), style = Stroke(m.u * 0.012f, cap = StrokeCap.Round))
                4 -> { drawLine(neon, Offset(ex - r * 0.16f, eyeY - r * 0.05f), Offset(ex + r * 0.16f, eyeY - r * 0.05f), m.u * 0.012f, StrokeCap.Round); drawLine(neon.copy(alpha = 0.7f), Offset(ex - r * 0.13f, eyeY + r * 0.12f), Offset(ex + r * 0.13f, eyeY + r * 0.12f), m.u * 0.01f, StrokeCap.Round) }
                5 -> drawPath(hexPath(Offset(ex, eyeY), r * 0.2f), neon)
                else -> drawPath(Path().apply { // triangle eye
                    moveTo(ex, eyeY - r * 0.2f); lineTo(ex - r * 0.18f, eyeY + r * 0.14f); lineTo(ex + r * 0.18f, eyeY + r * 0.14f); close()
                }, neon)
            }
        }
    }
    // Circuit trace on the left cheek
    val trace = Path().apply {
        moveTo(hx - r * 0.52f, eyeY + r * 0.42f)
        lineTo(hx - r * 0.3f, eyeY + r * 0.42f)
        lineTo(hx - r * 0.3f, m.mouthY - r * 0.08f)
        lineTo(hx - r * 0.14f, m.mouthY - r * 0.08f)
    }
    drawPath(trace, neon.copy(alpha = 0.9f), style = Stroke(m.u * 0.008f, cap = StrokeCap.Round))
    drawCircle(neon, m.u * 0.011f, Offset(hx - r * 0.52f, eyeY + r * 0.42f))
    drawCircle(neon, m.u * 0.011f, Offset(hx - r * 0.14f, m.mouthY - r * 0.08f))
    // Neon mouth
    when (cfg.mouth) {
        1 -> drawOval(neon, topLeft = Offset(hx - r * 0.2f, m.mouthY - r * 0.1f), size = Size(r * 0.4f, r * 0.26f))
        3 -> drawLine(neon, Offset(hx - r * 0.12f, m.mouthY), Offset(hx + r * 0.24f, m.mouthY - r * 0.06f), m.u * 0.012f, StrokeCap.Round)
        else -> drawArc(neon, 20f, 140f, false, topLeft = Offset(hx - r * 0.24f, m.mouthY - r * 0.3f), size = Size(r * 0.48f, r * 0.55f), style = Stroke(m.u * 0.012f, cap = StrokeCap.Round))
    }
    // Accessories
    when (cfg.accessory) {
        1 -> { // HUD corner ticks around the right eye
            val ex = hx + m.eyeDx; val ey = eyeY; val s = r * 0.34f
            val tick = Stroke(m.u * 0.009f, cap = StrokeCap.Round)
            drawLine(neon, Offset(ex - s, ey - s * 0.5f), Offset(ex - s, ey - s), m.u * 0.009f, StrokeCap.Round)
            drawLine(neon, Offset(ex - s, ey - s), Offset(ex - s * 0.4f, ey - s), m.u * 0.009f, StrokeCap.Round)
            drawLine(neon, Offset(ex + s, ey + s * 0.5f), Offset(ex + s, ey + s), m.u * 0.009f, StrokeCap.Round)
            drawLine(neon, Offset(ex + s, ey + s), Offset(ex + s * 0.4f, ey + s), m.u * 0.009f, StrokeCap.Round)
            voidUnused(tick)
        }
        4 -> drawCircle(cloth, m.u * 0.02f, Offset(hx + r * 0.94f, eyeY + r * 0.1f))
        5 -> drawRoundRect(neon.copy(alpha = 0.85f), topLeft = Offset(hx - r * 0.62f, m.mouthY - r * 0.34f), size = Size(r * 0.3f, r * 0.12f), cornerRadius = CornerRadius(r * 0.06f))
        else -> Unit
    }
}

private fun voidUnused(@Suppress("UNUSED_PARAMETER") stroke: Stroke) = Unit

private fun hexPath(center: Offset, r: Float): Path = Path().apply {
    for (i in 0 until 6) {
        val a = (PI / 180.0) * (60.0 * i)
        val x = center.x + (r * cos(a)).toFloat()
        val y = center.y + (r * sin(a)).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

// ---------------------------------------------------------------------------
// Animal
// ---------------------------------------------------------------------------

private fun DrawScope.drawAnimal(m: FaceMetrics, cfg: AvatarConfig) {
    val fur = FUR_TONES[cfg.skin]
    val furDark = shade(fur, Color.Black, 0.16f)
    val cream = shade(fur, Color.White, 0.55f)
    val pink = Color(0xFFFFAFBC)
    val hx = m.cx; val hy = m.headCy; val r = m.headR
    val earColor = if (cfg.hair == 4) Color(0xFF2E2E33) else fur
    // Ears (behind head)
    when (cfg.hair) {
        0, 3 -> { // cat / fox triangles
            val big = cfg.hair == 3
            val eh = if (big) r * 0.62f else r * 0.48f
            drawPath(Path().apply { moveTo(hx - r * 0.88f, hy - r * 0.62f); lineTo(hx - r * 0.78f, hy - r * 0.62f - eh); lineTo(hx - r * 0.3f, hy - r * 0.82f); close() }, earColor)
            drawPath(Path().apply { moveTo(hx + r * 0.88f, hy - r * 0.62f); lineTo(hx + r * 0.78f, hy - r * 0.62f - eh); lineTo(hx + r * 0.3f, hy - r * 0.82f); close() }, earColor)
            drawPath(Path().apply { moveTo(hx - r * 0.74f, hy - r * 0.68f); lineTo(hx - r * 0.68f, hy - r * 0.68f - eh * 0.62f); lineTo(hx - r * 0.42f, hy - r * 0.8f); close() }, pink)
            drawPath(Path().apply { moveTo(hx + r * 0.74f, hy - r * 0.68f); lineTo(hx + r * 0.68f, hy - r * 0.68f - eh * 0.62f); lineTo(hx + r * 0.42f, hy - r * 0.8f); close() }, pink)
        }
        1, 4 -> { // bear / panda rounds
            drawCircle(earColor, r * 0.34f, Offset(hx - r * 0.72f, hy - r * 0.78f))
            drawCircle(earColor, r * 0.34f, Offset(hx + r * 0.72f, hy - r * 0.78f))
            drawCircle(if (cfg.hair == 4) Color(0xFF2E2E33) else pink, r * 0.18f, Offset(hx - r * 0.72f, hy - r * 0.78f))
            drawCircle(if (cfg.hair == 4) Color(0xFF2E2E33) else pink, r * 0.18f, Offset(hx + r * 0.72f, hy - r * 0.78f))
        }
        2 -> { // bunny long ears
            drawOval(earColor, topLeft = Offset(hx - r * 1.02f, hy - r * 1.95f), size = Size(r * 0.46f, r * 1.3f))
            drawOval(earColor, topLeft = Offset(hx + r * 0.56f, hy - r * 1.95f), size = Size(r * 0.46f, r * 1.3f))
            drawOval(pink, topLeft = Offset(hx - r * 0.92f, hy - r * 1.8f), size = Size(r * 0.26f, r * 1.0f))
            drawOval(pink, topLeft = Offset(hx + r * 0.66f, hy - r * 1.8f), size = Size(r * 0.26f, r * 1.0f))
        }
        5 -> { // dog floppy ears
            drawOval(furDark, topLeft = Offset(hx - r * 1.28f, hy - r * 0.72f), size = Size(r * 0.5f, r * 1.15f))
            drawOval(furDark, topLeft = Offset(hx + r * 0.78f, hy - r * 0.72f), size = Size(r * 0.5f, r * 1.15f))
        }
        6 -> { // deer antlers
            val antler = Color(0xFF8A6B48)
            listOf(-1f, 1f).forEach { dir ->
                val bx = hx + r * 0.52f * dir
                val by = hy - r * 0.8f
                drawLine(antler, Offset(bx, by), Offset(bx + r * 0.22f * dir, by - r * 0.55f), m.u * 0.018f, StrokeCap.Round)
                drawLine(antler, Offset(bx + r * 0.1f * dir, by - r * 0.28f), Offset(bx - r * 0.08f * dir, by - r * 0.42f), m.u * 0.014f, StrokeCap.Round)
                drawLine(antler, Offset(bx + r * 0.16f * dir, by - r * 0.42f), Offset(bx + r * 0.34f * dir, by - r * 0.5f), m.u * 0.014f, StrokeCap.Round)
            }
        }
        else -> { // tuft
            drawPath(Path().apply { moveTo(hx - r * 0.18f, hy - r * 0.92f); lineTo(hx - r * 0.1f, hy - r * 1.3f); lineTo(hx + r * 0.02f, hy - r * 0.95f); close() }, furDark)
            drawPath(Path().apply { moveTo(hx + r * 0.05f, hy - r * 0.95f); lineTo(hx + r * 0.16f, hy - r * 1.28f); lineTo(hx + r * 0.24f, hy - r * 0.9f); close() }, furDark)
        }
    }
    // Body sweater + collar
    drawRoundRect(
        CLOTHING_COLORS[cfg.clothingColor],
        topLeft = Offset(hx - m.u * 0.28f, m.neckY + m.u * 0.02f),
        size = Size(m.u * 0.56f, m.u * 0.4f),
        cornerRadius = CornerRadius(m.u * 0.12f),
    )
    drawOval(cream, topLeft = Offset(hx - r * 0.55f, m.neckY + m.u * 0.04f), size = Size(r * 1.1f, m.u * 0.16f))
    // Head
    drawCircle(fur, r, Offset(hx, hy))
    if (cfg.hair == 4) { // panda eye patches
        drawOval(Color(0xFF2E2E33), topLeft = Offset(hx - m.eyeDx - r * 0.24f, m.eyeY - r * 0.3f), size = Size(r * 0.48f, r * 0.6f))
        drawOval(Color(0xFF2E2E33), topLeft = Offset(hx + m.eyeDx - r * 0.24f, m.eyeY - r * 0.3f), size = Size(r * 0.48f, r * 0.6f))
    }
    if (cfg.hair == 3) { // fox white cheeks
        drawOval(cream, topLeft = Offset(hx - r * 0.92f, hy + r * 0.18f), size = Size(r * 0.55f, r * 0.6f))
        drawOval(cream, topLeft = Offset(hx + r * 0.37f, hy + r * 0.18f), size = Size(r * 0.55f, r * 0.6f))
    }
    // Muzzle + nose
    drawOval(cream, topLeft = Offset(hx - r * 0.58f, m.mouthY - r * 0.22f), size = Size(r * 1.16f, r * 0.68f))
    drawOval(Color(0xFF8A4B5C), topLeft = Offset(hx - r * 0.16f, m.mouthY - r * 0.2f), size = Size(r * 0.32f, r * 0.22f))
    // Mouth (cat omega by default)
    when (cfg.mouth) {
        1 -> drawOval(Color(0xFF7A2E2E), topLeft = Offset(hx - r * 0.13f, m.mouthY + r * 0.08f), size = Size(r * 0.26f, r * 0.2f))
        2 -> drawRoundRect(Color.White, topLeft = Offset(hx - r * 0.2f, m.mouthY + r * 0.06f), size = Size(r * 0.4f, r * 0.2f), cornerRadius = CornerRadius(r * 0.08f))
        else -> {
            val stroke = Stroke(m.u * 0.01f, cap = StrokeCap.Round)
            drawArc(INK, 15f, 150f, false, topLeft = Offset(hx - r * 0.3f, m.mouthY - r * 0.12f), size = Size(r * 0.3f, r * 0.3f), style = stroke)
            drawArc(INK, 15f, 150f, false, topLeft = Offset(hx, m.mouthY - r * 0.12f), size = Size(r * 0.3f, r * 0.3f), style = stroke)
        }
    }
    drawEyes(m, cfg)
    drawBlush(m)
    // Whiskers
    val whisker = INK.copy(alpha = 0.5f)
    listOf(-1f, 1f).forEach { dir ->
        drawLine(whisker, Offset(hx + r * 0.5f * dir, m.mouthY - r * 0.05f), Offset(hx + r * 1.05f * dir, m.mouthY - r * 0.14f), m.u * 0.007f, StrokeCap.Round)
        drawLine(whisker, Offset(hx + r * 0.52f * dir, m.mouthY + r * 0.08f), Offset(hx + r * 1.02f * dir, m.mouthY + r * 0.12f), m.u * 0.007f, StrokeCap.Round)
    }
    // Accessory adaptations: bow / flower / bell / star
    when (cfg.accessory) {
        1 -> { // bow at right ear
            val c = CLOTHING_COLORS[cfg.clothingColor]
            val bx = hx + r * 0.78f; val by = hy - r * 0.82f
            drawPath(Path().apply { moveTo(bx, by); lineTo(bx - r * 0.34f, by - r * 0.2f); lineTo(bx - r * 0.34f, by + r * 0.16f); close() }, c)
            drawPath(Path().apply { moveTo(bx, by); lineTo(bx + r * 0.34f, by - r * 0.2f); lineTo(bx + r * 0.34f, by + r * 0.16f); close() }, c)
            drawCircle(shade(c, Color.Black, 0.15f), r * 0.11f, Offset(bx, by))
        }
        3 -> drawPath(starPath(Offset(hx - r * 0.66f, hy - r * 0.52f), r * 0.2f, r * 0.09f), Color(0xFFFFC53D))
        4 -> { // bell collar
            drawCircle(Color(0xFFFFC53D), m.u * 0.03f, Offset(hx, m.neckY + m.u * 0.045f))
            drawCircle(shade(fur, Color.Black, 0.3f), m.u * 0.01f, Offset(hx, m.neckY + m.u * 0.055f))
        }
        else -> Unit
    }
    // Small headwear that sits between the ears
    if (cfg.headwear == 5) {
        val fc = Offset(hx + r * 0.55f, hy - r * 0.95f)
        for (i in 0..4) {
            val a = PI * 2 * i / 5.0 - PI / 2
            drawCircle(pink, r * 0.15f, Offset(fc.x + (r * 0.17f * cos(a)).toFloat(), fc.y + (r * 0.17f * sin(a)).toFloat()))
        }
        drawCircle(Color(0xFFFFC53D), r * 0.11f, fc)
    } else if (cfg.headwear == 2) {
        val c = CLOTHING_COLORS[cfg.clothingColor]
        drawArc(c, 180f, 180f, true, topLeft = Offset(hx - r * 0.52f, hy - r * 1.18f), size = Size(r * 1.04f, r * 0.95f))
        drawCircle(Color.White.copy(alpha = 0.9f), r * 0.14f, Offset(hx, hy - r * 1.2f))
    }
}

// ---------------------------------------------------------------------------
// Astronaut
// ---------------------------------------------------------------------------

private fun DrawScope.drawAstronaut(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx; val hy = m.headCy; val r = m.headR
    val suit = Color(0xFFE8ECF2)
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    // Suit body + chest pack
    drawRoundRect(suit, topLeft = Offset(hx - m.u * 0.28f, m.neckY + m.u * 0.01f), size = Size(m.u * 0.56f, m.u * 0.4f), cornerRadius = CornerRadius(m.u * 0.11f))
    drawRoundRect(shade(suit, Color.Black, 0.12f), topLeft = Offset(hx - m.u * 0.28f, m.neckY + m.u * 0.01f), size = Size(m.u * 0.56f, m.u * 0.1f), cornerRadius = CornerRadius(m.u * 0.08f))
    drawRoundRect(cloth, topLeft = Offset(hx - m.u * 0.11f, m.u * 0.76f), size = Size(m.u * 0.22f, m.u * 0.15f), cornerRadius = CornerRadius(m.u * 0.03f))
    drawCircle(Color.White, m.u * 0.016f, Offset(hx - m.u * 0.05f, m.u * 0.82f))
    drawCircle(Color(0xFFFF5E5E), m.u * 0.016f, Offset(hx + m.u * 0.02f, m.u * 0.82f))
    drawCircle(Color(0xFF5EE07A), m.u * 0.016f, Offset(hx + m.u * 0.07f, m.u * 0.82f))
    // Chest flag patch
    drawRoundRect(Color.White, topLeft = Offset(hx + m.u * 0.16f, m.u * 0.77f), size = Size(m.u * 0.09f, m.u * 0.06f), cornerRadius = CornerRadius(m.u * 0.012f))
    drawRect(EYE_COLORS[cfg.eyeColor], topLeft = Offset(hx + m.u * 0.16f, m.u * 0.77f), size = Size(m.u * 0.04f, m.u * 0.03f))
    // Neck ring
    drawOval(Color(0xFFB9C2CF), topLeft = Offset(hx - r * 0.85f, hy + r * 1.12f), size = Size(r * 1.7f, r * 0.42f))
    // Helmet shell + glass
    val helmetR = r * 1.38f
    drawCircle(
        brush = Brush.linearGradient(listOf(Color(0xFFF4F7FB), Color(0xFFC3CEDD)), start = Offset(hx, hy - helmetR), end = Offset(hx, hy + helmetR)),
        radius = helmetR, center = Offset(hx, hy),
    )
    drawCircle(shade(Color(0xFFC3CEDD), Color.Black, 0.15f), helmetR, Offset(hx, hy), style = Stroke(m.u * 0.012f))
    val glassR = r * 1.14f
    drawCircle(
        brush = Brush.linearGradient(listOf(Color(0xFF2F6FB2), Color(0xFF16264A)), start = Offset(hx - glassR, hy - glassR), end = Offset(hx + glassR, hy + glassR)),
        radius = glassR, center = Offset(hx, hy),
    )
    // Face inside the visor
    val skin = SKIN_TONES[cfg.skin]
    val faceR = r * 0.68f
    val faceCy = hy + r * 0.12f
    drawCircle(skin, faceR, Offset(hx, faceCy))
    // Mini hair cap inside
    drawOval(HAIR_COLORS[cfg.hairColor], topLeft = Offset(hx - faceR * 1.02f, faceCy - faceR * 1.2f), size = Size(faceR * 2.04f, faceR * (if (cfg.hair == 2) 1.35f else 0.95f)))
    // Mini features
    val mEyeDx = faceR * 0.42f
    val mEyeY = faceCy - faceR * 0.05f
    val iris = EYE_COLORS[cfg.eyeColor]
    listOf(hx - mEyeDx, hx + mEyeDx).forEachIndexed { idx, ex ->
        val variant = when (cfg.eyes) { 2 -> if (idx == 0) 0 else 1; else -> cfg.eyes }
        when (variant) {
            1 -> drawArc(INK, 180f, 180f, false, topLeft = Offset(ex - faceR * 0.14f, mEyeY - faceR * 0.14f), size = Size(faceR * 0.28f, faceR * 0.26f), style = Stroke(m.u * 0.009f, cap = StrokeCap.Round))
            3 -> drawCircle(INK, faceR * 0.07f, Offset(ex, mEyeY))
            else -> {
                drawOval(Color.White, topLeft = Offset(ex - faceR * 0.13f, mEyeY - faceR * 0.19f), size = Size(faceR * 0.26f, faceR * 0.38f))
                drawCircle(iris, faceR * 0.11f, Offset(ex, mEyeY))
                drawCircle(INK, faceR * 0.05f, Offset(ex, mEyeY))
            }
        }
    }
    drawArc(INK, 15f, 150f, false, topLeft = Offset(hx - faceR * 0.2f, faceCy + faceR * 0.08f), size = Size(faceR * 0.4f, faceR * 0.36f), style = Stroke(m.u * 0.009f, cap = StrokeCap.Round))
    // Glass highlight
    drawOval(Color.White.copy(alpha = 0.32f), topLeft = Offset(hx - glassR * 0.82f, hy - glassR * 0.78f), size = Size(glassR * 0.55f, glassR * 0.3f))
    // Helmet details: side lamps, top stripe, patch/antenna
    listOf(-1f, 1f).forEach { dir ->
        drawCircle(Color(0xFF9AA7B8), m.u * 0.026f, Offset(hx + helmetR * 0.98f * dir, hy - r * 0.25f))
        drawCircle(Color(0xFFFFE27A), m.u * 0.014f, Offset(hx + helmetR * 0.98f * dir, hy - r * 0.25f))
    }
    drawArc(cloth, 200f, 140f, false, topLeft = Offset(hx - helmetR, hy - helmetR), size = Size(helmetR * 2, helmetR * 2), style = Stroke(m.u * 0.028f, cap = StrokeCap.Round))
    when (cfg.accessory) {
        3 -> drawPath(starPath(Offset(hx - helmetR * 0.62f, hy - helmetR * 0.55f), m.u * 0.032f, m.u * 0.015f), cloth)
        4 -> drawLine(Color(0xFF5A6675), Offset(hx + helmetR * 0.7f, hy + r * 0.55f), Offset(hx + faceR * 0.5f, faceCy + faceR * 0.32f), m.u * 0.014f, StrokeCap.Round)
        5 -> drawCircle(cloth, m.u * 0.03f, Offset(hx - helmetR * 0.62f, hy - helmetR * 0.55f))
        else -> Unit
    }
    if (cfg.headwear == 4) {
        val tip = Offset(hx + helmetR * 0.55f, hy - helmetR * 1.28f)
        drawLine(Color(0xFF5A6675), Offset(hx + helmetR * 0.45f, hy - helmetR * 0.92f), tip, m.u * 0.014f, StrokeCap.Round)
        drawCircle(EYE_COLORS[cfg.eyeColor], m.u * 0.024f, tip)
    }
    if (cfg.headwear == 1) {
        drawCircle(cloth, m.u * 0.035f, Offset(hx, hy - helmetR * 0.99f))
    }
}

// ---------------------------------------------------------------------------
// Geometric (faceted octagon head)
// ---------------------------------------------------------------------------

private fun DrawScope.drawGeometric(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx; val hy = m.headCy; val r = m.headR * 1.08f
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    val skin = SKIN_TONES[cfg.skin]
    // Body: angular trapezoid
    drawPath(Path().apply {
        moveTo(hx - r * 0.7f, m.neckY + m.u * 0.02f)
        lineTo(hx + r * 0.7f, m.neckY + m.u * 0.02f)
        lineTo(hx + m.u * 0.3f, m.u)
        lineTo(hx - m.u * 0.3f, m.u)
        close()
    }, cloth)
    drawPath(Path().apply {
        moveTo(hx, m.neckY + m.u * 0.02f)
        lineTo(hx + r * 0.7f, m.neckY + m.u * 0.02f)
        lineTo(hx + m.u * 0.3f, m.u)
        lineTo(hx, m.u)
        close()
    }, shade(cloth, Color.Black, 0.14f))
    // Octagon head with facets
    val corners = (0 until 8).map { i ->
        val a = (PI / 180.0) * (22.5 + i * 45.0)
        Offset(hx + (r * cos(a)).toFloat(), hy + (r * sin(a)).toFloat())
    }
    val center = Offset(hx, hy)
    for (i in 0 until 8) {
        val a = corners[i]
        val b = corners[(i + 1) % 8]
        val facet = when (i % 4) {
            0 -> shade(skin, Color.White, 0.16f)
            1 -> skin
            2 -> shade(skin, Color.Black, 0.1f)
            else -> shade(skin, Color.Black, 0.2f)
        }
        drawPath(Path().apply { moveTo(center.x, center.y); lineTo(a.x, a.y); lineTo(b.x, b.y); close() }, facet)
    }
    drawPath(Path().apply {
        corners.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
        close()
    }, INK.copy(alpha = 0.55f), style = Stroke(m.u * 0.008f))
    // Crown spikes by hair index (clothing colour)
    val crown = shade(cloth, Color.Black, 0.05f)
    when (cfg.hair) {
        0 -> listOf(-0.5f, -0.17f, 0.17f, 0.5f).forEach { dx ->
            drawPath(Path().apply {
                moveTo(hx + r * dx - r * 0.16f, hy - r * 0.82f)
                lineTo(hx + r * dx, hy - r * 1.32f)
                lineTo(hx + r * dx + r * 0.16f, hy - r * 0.82f)
                close()
            }, crown)
        }
        2 -> drawPath(Path().apply { // flat-top block
            moveTo(hx - r * 0.62f, hy - r * 0.78f)
            lineTo(hx + r * 0.62f, hy - r * 0.78f)
            lineTo(hx + r * 0.55f, hy - r * 1.12f)
            lineTo(hx - r * 0.55f, hy - r * 1.12f)
            close()
        }, crown)
        5 -> drawPath(Path().apply { // centre fin
            moveTo(hx - r * 0.14f, hy - r * 0.85f)
            lineTo(hx, hy - r * 1.45f)
            lineTo(hx + r * 0.14f, hy - r * 0.85f)
            close()
        }, crown)
        6 -> drawCircle(crown, r * 0.22f, Offset(hx, hy - r * 1.05f))
        else -> Unit
    }
    // Angular features
    val eyeY = hy - r * 0.06f
    listOf(hx - m.eyeDx, hx + m.eyeDx).forEachIndexed { idx, ex ->
        val variant = when (cfg.eyes) { 2 -> if (idx == 0) 3 else 1; else -> cfg.eyes }
        when (variant) {
            1 -> drawArc(INK, 180f, 180f, false, topLeft = Offset(ex - r * 0.15f, eyeY - r * 0.16f), size = Size(r * 0.3f, r * 0.3f), style = Stroke(m.u * 0.011f, cap = StrokeCap.Round))
            3 -> drawCircle(INK, r * 0.07f, Offset(ex, eyeY))
            5 -> drawPath(Path().apply { moveTo(ex, eyeY - r * 0.18f); lineTo(ex - r * 0.16f, eyeY + r * 0.12f); lineTo(ex + r * 0.16f, eyeY + r * 0.12f); close() }, EYE_COLORS[cfg.eyeColor])
            else -> {
                drawOval(Color.White, topLeft = Offset(ex - r * 0.14f, eyeY - r * 0.2f), size = Size(r * 0.28f, r * 0.4f))
                drawCircle(EYE_COLORS[cfg.eyeColor], r * 0.09f, Offset(ex, eyeY))
                drawCircle(INK, r * 0.045f, Offset(ex, eyeY))
            }
        }
    }
    drawLine(INK, Offset(hx - r * 0.2f, hy + r * 0.38f), Offset(hx + r * 0.2f, hy + r * 0.38f), m.u * 0.011f, StrokeCap.Round)
    // Monocle / earring accessories
    if (cfg.accessory == 1) {
        drawCircle(Color(0xFFC9A227), r * 0.3f, Offset(hx + m.eyeDx, eyeY), style = Stroke(m.u * 0.01f))
        drawLine(Color(0xFFC9A227), Offset(hx + m.eyeDx + r * 0.2f, eyeY + r * 0.22f), Offset(hx + r * 0.55f, hy + r * 0.75f), m.u * 0.008f)
    }
    if (cfg.accessory == 3) {
        drawCircle(Color(0xFFC9A227), r * 0.06f, Offset(hx - r * 0.98f, hy + r * 0.3f))
    }
    // Halo / party hat headwear
    when (cfg.headwear) {
        1 -> {
            drawPath(Path().apply {
                moveTo(hx - r * 0.3f, hy - r * 0.95f)
                lineTo(hx + r * 0.1f, hy - r * 1.55f)
                lineTo(hx + r * 0.42f, hy - r * 0.9f)
                close()
            }, cloth)
            drawCircle(Color.White, r * 0.11f, Offset(hx + r * 0.1f, hy - r * 1.55f))
        }
        4 -> drawOval(Color(0xFFFFC53D), topLeft = Offset(hx - r * 0.55f, hy - r * 1.5f), size = Size(r * 1.1f, r * 0.3f), style = Stroke(m.u * 0.014f))
        else -> Unit
    }
}

// ---------------------------------------------------------------------------
// Gradient (soft dreamy blob face)
// ---------------------------------------------------------------------------

private fun DrawScope.drawGradient(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx; val hy = m.headCy; val r = m.headR
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    drawOval(
        brush = Brush.linearGradient(listOf(cloth, shade(cloth, Color.Black, 0.25f)), start = Offset(hx, m.neckY), end = Offset(hx, m.u)),
        topLeft = Offset(hx - m.u * 0.3f, m.neckY - m.u * 0.04f),
        size = Size(m.u * 0.6f, m.u * 0.45f),
    )
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(SKIN_TONES[cfg.skin], HAIR_COLORS[cfg.hairColor]),
            center = Offset(hx, hy - r * 0.35f),
            radius = r * 1.6f,
        ),
        radius = r, center = Offset(hx, hy),
    )
    // Hair band varies subtly with the hair index
    val hairC = HAIR_COLORS[cfg.hairColor]
    val bandWidth = when (cfg.hair) { 5 -> r * 0.3f; 7 -> r * 0.55f; else -> r * 0.42f }
    drawArc(
        hairC.copy(alpha = 0.75f), 185f, 170f, false,
        topLeft = Offset(hx - r, hy - r),
        size = Size(r * 2, r * 2),
        style = Stroke(bandWidth, cap = StrokeCap.Round),
    )
    if (cfg.hair == 4) drawCircle(hairC.copy(alpha = 0.8f), r * 0.3f, Offset(hx, hy - r * 1.18f))
    if (cfg.hair == 6) listOf(-0.5f, 0f, 0.5f).forEach { dx ->
        drawCircle(hairC.copy(alpha = 0.8f), r * 0.24f, Offset(hx + r * dx, hy - r * 0.95f))
    }
    drawEyes(m, cfg, ink = INK.copy(alpha = 0.75f))
    drawMouth(m, cfg, ink = INK.copy(alpha = 0.75f))
    drawBlush(m, Color(0xFFFFB3C7).copy(alpha = 0.7f))
    if (cfg.accessory == 4) { // halo instead of headphones
        drawOval(Color(0xFFFFC53D), topLeft = Offset(hx - r * 0.62f, hy - r * 1.5f), size = Size(r * 1.24f, r * 0.34f), style = Stroke(m.u * 0.016f))
    }
    if (cfg.headwear == 4) {
        drawSparkle(Offset(hx + r * 0.8f, hy - r * 1.15f), r * 0.2f, Color.White.copy(alpha = 0.9f))
    }
}

// ---------------------------------------------------------------------------
// Abstract (poster shapes)
// ---------------------------------------------------------------------------

private fun DrawScope.drawAbstract(m: FaceMetrics, cfg: AvatarConfig) {
    val hx = m.cx; val hy = m.headCy; val r = m.headR
    val skin = SKIN_TONES[cfg.skin]
    val hairC = HAIR_COLORS[cfg.hairColor]
    val cloth = CLOTHING_COLORS[cfg.clothingColor]
    // Composition: overlapping discs, donut arc, triangle, half-disc base
    drawCircle(hairC.copy(alpha = 0.88f), r * 0.78f, Offset(hx + r * 0.62f, hy - r * 0.5f))
    drawCircle(skin, r * 1.12f, Offset(hx - r * 0.25f, hy + r * 0.05f))
    drawArc(
        cloth, 200f, 240f, false,
        topLeft = Offset(hx - r * 0.55f, hy - r * 0.5f),
        size = Size(r * 1.5f, r * 1.5f),
        style = Stroke(r * 0.3f, cap = StrokeCap.Round),
    )
    drawPath(Path().apply {
        moveTo(hx + r * 0.85f, hy + r * 0.75f)
        lineTo(hx + r * 1.45f, hy + r * 0.75f)
        lineTo(hx + r * 1.15f, hy + r * 0.25f)
        close()
    }, Color(0xFFFFC53D))
    drawArc(cloth.copy(alpha = 0.9f), 0f, 180f, true, topLeft = Offset(hx - m.u * 0.3f, m.u * 0.78f), size = Size(m.u * 0.6f, m.u * 0.3f))
    // Floating features
    val eyeY = hy - r * 0.1f
    listOf(hx - r * 0.55f, hx + r * 0.15f).forEachIndexed { idx, ex ->
        val variant = when (cfg.eyes) { 2 -> if (idx == 0) 3 else 5; else -> cfg.eyes }
        when (variant) {
            1 -> drawArc(INK, 180f, 180f, false, topLeft = Offset(ex - r * 0.17f, eyeY - r * 0.18f), size = Size(r * 0.34f, r * 0.34f), style = Stroke(m.u * 0.014f, cap = StrokeCap.Round))
            3 -> drawCircle(INK, r * 0.11f, Offset(ex, eyeY))
            4 -> { drawArc(INK, 180f, 180f, false, topLeft = Offset(ex - r * 0.17f, eyeY - r * 0.16f), size = Size(r * 0.34f, r * 0.3f), style = Stroke(m.u * 0.013f, cap = StrokeCap.Round)) }
            5 -> drawPath(starPath(Offset(ex, eyeY), r * 0.2f, r * 0.09f, points = 5), cloth)
            else -> {
                drawCircle(INK, r * 0.16f, Offset(ex, eyeY))
                drawCircle(Color.White, r * 0.055f, Offset(ex - r * 0.05f, eyeY - r * 0.06f))
            }
        }
    }
    drawArc(INK, 20f, 140f, false, topLeft = Offset(hx - r * 0.35f, hy + r * 0.18f), size = Size(r * 0.55f, r * 0.48f), style = Stroke(m.u * 0.014f, cap = StrokeCap.Round))
    if (cfg.accessory == 3) {
        drawSparkle(Offset(hx + r * 1.15f, hy - r * 0.95f), r * 0.22f, Color.White.copy(alpha = 0.95f))
    }
    if (cfg.accessory == 1) {
        val gr = r * 0.3f
        drawCircle(INK, gr, Offset(hx - r * 0.55f, eyeY), style = Stroke(m.u * 0.01f))
        drawCircle(INK, gr, Offset(hx + r * 0.15f, eyeY), style = Stroke(m.u * 0.01f))
    }
}
