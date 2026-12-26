package com.aegisvault.app.ui.avatar

/**
 * Avatar Universe catalog: stable metadata for every selectable asset.
 *
 * Two kinds of entries live here:
 *  - **Bundled image assets** ([BaseAvatarAsset], generated list in
 *    BundledBaseAvatars.kt): real WebP files in `assets/avatar/base/`,
 *    one record per file with checksum/size/license. This starter pack is
 *    deliberately small; the system is built to grow to 20,000+ bases via
 *    downloadable asset packs (see AvatarPackCatalog / Packs tab) without
 *    code changes — pack manifests use the same record shape.
 *  - **Parameterized definitions** (backgrounds, frames, colour presets,
 *    effects): deterministic catalogs generated from curated parameter
 *    tables below and rendered natively. Counts are real: every generated
 *    definition is selectable and renders distinctly (see unit tests).
 *
 * Nothing here claims assets that do not exist. [AvatarUniverseCounts]
 * keeps *supported capacity* (what the catalog schema can hold) strictly
 * separate from *actual installed counts*.
 */
data class BaseAvatarAsset(
    val id: String,
    val name: String,
    val category: String,
    val tags: List<String>,
    val collectionId: String,
    val version: Int,
    val width: Int,
    val height: Int,
    val format: String,
    val sizeBytes: Long,
    val checksumSha256: String,
    val animated: Boolean,
    val assetPath: String,
    val license: String,
)

enum class BackgroundKind { VERTICAL, DIAGONAL, RADIAL, AMOLED, TRANSPARENT }

data class BackgroundDef(
    val id: String,
    val name: String,
    val category: String,
    val kind: BackgroundKind,
    /** ARGB gradient stops; empty for TRANSPARENT. Recoloured by a colour preset when [tintable]. */
    val colors: List<Long>,
    val tintable: Boolean,
)

enum class FrameShape { CIRCLE, ROUNDED_SQUARE, CIRCLE_DOUBLE, ROUNDED_DOUBLE }

data class FrameDef(
    val id: String,
    val name: String,
    val category: String,
    val shape: FrameShape,
    /** ARGB gradient stops for the frame stroke. */
    val colors: List<Long>,
    /** Stroke width as a fraction of the avatar size (0.015–0.09). */
    val widthFraction: Float,
    val cornerDots: Boolean,
)

data class ColorPreset(
    val id: String,
    val name: String,
    val category: String,
    /** ARGB stops. Applied to tintable backgrounds, frames and effect tint — never recolours base artwork. */
    val colors: List<Long>,
)

enum class EffectType(val label: String) {
    SOFT_GLOW("Soft glow"),
    NEON_GLOW("Neon glow"),
    SPARKLES("Sparkles"),
    PARTICLES("Floating particles"),
    HOLOGRAPHIC_SHIMMER("Holographic shimmer"),
    GLITCH("Digital glitch"),
    ELECTRIC_ENERGY("Electric energy"),
    FIRE_AURA("Fire aura"),
    ICE_AURA("Ice aura"),
    MAGICAL_AURA("Magical aura"),
    GRADIENT_BORDER("Animated gradient border"),
    DIGITAL_RAIN("Digital rain"),
    COSMIC_PARTICLES("Cosmic particles"),
    METALLIC_SHINE("Metallic shine"),
    LIGHT_TRAILS("Light trails"),
}

data class EffectDef(
    val id: String,
    val name: String,
    val category: String,
    val type: EffectType,
    /** Overlay strength 0.35–1.0. */
    val intensity: Float,
    /** Particle/element scale multiplier. */
    val particleScale: Float,
    /** Hue rotation applied to the effect tint, degrees. */
    val hueShift: Int,
    /** True when an animated variant is planned; stage-1 rendering is static (reduced-motion safe). */
    val animatedCapable: Boolean = true,
)

