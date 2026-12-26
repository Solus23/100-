package com.aegisvault.app.ui.avatar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The avatar catalogue contract (master upgrade §8): the indexed space is
 * at least 1,000,000 combinations, the compact JSON round-trips, parsing is
 * tolerant and clamping, and randomisation always lands in range.
 */
class AvatarConfigTest {

    @Test
    fun combinationCountExceedsOneMillion() {
        assertTrue(AvatarConfig.COMBINATION_COUNT >= 1_000_000L)
        assertEquals(76_441_190_400L, AvatarConfig.COMBINATION_COUNT)
    }

    @Test
    fun categorySizesMatchRendererPalettes() {
        assertEquals(10, AvatarConfig.STYLE_COUNT)
        assertEquals(AvatarConfig.STYLE_COUNT, AvatarConfig.STYLE_NAMES.size)
        assertEquals(SKIN_TONES.size, AvatarConfig.SKIN_COUNT)
        assertEquals(HAIR_COLORS.size, AvatarConfig.HAIR_COLOR_COUNT)
        assertEquals(EYE_COLORS.size, AvatarConfig.EYE_COLOR_COUNT)
        assertEquals(CLOTHING_COLORS.size, AvatarConfig.CLOTHING_COLOR_COUNT)
        assertEquals(METAL_TONES.size, AvatarConfig.SKIN_COUNT)
    }

    @Test
    fun jsonRoundTrips() {
        val original = AvatarConfig(
            style = 3, skin = 2, hair = 5, hairColor = 7, eyes = 4, eyeColor = 1,
            mouth = 2, accessory = 4, clothing = 5, clothingColor = 3,
            headwear = 2, background = 6, frame = 3, effect = 1,
        )
        assertEquals(original.normalized(), AvatarConfig.fromJson(original.toJson()))
    }

    @Test
    fun jsonIsCompact() {
        val json = AvatarConfig(style = 9, background = 7).toJson()
        assertTrue("json too large: $json", json.length < 200)
        assertTrue(json.startsWith("{"))
    }

    @Test
    fun parseClampsOutOfRangeIndices() {
        val parsed = AvatarConfig.fromJson(
            "{\"s\":99,\"sk\":-4,\"h\":8,\"hc\":100,\"e\":6,\"ec\":4,\"m\":9,\"a\":6," +
                "\"c\":7,\"cc\":-1,\"hw\":6,\"bg\":8,\"f\":5,\"fx\":4}",
        )
        assertEquals(AvatarConfig.STYLE_COUNT - 1, parsed.style)
        assertEquals(0, parsed.skin)
        assertEquals(AvatarConfig.HAIR_COUNT - 1, parsed.hair)
        assertEquals(0, parsed.clothingColor)
        assertEquals(AvatarConfig.FRAME_COUNT - 1, parsed.frame)
        assertEquals(AvatarConfig.EFFECT_COUNT - 1, parsed.effect)
    }

    @Test
    fun parseToleratesGarbageAndMissingFields() {
        assertEquals(AvatarConfig(), AvatarConfig.fromJson(null))
        assertEquals(AvatarConfig(), AvatarConfig.fromJson(""))
        assertEquals(AvatarConfig(), AvatarConfig.fromJson("not json at all"))
        assertEquals(AvatarConfig(style = 2), AvatarConfig.fromJson("{\"s\":2}"))
        assertEquals(AvatarConfig(style = 2), AvatarConfig.fromJson("{ \"s\" : 2 , \"futureField\": 5 }"))
    }

    @Test
    fun wireMapRoundTrips() {
        val original = AvatarConfig().randomized(kotlin.random.Random(7))
        val restored = AvatarConfig.fromWireMap(AvatarConfig.toWireMap(original))
        assertNotNull(restored)
        assertEquals(original.normalized(), restored)
    }

    @Test
    fun wireMapNullWhenEmpty() {
        assertNull(AvatarConfig.fromWireMap(null))
        assertNull(AvatarConfig.fromWireMap(emptyMap()))
    }

    @Test
    fun randomizeStaysInRangeForManySeeds() {
        for (seed in 0..200) {
            val c = AvatarConfig().randomized(kotlin.random.Random(seed.toLong()))
            assertTrue(c.style in 0 until AvatarConfig.STYLE_COUNT)
            assertTrue(c.skin in 0 until AvatarConfig.SKIN_COUNT)
            assertTrue(c.hair in 0 until AvatarConfig.HAIR_COUNT)
            assertTrue(c.hairColor in 0 until AvatarConfig.HAIR_COLOR_COUNT)
            assertTrue(c.eyes in 0 until AvatarConfig.EYES_COUNT)
            assertTrue(c.eyeColor in 0 until AvatarConfig.EYE_COLOR_COUNT)
            assertTrue(c.mouth in 0 until AvatarConfig.MOUTH_COUNT)
            assertTrue(c.accessory in 0 until AvatarConfig.ACCESSORY_COUNT)
            assertTrue(c.clothing in 0 until AvatarConfig.CLOTHING_COUNT)
            assertTrue(c.clothingColor in 0 until AvatarConfig.CLOTHING_COLOR_COUNT)
            assertTrue(c.headwear in 0 until AvatarConfig.HEADWEAR_COUNT)
            assertTrue(c.background in 0 until AvatarConfig.BACKGROUND_COUNT)
            assertTrue(c.frame in 0 until AvatarConfig.FRAME_COUNT)
            assertTrue(c.effect in 0 until AvatarConfig.EFFECT_COUNT)
            assertEquals(c, c.normalized())
        }
    }

    @Test
    fun randomizeIsDeterministicPerSeed() {
        val a = AvatarConfig().randomized(kotlin.random.Random(1234))
        val b = AvatarConfig().randomized(kotlin.random.Random(1234))
        assertEquals(a, b)
    }
}
