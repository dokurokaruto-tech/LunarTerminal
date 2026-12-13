package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PachinkoSGamePolicyTest {

    @Test
    fun configRoundTripPreservesAllDriveEditableFields() {
        val cfg = PachinkoSGamePolicy.Config(
            enabled = true,
            hitRatePercent = 42,
            rushContinueRatePercent = 70,
            ceilingMissCount = 4,
            rushDurationTurns = 5,
            superHitRatePercent = 25,
            choiceCSuggestRule = "Cはおねだり",
            missDirective = "通常継続",
            rushDirectiveLv1 = "S1",
            rushDirectiveLv2 = "S2",
            rushDirectiveLv3 = "S3"
        )
        val parsed = PachinkoSGamePolicy.parseConfigJson(PachinkoSGamePolicy.serializeConfigJson(cfg))
        assertEquals(cfg, parsed)
    }

    @Test
    fun ceilingGuaranteesHitOnConfiguredMissCount() {
        val cfg = PachinkoSGamePolicy.Config(hitRatePercent = 10, ceilingMissCount = 3, rushDurationTurns = 3)
        var state = PachinkoSGamePolicy.State()

        val (s1, r1) = PachinkoSGamePolicy.evaluateRoll(cfg, state, rollPercent = 99, superRollPercent = 99)
        assertFalse(r1.isHit)
        assertEquals(1, s1.missStreak)

        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(cfg, s1, rollPercent = 99, superRollPercent = 99)
        assertFalse(r2.isHit)
        assertEquals(2, s2.missStreak)

        // 3回目（missStreak == ceilingMissCount - 1）は rollPercent=99 でも天井確定！
        val (s3, r3) = PachinkoSGamePolicy.evaluateRoll(cfg, s2, rollPercent = 99, superRollPercent = 99)
        assertTrue(r3.isHit)
        assertTrue(r3.isCeiling)
        assertEquals(PachinkoSGamePolicy.Outcome.HIT_CEILING, r3.outcome)
        assertEquals(0, s3.missStreak)
        assertEquals(2, s3.rushLevel)
        assertEquals(2, s3.rushRemainingTurns)
    }

    @Test
    fun rushHitUpgradesLevelUpToLv3() {
        val cfg = PachinkoSGamePolicy.Config(rushContinueRatePercent = 80, rushDurationTurns = 3)
        val inRushLv1 = PachinkoSGamePolicy.State(rushRemainingTurns = 2, rushLevel = 1)

        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(cfg, inRushLv1, rollPercent = 10, superRollPercent = 50)
        assertTrue(r2.isHit)
        assertEquals(PachinkoSGamePolicy.Outcome.RUSH_UPGRADE, r2.outcome)
        assertEquals(2, s2.rushLevel)

        val (s3, r3) = PachinkoSGamePolicy.evaluateRoll(cfg, s2, rollPercent = 10, superRollPercent = 50)
        assertTrue(r3.isHit)
        assertEquals(PachinkoSGamePolicy.Outcome.RUSH_UPGRADE, r3.outcome)
        assertEquals(3, s3.rushLevel)
        assertEquals("UR", r3.rarityLabel)
    }

    @Test
    fun syncKeyIsWatchedByRealtimeCloudSync() {
        assertTrue(ChatRealtimeCloudSync.isWatchedSettingsKey(PachinkoSGamePolicy.CONFIG_SYNC_KEY))
    }
}