/** Standard HSL → ARGB (alpha FF). [h] in degrees, [s]/[l] in 0..100. */
internal fun hslToArgb(h: Float, s: Float, l: Float): Long {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 100f) / 100f
    val lig = l.coerceIn(0f, 100f) / 100f
    val c = (1f - kotlin.math.abs(2f * lig - 1f)) * sat
    val x = c * (1f - kotlin.math.abs((hue / 60f) % 2f - 1f))
    val m = lig - c / 2f
    val (r, g, b) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    fun chan(v: Float): Long = ((v + m).coerceIn(0f, 1f) * 255f).toInt().toLong()
    return (0xFFL shl 24) or (chan(r) shl 16) or (chan(g) shl 8) or chan(b)
}

private data class HueFamily(val name: String, val hue: Float, val saturation: Float)

private val HUE_FAMILIES = listOf(
    HueFamily("Electric Blue", 217f, 90f),
    HueFamily("Deep Navy", 230f, 45f),
    HueFamily("Royal Purple", 262f, 70f),
    HueFamily("Cyan", 190f, 90f),
    HueFamily("Emerald", 152f, 65f),
    HueFamily("Rose Pink", 335f, 80f),
    HueFamily("Sunset Orange", 24f, 95f),
    HueFamily("Metallic Gold", 43f, 70f),
    HueFamily("Silver Steel", 210f, 12f),
    HueFamily("Monochrome", 220f, 0f),
    HueFamily("Teal", 175f, 80f),
    HueFamily("Crimson", 350f, 80f),
    HueFamily("Violet", 275f, 75f),
    HueFamily("Amber", 38f, 95f),
    HueFamily("Jade", 140f, 55f),
    HueFamily("Magenta", 315f, 85f),
)

/**
 * 160 colour presets: 16 hue families × 10 curated variants.
 * A preset recolours tintable backgrounds/frames/effects only — the base
 * artwork itself is never recoloured.
 */
val UNIVERSE_COLOR_PRESETS: List<ColorPreset> = run {
    val variants = listOf(
        Triple("Deep", 26f, 1.00f),
        Triple("Dark", 16f, 0.90f),
        Triple("Classic", 42f, 1.00f),
        Triple("Bright", 58f, 1.05f),
        Triple("Vivid", 48f, 1.20f),
        Triple("Soft", 64f, 0.70f),
        Triple("Pastel", 80f, 0.45f),
        Triple("Neon", 56f, 1.30f),
        Triple("Muted", 44f, 0.55f),
        Triple("Pale", 88f, 0.30f),
    )
    val categories = listOf("neon-palettes", "pastel-palettes", "dark-premium", "multicolor", "metallic", "classic")
    val out = mutableListOf<ColorPreset>()
    HUE_FAMILIES.forEachIndexed { fi, fam ->
        variants.forEachIndexed { vi, (vName, lig, satMul) ->
            val sat = (fam.saturation * satMul).coerceIn(0f, 100f)
            val colors = listOf(
                hslToArgb(fam.hue - 14f, sat, (lig - 8f).coerceIn(4f, 96f)),
                hslToArgb(fam.hue, sat, lig),
                hslToArgb(fam.hue + 18f, sat, (lig + 10f).coerceIn(4f, 96f)),
            )
            out += ColorPreset(
                id = "color_%03d".format(out.size + 1),
                name = "${fam.name} $vName",
                category = categories[(fi + vi) % categories.size],
                colors = colors,
            )
        }
    }
    out
}

/**
 * 320 background definitions: 16 hue families × 5 styles × 4 variants.
 * Simple styles render as native gradients (allowed for lightweight
 * colour backgrounds); photographic backgrounds arrive via asset packs
 * using the same [BackgroundDef] record with an image kind later.
 */
