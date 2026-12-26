package com.aegisvault.app.ui.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Bundled-asset bitmap loading: sampled decode off the main thread with a
 * small in-memory LRU. Assets are WebP in `assets/avatar/base/`; pack
 * assets later resolve through the same [BaseAvatarAsset.assetPath]
 * indirection (installed-pack files) without renderer changes.
 */
object AvatarAssetLoader {
    private const val CACHE_MAX = 40
    private val cache = object : LinkedHashMap<String, ImageBitmap>(CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>) =
            size > CACHE_MAX
    }

    fun cached(asset: BaseAvatarAsset): ImageBitmap? = synchronized(cache) { cache[asset.id] }

    /** Blocking sampled decode — call from IO. Null when the asset is missing/corrupt. */
    fun load(context: Context, asset: BaseAvatarAsset, maxDim: Int = 512): ImageBitmap? {
        cached(asset)?.let { return it }
        val bitmap = runCatching {
            context.assets.open(asset.assetPath).use { input ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(input, null, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                context.assets.open(asset.assetPath).use { again ->
                    BitmapFactory.decodeStream(again, null, opts)
                }
            }
        }.getOrNull() ?: return null
        val image = bitmap.asImageBitmap()
        synchronized(cache) { cache[asset.id] = image }
        return image
    }

    /** Full-size decode for export (512px source; scaled by caller). */
    fun loadBitmap(context: Context, asset: BaseAvatarAsset): Bitmap? {
        return runCatching {
            context.assets.open(asset.assetPath).use { BitmapFactory.decodeStream(it) }
        }.getOrNull()
    }
}

@Composable
fun rememberBaseAvatar(asset: BaseAvatarAsset?, maxDim: Int = 512): ImageBitmap? {
    val context = LocalContext.current
    if (asset == null) return null
    AvatarAssetLoader.cached(asset)?.let { return it }
    val state = produceState<ImageBitmap?>(null, asset.id, maxDim) {
        value = withContext(Dispatchers.IO) { AvatarAssetLoader.load(context, asset, maxDim) }
    }
    return state.value
}

/**
 * Avatar Universe renderer: layered background → base image (or custom
 * photo) → optional effect overlay → decorative frame.
 *
 * Colour presets retint tintable backgrounds, frames and effect tint;
 * base artwork is never recoloured. Effects render statically in this
 * stage (animated variants are capability-flagged per effect and arrive
 * only on surfaces that support them; reduced-motion is therefore
 * respected by construction).
 */
@Composable
fun UniverseAvatar(
    config: AvatarUniverseConfig,
    customBitmap: ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    val base = AvatarCatalogs.base(config.baseAvatarId)
    val background = AvatarCatalogs.background(config.backgroundId)
    val frame = AvatarCatalogs.frame(config.frameId)
    val preset = AvatarCatalogs.color(config.colorPresetId)
    val effect = if (config.effectEnabled) AvatarCatalogs.effect(config.effectId) else null
    val baseBitmap = rememberBaseAvatar(base)

    Box(modifier = modifier) {
        // Background layer.
        val bgColors = when {
            background == null || background.kind == BackgroundKind.TRANSPARENT -> null
            preset != null && background.tintable -> preset.colors.map { it.toComposeColor() }
            else -> background.colors.map { it.toComposeColor() }
        }
        if (bgColors != null && background != null) {
            val brush = when (background.kind) {
                BackgroundKind.RADIAL -> Brush.radialGradient(bgColors)
                BackgroundKind.DIAGONAL -> Brush.linearGradient(
                    bgColors, start = Offset.Zero, end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
                )
                else -> Brush.linearGradient(bgColors)
            }
            Box(modifier = Modifier.fillMaxSize().background(brush))
        }

        // Base image layer (custom photo wins, as in the classic editor).
        val shown = customBitmap ?: baseBitmap
        if (shown != null) {
            Image(
                bitmap = shown,
                contentDescription = base?.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Face, contentDescription = "Avatar unavailable")
            }
        }

        // Effect overlay.
        if (effect != null) {
            Canvas(modifier = Modifier.fillMaxSize()) { drawEffect(effect) }
        }

        // Frame overlay.
        if (frame != null) {
            val frameColors = (preset?.colors ?: frame.colors).map { it.toComposeColor() }
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawFrame(frame, frameColors)
            }
        }
    }
}

private fun Long.toComposeColor(): Color = Color(this.toULong())

private fun effectTint(effect: EffectDef): Color {
    val baseHue = when (effect.type) {
        EffectType.NEON_GLOW, EffectType.DIGITAL_RAIN -> 190f
        EffectType.FIRE_AURA -> 24f
        EffectType.ICE_AURA -> 200f
        EffectType.COSMIC_PARTICLES, EffectType.MAGICAL_AURA -> 270f
        EffectType.ELECTRIC_ENERGY -> 55f
        EffectType.GLITCH -> 315f
        EffectType.SOFT_GLOW, EffectType.HOLOGRAPHIC_SHIMMER, EffectType.METALLIC_SHINE -> 45f
        else -> 45f
    }
    val argb = hslToArgb(baseHue + effect.hueShift, 90f, 65f)
    return Color(argb.toULong())
}

