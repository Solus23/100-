package com.aegisvault.app.ui.avatar

/**
 * Generated-avatar configuration: a flat set of option *indices*, one per
 * independent category. The rendered avatar is derived deterministically
 * from these indices by [AvatarRenderer] (Canvas vector drawing — no image
 * packs, no network, no AI), so the persisted form is tiny: a ~120-byte
 * JSON object that syncs per-account through `GET/PUT /auth/avatar`
 * and caches locally in SecureSettings.
 *
 * Combination count (product of the category sizes below):
 *   10 styles × 6 skins × 8 hair × 8 hair colours × 6 eyes × 4 eye colours
 *   × 4 mouths × 6 accessories × 6 clothing × 6 clothing colours
 *   × 6 headwear × 8 backgrounds × 5 frames × 4 effects
 *   = 76,441,190,400 indexed combinations.
 * Some categories do not apply to every style (e.g. hair on the robot), so
 * the number of *visually distinct* renders is lower — but the indexed
 * space comfortably exceeds the 1,000,000-combination requirement, and
 * randomisation picks a valid index per category for the current style.
 */
data class AvatarConfig(
    val version: Int = 1,
    val style: Int = 0,
    val skin: Int = 0,
    val hair: Int = 0,
    val hairColor: Int = 0,
    val eyes: Int = 0,
    val eyeColor: Int = 0,
    val mouth: Int = 0,
    val accessory: Int = 0,
    val clothing: Int = 0,
    val clothingColor: Int = 0,
    val headwear: Int = 0,
    val background: Int = 0,
    val frame: Int = 0,
    val effect: Int = 0,
) {
    /** Every index clamped into its category range (defensive parse). */
    fun normalized(): AvatarConfig = copy(
        version = 1,
        style = style.coerceIn(0, STYLE_COUNT - 1),
        skin = skin.coerceIn(0, SKIN_COUNT - 1),
        hair = hair.coerceIn(0, HAIR_COUNT - 1),
        hairColor = hairColor.coerceIn(0, HAIR_COLOR_COUNT - 1),
        eyes = eyes.coerceIn(0, EYES_COUNT - 1),
        eyeColor = eyeColor.coerceIn(0, EYE_COLOR_COUNT - 1),
        mouth = mouth.coerceIn(0, MOUTH_COUNT - 1),
        accessory = accessory.coerceIn(0, ACCESSORY_COUNT - 1),
        clothing = clothing.coerceIn(0, CLOTHING_COUNT - 1),
        clothingColor = clothingColor.coerceIn(0, CLOTHING_COLOR_COUNT - 1),
        headwear = headwear.coerceIn(0, HEADWEAR_COUNT - 1),
        background = background.coerceIn(0, BACKGROUND_COUNT - 1),
        frame = frame.coerceIn(0, FRAME_COUNT - 1),
        effect = effect.coerceIn(0, EFFECT_COUNT - 1),
    )

    /** Compact single-line JSON (short keys keep the stored blob tiny). */
    fun toJson(): String =
        "{\"v\":$version,\"s\":$style,\"sk\":$skin,\"h\":$hair,\"hc\":$hairColor," +
            "\"e\":$eyes,\"ec\":$eyeColor,\"m\":$mouth,\"a\":$accessory," +
            "\"c\":$clothing,\"cc\":$clothingColor,\"hw\":$headwear," +
            "\"bg\":$background,\"f\":$frame,\"fx\":$effect}"

    /** A fully random valid configuration (seedable for tests/previews). */
    fun randomized(random: kotlin.random.Random = kotlin.random.Random.Default): AvatarConfig =
        AvatarConfig(
            style = random.nextInt(STYLE_COUNT),
            skin = random.nextInt(SKIN_COUNT),
            hair = random.nextInt(HAIR_COUNT),
            hairColor = random.nextInt(HAIR_COLOR_COUNT),
            eyes = random.nextInt(EYES_COUNT),
            eyeColor = random.nextInt(EYE_COLOR_COUNT),
            mouth = random.nextInt(MOUTH_COUNT),
            accessory = random.nextInt(ACCESSORY_COUNT),
            clothing = random.nextInt(CLOTHING_COUNT),
            clothingColor = random.nextInt(CLOTHING_COLOR_COUNT),
            headwear = random.nextInt(HEADWEAR_COUNT),
            background = random.nextInt(BACKGROUND_COUNT),
            frame = random.nextInt(FRAME_COUNT),
            effect = random.nextInt(EFFECT_COUNT),
        )

    companion object {
        const val STYLE_COUNT = 10
        const val SKIN_COUNT = 6
        const val HAIR_COUNT = 8
        const val HAIR_COLOR_COUNT = 8
        const val EYES_COUNT = 6
        const val EYE_COLOR_COUNT = 4
        const val MOUTH_COUNT = 4
        const val ACCESSORY_COUNT = 6
        const val CLOTHING_COUNT = 6
        const val CLOTHING_COLOR_COUNT = 6
        const val HEADWEAR_COUNT = 6
        const val BACKGROUND_COUNT = 8
        const val FRAME_COUNT = 5
        const val EFFECT_COUNT = 4

        val STYLE_NAMES = listOf(
            "Anime", "Pixel", "Robot", "Cyberpunk", "Animal",
            "Astronaut", "Geometric", "Solarpunk", "Gradient", "Abstract",
        )

        /** Wire form for GET/PUT /auth/avatar (the server stores it opaquely). */
        fun toWireMap(config: AvatarConfig): Map<String, Int> = linkedMapOf(
            "v" to config.version, "s" to config.style, "sk" to config.skin,
            "h" to config.hair, "hc" to config.hairColor, "e" to config.eyes,
            "ec" to config.eyeColor, "m" to config.mouth, "a" to config.accessory,
            "c" to config.clothing, "cc" to config.clothingColor,
            "hw" to config.headwear, "bg" to config.background,
            "f" to config.frame, "fx" to config.effect,
        )

        fun fromWireMap(map: Map<String, Int>?): AvatarConfig? {
            if (map.isNullOrEmpty()) return null
            return AvatarConfig(
                version = map["v"] ?: 1,
                style = map["s"] ?: 0,
                skin = map["sk"] ?: 0,
                hair = map["h"] ?: 0,
                hairColor = map["hc"] ?: 0,
                eyes = map["e"] ?: 0,
                eyeColor = map["ec"] ?: 0,
                mouth = map["m"] ?: 0,
                accessory = map["a"] ?: 0,
                clothing = map["c"] ?: 0,
                clothingColor = map["cc"] ?: 0,
                headwear = map["hw"] ?: 0,
                background = map["bg"] ?: 0,
                frame = map["f"] ?: 0,
                effect = map["fx"] ?: 0,
            ).normalized()
        }

        /** Indexed combination space size (see class doc). */
        val COMBINATION_COUNT: Long =
            STYLE_COUNT.toLong() * SKIN_COUNT * HAIR_COUNT * HAIR_COLOR_COUNT *
                EYES_COUNT * EYE_COLOR_COUNT * MOUTH_COUNT * ACCESSORY_COUNT *
                CLOTHING_COUNT * CLOTHING_COLOR_COUNT * HEADWEAR_COUNT *
                BACKGROUND_COUNT * FRAME_COUNT * EFFECT_COUNT

        /**
         * Tolerant parser: extracts integer values for the known keys and
         * ignores anything else (forward-compatible with future fields).
         * Malformed input yields the default config; every index is then
         * clamped by [normalized].
         */
        fun fromJson(json: String?): AvatarConfig {
            if (json.isNullOrBlank()) return AvatarConfig()
            fun int(key: String, default: Int): Int {
                val marker = "\"$key\""
                val at = json.indexOf(marker)
                if (at < 0) return default
                var i = at + marker.length
                while (i < json.length && (json[i] == ':' || json[i].isWhitespace())) i++
                var sign = 1
                if (i < json.length && json[i] == '-') {
                    sign = -1
                    i++
                }
                var value = 0
                var seenDigit = false
                while (i < json.length && json[i].isDigit()) {
                    value = value * 10 + (json[i] - '0')
                    seenDigit = true
                    i++
                }
                return if (seenDigit) sign * value else default
            }
            return AvatarConfig(
                version = int("v", 1),
                style = int("s", 0),
                skin = int("sk", 0),
                hair = int("h", 0),
                hairColor = int("hc", 0),
                eyes = int("e", 0),
                eyeColor = int("ec", 0),
                mouth = int("m", 0),
                accessory = int("a", 0),
                clothing = int("c", 0),
                clothingColor = int("cc", 0),
                headwear = int("hw", 0),
                background = int("bg", 0),
                frame = int("f", 0),
                effect = int("fx", 0),
            ).normalized()
        }
    }
}
