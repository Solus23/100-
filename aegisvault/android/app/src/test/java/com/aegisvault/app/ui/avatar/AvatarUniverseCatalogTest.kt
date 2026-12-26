package com.aegisvault.app.ui.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Pins the Avatar Universe catalog contract:
 *  - bundled bases are exactly the shipped starter assets (count + shape),
 *  - parameterized catalogs meet their targets (300/300/150/500),
 *  - configs round-trip, validate per-field, and randomize under locks,
 *  - capacity math stays honest (actual vs theoretical reported separately).
 */
class AvatarUniverseCatalogTest {

    @Test
    fun `bundled starter bases match the shipped assets`() {
        // Actual files in src/main/assets/avatar/base (gen_catalog.py --check
        // in CI guarantees this list matches disk + checksums).
        assertEquals(10, BUNDLED_BASE_AVATARS.size)
        assertEquals(
            setOf(
                "anime-inspired", "cyberpunk", "futuristic-robots",
                "androids-mechanical", "animals-pets", "fantasy-creatures",
                "astronauts-explorers", "pixel-art", "solarpunk", "gaming-heroes",
            ),
            BUNDLED_BASE_AVATARS.map { it.category }.toSet(),
        )
        assertEquals(BUNDLED_BASE_AVATARS.size, BUNDLED_BASE_AVATARS.map { it.id }.distinct().size)
        assertEquals(BUNDLED_BASE_AVATARS.size, BUNDLED_BASE_AVATARS.map { it.assetPath }.distinct().size)
        BUNDLED_BASE_AVATARS.forEach { asset ->
            assertTrue(asset.id.startsWith("avatar_"))
            assertTrue(asset.assetPath.startsWith("avatar/base/"))
            assertTrue(asset.assetPath.endsWith(".webp"))
            assertEquals(512, asset.width)
            assertEquals(512, asset.height)
            assertTrue(asset.sizeBytes > 0)
            assertEquals(64, asset.checksumSha256.length)
            assertTrue(asset.checksumSha256.all { it in '0'..'9' || it in 'a'..'f' })
            assertTrue(asset.tags.isNotEmpty())
            assertTrue(asset.license.isNotBlank())
        }
    }

    @Test
    fun `parameterized catalogs meet targets with unique stable ids`() {
        assertEquals(320, UNIVERSE_BACKGROUNDS.size)
        assertEquals(320, UNIVERSE_FRAMES.size)
        assertEquals(160, UNIVERSE_COLOR_PRESETS.size)
        assertEquals(600, UNIVERSE_EFFECTS.size)
        listOf(
            UNIVERSE_BACKGROUNDS.map { it.id },
            UNIVERSE_FRAMES.map { it.id },
            UNIVERSE_COLOR_PRESETS.map { it.id },
            UNIVERSE_EFFECTS.map { it.id },
        ).forEach { ids -> assertEquals(ids.size, ids.distinct().size) }
        assertEquals("background_001", UNIVERSE_BACKGROUNDS.first().id)
        assertEquals("frame_001", UNIVERSE_FRAMES.first().id)
        assertEquals("color_001", UNIVERSE_COLOR_PRESETS.first().id)
        assertEquals("effect_001", UNIVERSE_EFFECTS.first().id)
        assertTrue(UNIVERSE_BACKGROUNDS.all { it.colors.size == 3 || it.kind == BackgroundKind.TRANSPARENT })
        assertTrue(UNIVERSE_FRAMES.all { it.widthFraction in 0.01f..0.10f })
        assertTrue(UNIVERSE_EFFECTS.all { it.intensity in 0.3f..1.0f })
    }

    @Test
    fun `config round-trips through compact JSON`() {
        val cfg = AvatarUniverseConfig(
            baseAvatarId = "avatar_000005",
            backgroundId = "background_123",
            frameId = "frame_234",
            colorPresetId = "color_045",
            effectId = "effect_321",
            effectEnabled = true,
        )
        assertEquals(cfg, AvatarUniverseConfig.fromJson(cfg.toJson()))
        val bare = AvatarUniverseConfig.default()
        assertEquals(bare, AvatarUniverseConfig.fromJson(bare.toJson()))
    }

    @Test
    fun `legacy and blank payloads are not v2 configs`() {
        assertNull(AvatarUniverseConfig.fromJson(null))
        assertNull(AvatarUniverseConfig.fromJson(""))
        assertNull(AvatarUniverseConfig.fromJson("{\"v\":1,\"s\":3,\"bg\":2}"))
        assertNull(AvatarUniverseConfig.fromJson("not json"))
    }

    @Test
    fun `unknown ids fall back per field, valid ids survive`() {
        val cfg = AvatarUniverseConfig(
            baseAvatarId = "avatar_999999",
            backgroundId = "background_007",
            frameId = "frame_nope",
            colorPresetId = "color_nope",
            effectId = "effect_010",
        ).normalized()
        assertEquals(BUNDLED_BASE_AVATARS.first().id, cfg.baseAvatarId)
        assertEquals("background_007", cfg.backgroundId)
        assertEquals(UNIVERSE_FRAMES.first().id, cfg.frameId)
        assertNull(cfg.colorPresetId)
        assertEquals("effect_010", cfg.effectId)
        assertNotNull(AvatarCatalogs.base(cfg.baseAvatarId))
    }

    @Test
    fun `randomization respects locks and only picks installed assets`() {
        val current = AvatarUniverseConfig.default()
        val locked = current.randomizedLocked(
            setOf(UniverseComponent.BASE, UniverseComponent.FRAME),
            Random(42),
        )
        assertEquals(current.baseAvatarId, locked.baseAvatarId)
        assertEquals(current.frameId, locked.frameId)
        assertNotNull(AvatarCatalogs.bases.firstOrNull { it.id == locked.baseAvatarId })
        assertNotNull(AvatarCatalogs.background(locked.backgroundId))
        assertNotNull(AvatarCatalogs.frame(locked.frameId))
        locked.colorPresetId?.let { assertNotNull(AvatarCatalogs.color(it)) }
        locked.effectId?.let { assertNotNull(AvatarCatalogs.effect(it)) }
    }

    @Test
    fun `randomization is deterministic for a seed`() {
        val a = AvatarUniverseConfig.default().randomized(Random(7))
        val b = AvatarUniverseConfig.default().randomized(Random(7))
        assertEquals(a, b)
    }

    @Test
    fun `capacity math separates theoretical from actual`() {
        assertEquals(
            20_000L * 320L * 320L * 160L * 601L,
            AvatarUniverseCounts.theoreticalCapacity(),
        )
        assertEquals(
            10L * 320L * 320L * 160L * 601L,
            AvatarUniverseCounts.actualCombinations(),
        )
        assertTrue(AvatarUniverseCounts.actualCombinations() < AvatarUniverseCounts.theoreticalCapacity())
    }
}
