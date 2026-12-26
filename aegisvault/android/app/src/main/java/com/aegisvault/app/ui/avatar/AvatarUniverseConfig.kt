package com.aegisvault.app.ui.avatar

/** Components that can be locked while randomizing the rest. */
enum class UniverseComponent { BASE, BACKGROUND, FRAME, COLOR, EFFECT }

/**
 * Avatar Universe configuration (schema v2): stable asset/definition IDs
 * instead of rendered images, so the stored form stays ~120 bytes and
 * syncs through the existing opaque per-account `PUT /auth/avatar`
 * endpoint (the bridge stores the object uninterpreted).
 *
 * ```json
 * {"uv":2,"base":"avatar_000001","bg":"background_007","fr":"frame_003","cp":"color_012","fx":"effect_045","fxOn":1}
 * ```
 *
 * Legacy procedural configs ([AvatarConfig] v1) are untouched: a v2 config
 * and a v1 config can coexist locally, v2 wins for display when present,
 * and the classic editor remains available as a fallback. Migration never
 * deletes v1 settings, favourites, custom photos, or keys.
 */
data class AvatarUniverseConfig(
    val version: Int = 2,
    val baseAvatarId: String,
    val backgroundId: String,
    val frameId: String,
    val colorPresetId: String? = null,
    val effectId: String? = null,
    val effectEnabled: Boolean = true,
) {
    /** Every ID validated against installed catalogs; unknown IDs fall back per-field. */
    fun normalized(): AvatarUniverseConfig {
        val bases = AvatarCatalogs.bases
        return copy(
            version = 2,
            baseAvatarId = if (AvatarCatalogs.base(baseAvatarId) != null) baseAvatarId else bases.first().id,
            backgroundId = if (AvatarCatalogs.background(backgroundId) != null) backgroundId else UNIVERSE_BACKGROUNDS.first().id,
            frameId = if (AvatarCatalogs.frame(frameId) != null) frameId else UNIVERSE_FRAMES.first().id,
            colorPresetId = colorPresetId?.takeIf { AvatarCatalogs.color(it) != null },
            effectId = effectId?.takeIf { AvatarCatalogs.effect(it) != null },
        )
    }

    fun toJson(): String = buildString {
        append("{\"uv\":"); append(version)
        append(",\"base\":"); append(quoted(baseAvatarId))
        append(",\"bg\":"); append(quoted(backgroundId))
        append(",\"fr\":"); append(quoted(frameId))
        append(",\"cp\":"); append(colorPresetId?.let { quoted(it) } ?: "null")
        append(",\"fx\":"); append(effectId?.let { quoted(it) } ?: "null")
        append(",\"fxOn\":"); append(if (effectEnabled) 1 else 0)
        append("}")
    }

    /** Fully random valid config from installed assets only (bundled stage 1). */
    fun randomized(random: kotlin.random.Random = kotlin.random.Random.Default): AvatarUniverseConfig =
        randomizedLocked(emptySet(), random)

    /**
     * Randomize unlocked components; locked components keep [current].
     * Never selects unavailable/downloadable assets: every choice comes
     * from the installed catalogs above.
     */
    fun randomizedLocked(
        locks: Set<UniverseComponent>,
        random: kotlin.random.Random = kotlin.random.Random.Default,
    ): AvatarUniverseConfig =
        copy(
            baseAvatarId = if (UniverseComponent.BASE in locks) baseAvatarId else AvatarCatalogs.bases.random(random).id,
            backgroundId = if (UniverseComponent.BACKGROUND in locks) backgroundId else UNIVERSE_BACKGROUNDS.random(random).id,
            frameId = if (UniverseComponent.FRAME in locks) frameId else UNIVERSE_FRAMES.random(random).id,
            colorPresetId = if (UniverseComponent.COLOR in locks) {
                colorPresetId
            } else if (random.nextInt(5) == 0) {
                null
            } else {
                UNIVERSE_COLOR_PRESETS.random(random).id
            },
            effectId = if (UniverseComponent.EFFECT in locks) {
                effectId
            } else if (random.nextInt(6) == 0) {
                null
            } else {
                UNIVERSE_EFFECTS.random(random).id
            },
            effectEnabled = if (UniverseComponent.EFFECT in locks) effectEnabled else true,
        ).normalized()

    companion object {
        /** First-run default: first bundled base, first background/frame, no preset/effect. */
        fun default(): AvatarUniverseConfig = AvatarUniverseConfig(
            baseAvatarId = BUNDLED_BASE_AVATARS.first().id,
            backgroundId = UNIVERSE_BACKGROUNDS.first().id,
            frameId = UNIVERSE_FRAMES.first().id,
        )

        private fun quoted(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        /**
         * Tolerant parser (missing/malformed fields → per-field defaults via
         * [normalized]). Returns null when the payload is not a v2 config
         * at all (legacy v1 objects have no `"uv":2`), so sync can tell the
         * schemas apart on the shared opaque endpoint.
         */
        fun fromJson(json: String?): AvatarUniverseConfig? {
            if (json.isNullOrBlank()) return null
            fun int(key: String, default: Int): Int {
                val marker = "\"$key\""
                var i = json.indexOf(marker)
                if (i < 0) return default
                i += marker.length
                while (i < json.length && (json[i] == ':' || json[i].isWhitespace())) i++
                var sign = 1
                if (i < json.length && json[i] == '-') { sign = -1; i++ }
                var value = 0
                var seen = false
                while (i < json.length && json[i].isDigit()) {
                    value = value * 10 + (json[i] - '0'); seen = true; i++
                }
                return if (seen) sign * value else default
            }
            fun str(key: String): String? {
                val marker = "\"$key\""
                var i = json.indexOf(marker)
                if (i < 0) return null
                i += marker.length
                while (i < json.length && (json[i] == ':' || json[i].isWhitespace())) i++
                if (i + 4 <= json.length && json.substring(i, i + 4) == "null") return null
                if (i >= json.length || json[i] != '"') return null
                i++
                val sb = StringBuilder()
                while (i < json.length && json[i] != '"') {
                    if (json[i] == '\\' && i + 1 < json.length) i++
                    sb.append(json[i]); i++
                }
                return sb.toString().takeIf { it.isNotBlank() }
            }
            if (int("uv", 0) != 2) return null
            return AvatarUniverseConfig(
                baseAvatarId = str("base") ?: BUNDLED_BASE_AVATARS.first().id,
                backgroundId = str("bg") ?: UNIVERSE_BACKGROUNDS.first().id,
                frameId = str("fr") ?: UNIVERSE_FRAMES.first().id,
                colorPresetId = str("cp"),
                effectId = str("fx"),
                effectEnabled = int("fxOn", 1) != 0,
            ).normalized()
        }
    }
}