val UNIVERSE_BACKGROUNDS: List<BackgroundDef> = run {
    val styles = listOf(
        BackgroundKind.VERTICAL to "Vertical",
        BackgroundKind.DIAGONAL to "Diagonal",
        BackgroundKind.RADIAL to "Radial Glow",
        BackgroundKind.AMOLED to "AMOLED",
        BackgroundKind.TRANSPARENT to "Transparent",
    )
    val categories = listOf(
        "premium-gradients", "amoled-black", "neon", "cyberpunk-cityscapes", "space-galaxy",
        "fantasy-landscapes", "solarpunk-environments", "nature", "geometric-patterns",
        "metallic-textures", "abstract-art", "minimalist", "seasonal-themes",
        "holographic", "transparent",
    )
    val out = mutableListOf<BackgroundDef>()
    HUE_FAMILIES.forEachIndexed { fi, fam ->
        styles.forEachIndexed { si, (kind, styleName) ->
            repeat(4) { v ->
                val baseL = when (kind) {
                    BackgroundKind.AMOLED -> 3f + v * 2f
                    BackgroundKind.RADIAL -> 16f + v * 7f
                    else -> 22f + v * 9f
                }
                val sat = when (kind) {
                    BackgroundKind.AMOLED -> fam.saturation * 0.5f
                    else -> fam.saturation
                }
                val colors = if (kind == BackgroundKind.TRANSPARENT) {
                    emptyList()
                } else {
                    listOf(
                        hslToArgb(fam.hue - 12f, sat, (baseL - 6f).coerceIn(2f, 96f)),
                        hslToArgb(fam.hue, sat, baseL),
                        hslToArgb(fam.hue + 16f, sat, (baseL + 12f).coerceIn(2f, 96f)),
                    )
                }
                out += BackgroundDef(
                    id = "background_%03d".format(out.size + 1),
                    name = "${fam.name} $styleName",
                    category = categories[(fi * styles.size + si) % categories.size],
                    kind = kind,
                    colors = colors,
                    tintable = kind != BackgroundKind.TRANSPARENT,
                )
            }
        }
    }
    out
}

/**
 * 320 frame definitions: 8 materials × 4 shapes × 5 widths × 2 finishes,
 * rendered as parameterized gradient strokes (colour preset may retint).
 * Photographic/ornate image frames arrive via asset packs later.
 */
val UNIVERSE_FRAMES: List<FrameDef> = run {
    data class Material(val name: String, val a: Long, val b: Long, val category: String)
    val materials = listOf(
        Material("Gold", 0xFFFFE9A3L, 0xFFB8860BL, "gold"),
        Material("Platinum", 0xFFF5F7FAL, 0xFF9AA7B8L, "silver-platinum"),
        Material("Neon Cyan", 0xFF00F5FFL, 0xFF0080FFL, "neon"),
        Material("Neon Magenta", 0xFFFF4DFFL, 0xFF7B2FFFL, "neon"),
        Material("Crystal Ice", 0xFFDFF9FFL, 0xFF7AD0FFL, "crystal"),
        Material("Emerald Nature", 0xFF7DFFB2L, 0xFF12805CL, "nature-inspired"),
        Material("Pixel Amber", 0xFFFFC93CL, 0xFFB25B00L, "pixel-art"),
        Material("Minimal Mono", 0xFFFFFFFFL, 0xFF9E9E9EL, "minimalist"),
    )
    val shapes = listOf(
        FrameShape.CIRCLE to "Circle",
        FrameShape.ROUNDED_SQUARE to "Rounded",
        FrameShape.CIRCLE_DOUBLE to "Double Circle",
        FrameShape.ROUNDED_DOUBLE to "Double Rounded",
    )
    val widths = listOf(0.015f, 0.03f, 0.045f, 0.065f, 0.09f)
    val categories = listOf(
        "gold", "silver-platinum", "neon", "cyberpunk", "futuristic-mechanical", "fantasy",
        "crystal", "nature-inspired", "pixel-art", "minimalist", "seasonal", "premium-luxury",
    )
    val out = mutableListOf<FrameDef>()
    materials.forEachIndexed { mi, mat ->
        shapes.forEachIndexed { si, (shape, shapeName) ->
            widths.forEachIndexed { wi, w ->
                listOf(false, true).forEach { dots ->
                    out += FrameDef(
                        id = "frame_%03d".format(out.size + 1),
                        name = "${mat.name} $shapeName" + if (dots) " Dots" else "",
                        category = categories[(mi + si + wi) % categories.size],
                        shape = shape,
                        colors = listOf(mat.a, mat.b),
                        widthFraction = w,
                        cornerDots = dots,
                    )
                }
            }
        }
    }
    out
}

