package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuilderCardSetApplyPolicyTest {

    private val source = GeneratedImagePresetPolicy.Source(
        cardStates = linkedMapOf("a" to 1, "b" to 2, "gone" to 3),
        randomPickedIds = setOf("b"),
        randomEnabledCategories = setOf("背景"),
        width = 720,
        height = 1280,
        steps = 20,
        sampler = "Euler a",
        thumbnail = "http://pc/x.png"
    )

    @Test
    fun asIsModeKeepsPicksFixedAndCategoriesOff() {
        val mode = GeneratedImagePresetPolicy.FromImageMode.INDIVIDUAL_CARDS
        val selection = BuilderCardSetApplyPolicy.selectionFor(source, mode, setOf("a", "b", "c"))
        assertEquals(mapOf("a" to 1, "b" to 2), selection)
        assertTrue(BuilderCardSetApplyPolicy.randomCategoriesFor(source, mode).isEmpty())
    }

    @Test
    fun randomizerModeDropsPicksAndKeepsCategories() {
        val mode = GeneratedImagePresetPolicy.FromImageMode.KEEP_RANDOMIZER
        val selection = BuilderCardSetApplyPolicy.selectionFor(source, mode, setOf("a", "b", "c"))
        assertEquals(mapOf("a" to 1), selection)
        assertEquals(setOf("背景"), BuilderCardSetApplyPolicy.randomCategoriesFor(source, mode))
    }

    @Test
    fun labelsCarryCountsAndMode() {
        assertTrue(BuilderCardSetApplyPolicy.requestedLabel(3).contains("3"))
        assertTrue(BuilderCardSetApplyPolicy.appliedLabel(3, emptySet()).contains("3"))
        assertTrue(BuilderCardSetApplyPolicy.appliedLabel(3, setOf("背景")).contains("1"))
        assertTrue(BuilderCardSetApplyPolicy.MODE_AS_IS_LABEL.isNotEmpty())
        assertTrue(BuilderCardSetApplyPolicy.MODE_RANDOMIZER_LABEL.isNotEmpty())
        assertTrue(BuilderCardSetApplyPolicy.appliedLabel(3, emptySet(), 1100 to 2200).contains("1100×2200"))
        assertTrue(BuilderCardSetApplyPolicy.MISSING_CARDS.isNotEmpty())
        assertTrue(BuilderCardSetApplyPolicy.EMPTY_CARDS.isNotEmpty())
    }

    @Test
    fun resolutionForReturnsRecordedDimensionsAndNullWhenMissing() {
        val custom = source.copy(width = 1100, height = 2200, hasResolution = true)
        assertEquals(1100 to 2200, BuilderCardSetApplyPolicy.resolutionFor(custom))

        val missing = source.copy(hasResolution = false)
        assertNull(BuilderCardSetApplyPolicy.resolutionFor(missing))
    }
}
