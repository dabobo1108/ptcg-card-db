package com.ptcgl.translator

import com.ptcgl.translator.capture.RoiCropper
import com.ptcgl.translator.translate.FuzzyMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslatorCoreUnitTest {

    @Test
    fun testPortrait1280x2772RoiCoversTopCardNameAndBottomCode() {
        val roi = RoiCropper.computeAdaptiveCardRoi(1280, 2772)
        assertEquals(0.04f, roi.leftRatio, 0.001f)
        assertEquals(0.07f, roi.topRatio, 0.001f)
        assertEquals(0.96f, roi.rightRatio, 0.001f)
        assertEquals(0.72f, roi.bottomRatio, 0.001f)
    }

    @Test
    fun testLandscape2772x1280RoiIsCenteredAndValid() {
        val roi = RoiCropper.computeAdaptiveCardRoi(2772, 1280)
        assertTrue(roi.leftRatio in 0.20f..0.36f)
        assertTrue(roi.rightRatio in 0.64f..0.80f)
        assertEquals(1.0f, roi.leftRatio + roi.rightRatio, 0.01f)
    }

    @Test
    fun testFuzzyMatcherHandlesPokemonAccentsAndOcrTypos() {
        assertEquals("pokemon ex", FuzzyMatcher.normalizeName("Pokémon ex"))
        assertEquals(1.0, FuzzyMatcher.similarity("Reshiram", "Reshiram"), 0.001)
        assertTrue(FuzzyMatcher.similarity("AMakuhita", "Makuhita") >= 0.85)
        assertTrue(FuzzyMatcher.similarity("Burning Fare", "Burning Flare") >= 0.90)
    }

    @Test
    fun testHashDiffDetection() {
        val h1 = 0b101010101010L
        val h2 = 0b101010101011L
        val h3 = 0b010101010101L
        assertEquals(1, RoiCropper.hammingDistance(h1, h2))
        assertTrue(RoiCropper.isScreenUnchanged(h1, h2, threshold = 4))
        assertFalse(RoiCropper.isScreenUnchanged(h1, h3, threshold = 4))
    }
}