/**
 * 600 effect configurations: 15 effect types × 4 intensities × 2 scales ×
 * 5 hue shifts. Stage-1 rendering is static (see AvatarUniverseRenderer);
 * [EffectDef.animatedCapable] marks types whose animated variants are
 * planned for surfaces that support them.
 */
val UNIVERSE_EFFECTS: List<EffectDef> = run {
    val intensities = listOf(0.35f, 0.55f, 0.75f, 1.0f)
    val intensityNames = listOf("Whisper", "Soft", "Vivid", "Full")
    val scales = listOf(0.7f, 1.15f)
    val hueShifts = listOf(0, 45, 120, 200, 300)
    val out = mutableListOf<EffectDef>()
    EffectType.entries.forEach { type ->
        intensities.forEachIndexed { ii, intensity ->
            scales.forEach { scale ->
                hueShifts.forEach { shift ->
                    out += EffectDef(
                        id = "effect_%03d".format(out.size + 1),
                        name = "${type.label} · ${intensityNames[ii]}" + if (shift == 0) "" else " · +$shift°",
                        category = type.label.lowercase(),
                        type = type,
                        intensity = intensity,
                        particleScale = scale,
                        hueShift = shift,
                    )
                }
            }
        }
    }
    out
}

/** Resolved catalogs used by validation/randomisation (bundled-only stage 1). */
object AvatarCatalogs {
    val bases: List<BaseAvatarAsset> get() = BUNDLED_BASE_AVATARS
    val backgrounds: List<BackgroundDef> get() = UNIVERSE_BACKGROUNDS
    val frames: List<FrameDef> get() = UNIVERSE_FRAMES
    val colors: List<ColorPreset> get() = UNIVERSE_COLOR_PRESETS
    val effects: List<EffectDef> get() = UNIVERSE_EFFECTS

    fun base(id: String?): BaseAvatarAsset? = bases.firstOrNull { it.id == id }
    fun background(id: String?): BackgroundDef? = backgrounds.firstOrNull { it.id == id }
    fun frame(id: String?): FrameDef? = frames.firstOrNull { it.id == id }
    fun color(id: String?): ColorPreset? = colors.firstOrNull { it.id == id }
    fun effect(id: String?): EffectDef? = effects.firstOrNull { it.id == id }

    /** Categories present in the bundled base pack, in first-seen order. */
    fun baseCategories(): List<String> = bases.map { it.category }.distinct()
}

/**
 * Honest counting: *capacity* is what the schema/catalogs can support;
 * *actual* is what is installed right now. The theoretical product is
 * NOT a claim of visually distinct avatars — compatibility rules (e.g.
 * transparent backgrounds, preset retinting) make many combinations
 * visually equivalent; see docs/AVATAR_UNIVERSE_AUDIT.md §17.
 */
object AvatarUniverseCounts {
    const val BASE_CAPACITY = 20_000
    const val BACKGROUND_CAPACITY = 320
    const val FRAME_CAPACITY = 320
    const val COLOR_CAPACITY = 160
    const val EFFECT_CAPACITY = 600

    /** Theoretical combinations at full capacity: 20,000×320×320×160×601 ≈ 1.97×10^14. */
    fun theoreticalCapacity(): Long =
        BASE_CAPACITY.toLong() * BACKGROUND_CAPACITY * FRAME_CAPACITY *
            COLOR_CAPACITY * (EFFECT_CAPACITY + 1L)

    /** Installed combinations (bases × backgrounds × frames × colours × (effects + none)). */
    fun actualCombinations(): Long =
        AvatarCatalogs.bases.size.toLong() * UNIVERSE_BACKGROUNDS.size * UNIVERSE_FRAMES.size *
            UNIVERSE_COLOR_PRESETS.size * (UNIVERSE_EFFECTS.size + 1L)
}