private fun DrawScope.drawFrame(frame: FrameDef, colors: List<Color>) {
    val u = size.minDimension
    if (u <= 0f || colors.isEmpty()) return
    val brush = Brush.linearGradient(colors)
    val w = (u * frame.widthFraction).coerceAtLeast(1.5f)
    val inset = w / 2f
    fun strokeCircle(insetPx: Float, widthPx: Float) {
        drawCircle(
            brush = brush,
            radius = u / 2f - insetPx,
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = widthPx),
        )
    }
    fun strokeRounded(insetPx: Float, widthPx: Float) {
        drawRoundRect(
            brush = brush,
            topLeft = Offset(insetPx, insetPx),
            size = Size(size.width - insetPx * 2f, size.height - insetPx * 2f),
            cornerRadius = CornerRadius(u * 0.18f, u * 0.18f),
            style = Stroke(width = widthPx),
        )
    }
    when (frame.shape) {
        FrameShape.CIRCLE -> strokeCircle(inset, w)
        FrameShape.ROUNDED_SQUARE -> strokeRounded(inset, w)
        FrameShape.CIRCLE_DOUBLE -> { strokeCircle(inset, w); strokeCircle(inset + w * 2.4f, w * 0.55f) }
        FrameShape.ROUNDED_DOUBLE -> { strokeRounded(inset, w); strokeRounded(inset + w * 2.4f, w * 0.55f) }
    }
    if (frame.cornerDots) {
        val tint = colors.first()
        val dotR = w * 0.85f
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = u / 2f - inset
        val corners = when (frame.shape) {
            FrameShape.CIRCLE, FrameShape.CIRCLE_DOUBLE -> listOf(45f, 135f, 225f, 315f).map { deg ->
                val rad = Math.toRadians(deg.toDouble())
                Offset(cx + (r * cos(rad)).toFloat(), cy + (r * sin(rad)).toFloat())
            }
            else -> listOf(
                Offset(inset, inset), Offset(size.width - inset, inset),
                Offset(inset, size.height - inset), Offset(size.width - inset, size.height - inset),
            )
        }
        corners.forEach { drawCircle(tint, dotR, it) }
    }
}

private fun DrawScope.drawEffect(effect: EffectDef) {
    val u = size.minDimension
    if (u <= 0f) return
    val tint = effectTint(effect)
    val intensity = effect.intensity
    val rnd = Random(effect.id.hashCode())
    val scale = effect.particleScale
    when (effect.type) {
        EffectType.SOFT_GLOW -> {
            drawRect(
                brush = Brush.radialGradient(
                    listOf(Color.Transparent, tint.copy(alpha = 0.40f * intensity)),
                ),
            )
        }
        EffectType.NEON_GLOW -> {
            val w = u * 0.018f * scale
            drawRoundRect(
                tint.copy(alpha = 0.35f * intensity), topLeft = Offset(w, w),
                size = Size(size.width - w * 2f, size.height - w * 2f),
                cornerRadius = CornerRadius(u * 0.16f, u * 0.16f), style = Stroke(w * 2.4f),
            )
            drawRoundRect(
                tint.copy(alpha = 0.95f * intensity), topLeft = Offset(w, w),
                size = Size(size.width - w * 2f, size.height - w * 2f),
                cornerRadius = CornerRadius(u * 0.16f, u * 0.16f), style = Stroke(w),
            )
        }
        EffectType.SPARKLES, EffectType.MAGICAL_AURA -> {
            if (effect.type == EffectType.MAGICAL_AURA) {
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color.Transparent, tint.copy(alpha = 0.30f * intensity)),
                        center = Offset(size.width / 2f, size.height / 2f), radius = u * 0.5f,
                    ),
                )
            }
            repeat((14 * scale).toInt().coerceAtLeast(6)) {
                val cx = rnd.nextFloat() * size.width
                val cy = rnd.nextFloat() * size.height
                val r = u * (0.012f + rnd.nextFloat() * 0.02f) * scale
                val star = Path().apply {
                    moveTo(cx, cy - r * 2.2f)
                    lineTo(cx + r * 0.45f, cy - r * 0.45f)
                    lineTo(cx + r * 2.2f, cy)
                    lineTo(cx + r * 0.45f, cy + r * 0.45f)
                    lineTo(cx, cy + r * 2.2f)
                    lineTo(cx - r * 0.45f, cy + r * 0.45f)
                    lineTo(cx - r * 2.2f, cy)
                    lineTo(cx - r * 0.45f, cy - r * 0.45f)
                    close()
                }
                drawPath(star, tint.copy(alpha = (0.35f + rnd.nextFloat() * 0.6f) * intensity))
            }
        }
        EffectType.PARTICLES, EffectType.COSMIC_PARTICLES -> {
            repeat((30 * scale).toInt().coerceAtLeast(10)) {
                val cx = rnd.nextFloat() * size.width
                val cy = rnd.nextFloat() * size.height
                val r = u * (0.004f + rnd.nextFloat() * 0.012f) * scale
                drawCircle(tint.copy(alpha = (0.3f + rnd.nextFloat() * 0.7f) * intensity), r, Offset(cx, cy))
            }
            if (effect.type == EffectType.COSMIC_PARTICLES) {
                repeat(4) {
                    val cx = rnd.nextFloat() * size.width
                    val cy = rnd.nextFloat() * size.height
                    drawCircle(
                        brush = Brush.radialGradient(
                            listOf(tint.copy(alpha = 0.5f * intensity), Color.Transparent),
                            center = Offset(cx, cy), radius = u * 0.09f * scale,
                        ),
                        center = Offset(cx, cy), radius = u * 0.09f * scale,
                    )
                }
            }
        }
        EffectType.HOLOGRAPHIC_SHIMMER, EffectType.METALLIC_SHINE -> {
            val bandAlpha = if (effect.type == EffectType.METALLIC_SHINE) 0.28f else 0.16f
            repeat(3) { i ->
                val y0 = size.height * (0.18f + i * 0.28f)
                val band = Path().apply {
                    moveTo(-u * 0.1f, y0)
                    lineTo(size.width * 0.65f, y0 - u * 0.35f)
                    lineTo(size.width * 1.05f, y0 - u * 0.08f)
                    lineTo(size.width * 0.4f, y0 + u * 0.27f)
                    close()
                }
                drawPath(band, tint.copy(alpha = bandAlpha * intensity))
            }
        }
        EffectType.GLITCH -> {
            val slices = listOf(0.16f, 0.42f, 0.68f)
            slices.forEachIndexed { i, frac ->
                val y = size.height * frac
                val h = size.height * 0.045f
                val shift = u * (if (i % 2 == 0) 0.035f else -0.035f) * scale
                drawRect(
                    Color(0, 229, 255).copy(alpha = 0.30f * intensity),
                    topLeft = Offset(shift, y), size = Size(size.width, h),
                )
                drawRect(
                    Color(255, 45, 180).copy(alpha = 0.22f * intensity),
                    topLeft = Offset(-shift, y + h * 0.6f), size = Size(size.width, h * 0.6f),
                )
            }
        }
        EffectType.ELECTRIC_ENERGY -> {
            repeat(3) { bolt ->
                val startY = size.height * (0.2f + bolt * 0.3f)
                var p = Offset(-u * 0.02f, startY + rnd.nextFloat() * u * 0.06f)
                val path = Path().apply { moveTo(p.x, p.y) }
                while (p.x < size.width) {
                    p = Offset(p.x + u * 0.09f, p.y + (rnd.nextFloat() - 0.5f) * u * 0.1f)
                    path.lineTo(p.x, p.y)
                }
                drawPath(path, tint.copy(alpha = 0.85f * intensity), style = Stroke(u * 0.008f * scale))
            }
        }
        EffectType.FIRE_AURA, EffectType.ICE_AURA -> {
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(Color.Transparent, tint.copy(alpha = 0.38f * intensity)),
                    startY = size.height * 0.45f, endY = size.height,
                ),
            )
            repeat((16 * scale).toInt().coerceAtLeast(6)) {
                val cx = rnd.nextFloat() * size.width
                val cy = size.height * (0.55f + rnd.nextFloat() * 0.45f)
                val r = u * (0.005f + rnd.nextFloat() * 0.014f) * scale
                drawCircle(tint.copy(alpha = (0.35f + rnd.nextFloat() * 0.6f) * intensity), r, Offset(cx, cy))
            }
        }
        EffectType.GRADIENT_BORDER -> {
            val w = u * 0.02f * scale
            drawRoundRect(
                brush = Brush.linearGradient(listOf(tint, Color.White.copy(alpha = 0.9f), tint)),
                topLeft = Offset(w / 2f, w / 2f),
                size = Size(size.width - w, size.height - w),
                cornerRadius = CornerRadius(u * 0.18f, u * 0.18f),
                style = Stroke(w),
            )
        }
        EffectType.DIGITAL_RAIN -> {
            val cols = 14
            repeat(cols) { c ->
                val x = size.width * (c + 0.5f) / cols
                var y = rnd.nextFloat() * size.height * 0.5f
                repeat(4) { s ->
                    val len = u * (0.05f + rnd.nextFloat() * 0.09f) * scale
                    drawLine(tint.copy(alpha = (0.25f + s * 0.22f) * intensity), Offset(x, y), Offset(x, y + len), u * 0.006f)
                    y += len + u * 0.045f
                }
            }
        }
        EffectType.LIGHT_TRAILS -> {
            repeat(3) { i ->
                val r = u * (0.30f + i * 0.11f) * scale
                drawArc(
                    tint.copy(alpha = (0.55f - i * 0.13f) * intensity),
                    startAngle = rnd.nextFloat() * 120f - 60f,
                    sweepAngle = 130f,
                    useCenter = false,
                    topLeft = Offset(size.width / 2f - r, size.height / 2f - r),
                    size = Size(r * 2f, r * 2f),
                    style = Stroke(u * 0.01f * scale),
                )
            }
        }
    }
}
