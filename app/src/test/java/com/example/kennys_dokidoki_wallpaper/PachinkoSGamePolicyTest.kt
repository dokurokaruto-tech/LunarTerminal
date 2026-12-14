package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PachinkoSGamePolicyTest {

    @Test
    fun configJsonRoundTripPreservesAllRouletteFields() {
        val original = PachinkoSGamePolicy.Config(
            enabled = true,
            hitRatePercent = 42,
            rushContinueRatePercent = 70,
            ceilingMissCount = 4,
            rushDurationTurns = 5,
            superHitRatePercent = 25,
            yHitRatePercent = 48,
            yRushContinueRatePercent = 72,
            yCeilingMissCount = 3,
            choiceCSuggestRule = "custom-roulette-rule",
            affectionateDirective = "custom-affectionate",
            missDirective = "custom-miss",
            rushDirectiveLv1 = "custom-lv1",
            rushDirectiveLv2 = "custom-lv2",
            rushDirectiveLv3 = "custom-lv3",
            yMissDirective = "custom-y-miss",
            yRushDirectiveLv1 = "custom-y-lv1",
            yRushDirectiveLv2 = "custom-y-lv2",
            yRushDirectiveLv3 = "custom-y-lv3",
            actionTeaserMode = true,
            actionTeaserSuggestRule = "custom-teaser-rule",
            actionTeaserMissAddon = "custom-teaser-miss",
            actionTeaserYMissAddon = "custom-teaser-y-miss",
            preSadisticNoMazoRule = "custom-no-mazo"
        )
        val json = PachinkoSGamePolicy.serializeConfigJson(original)
        val restored = PachinkoSGamePolicy.parseConfigJson(json)
        assertEquals(original, restored)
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

        // 3回目はロール99でも天井確定でSSR(Lv2)大当たり
        val (s3, r3) = PachinkoSGamePolicy.evaluateRoll(cfg, s2, rollPercent = 99, superRollPercent = 99)
        assertTrue(r3.isHit)
        assertTrue(r3.isCeiling)
        assertEquals(PachinkoSGamePolicy.Outcome.HIT_CEILING, r3.outcome)
        assertEquals(2, r3.newLevel)
        assertEquals("SSR", r3.rarityLabel)
        assertEquals(0, s3.missStreak)
    }

    @Test
    fun rushContinuationUpgradesLevelToUr() {
        val cfg = PachinkoSGamePolicy.Config(
            hitRatePercent = 35,
            rushContinueRatePercent = 65,
            rushDurationTurns = 3,
            superHitRatePercent = 0
        )
        val (s1, r1) = PachinkoSGamePolicy.evaluateRoll(cfg, PachinkoSGamePolicy.State(), rollPercent = 5, superRollPercent = 99)
        assertTrue(r1.isHit)
        assertEquals(1, r1.newLevel)
        assertEquals("SR", r1.rarityLabel)
        assertTrue(s1.isInRush)

        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(cfg, s1, rollPercent = 10, superRollPercent = 99)
        assertTrue(r2.isHit)
        assertEquals(PachinkoSGamePolicy.Outcome.RUSH_UPGRADE, r2.outcome)
        assertEquals(2, r2.newLevel)
        assertEquals("SSR", r2.rarityLabel)

        val (s3, r3) = PachinkoSGamePolicy.evaluateRoll(cfg, s2, rollPercent = 10, superRollPercent = 99)
        assertTrue(r3.isHit)
        assertEquals(3, r3.newLevel)
        assertEquals("UR", r3.rarityLabel)
        assertTrue(s3.hasCompletedLv3Climax)
        assertEquals(0, s3.rushRemainingTurns)
        assertEquals(0, s3.rushLevel)
        assertEquals(cfg.postLv3SuggestRule, PachinkoSGamePolicy.effectiveSuggestRule(cfg, s3))
        assertEquals(s3, PachinkoSGamePolicy.parseStateJson(PachinkoSGamePolicy.serializeStateJson(s3)))
    }

    @Test
    fun possessiveRouteTracksSeparateCeilingAndUpgradesIndependently() {
        val cfg = PachinkoSGamePolicy.Config(
            yHitRatePercent = 20,
            yRushContinueRatePercent = 70,
            yCeilingMissCount = 2,
            rushDurationTurns = 3,
            superHitRatePercent = 0
        )
        val initial = PachinkoSGamePolicy.State(missStreak = 4)

        // B枠1回目ハズレ: yMissStreak=1, S枠のmissStreak=4はそのまま保持
        val (s1, r1) = PachinkoSGamePolicy.evaluateRoll(
            cfg, initial, rollPercent = 90, superRollPercent = 99, route = PachinkoSGamePolicy.Route.POSSESSIVE
        )
        assertFalse(r1.isHit)
        assertEquals(PachinkoSGamePolicy.Route.POSSESSIVE, r1.route)
        assertEquals(1, s1.yMissStreak)
        assertEquals(4, s1.missStreak)

        // B枠2回目: 天井確定で独占欲RUSH Lv.2 (SSR) 突入
        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(
            cfg, s1, rollPercent = 90, superRollPercent = 99, route = PachinkoSGamePolicy.Route.POSSESSIVE
        )
        assertTrue(r2.isHit)
        assertTrue(r2.isCeiling)
        assertEquals(PachinkoSGamePolicy.Route.POSSESSIVE, s2.activeRushRoute)
        assertEquals(2, r2.newLevel)
        assertEquals(0, s2.yMissStreak)
        assertEquals(4, s2.missStreak)
    }

    @Test
    fun configSyncKeyIsWatchedByRealtimeCloudSync() {
        assertTrue(ChatRealtimeCloudSync.isWatchedSettingsKey(PachinkoSGamePolicy.CONFIG_SYNC_KEY))
    }

    @Test
    fun missBoostAddsTwentyPercentPerMissAndResetsOnHit() {
        val cfg = PachinkoSGamePolicy.Config(
            hitRatePercent = 35,
            missBoostPercent = 20,
            ceilingMissCount = 5,
            superHitRatePercent = 0
        )
        // 1回目: 35% -> roll=50 でハズレ、次回の期待度は 55% へ上昇
        val (s1, r1) = PachinkoSGamePolicy.evaluateRoll(cfg, PachinkoSGamePolicy.State(), rollPercent = 50, superRollPercent = 99)
        assertFalse(r1.isHit)
        assertEquals(55, PachinkoSGamePolicy.effectiveHitRatePercent(cfg, s1, PachinkoSGamePolicy.Route.SADISTIC))

        // 2回目: 55% -> 同じ roll=50 でも大当たり、当たり後は35%にリセット
        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(cfg, s1, rollPercent = 50, superRollPercent = 99)
        assertTrue(r2.isHit)
        assertEquals(35, PachinkoSGamePolicy.effectiveHitRatePercent(cfg, s2, PachinkoSGamePolicy.Route.SADISTIC))
    }

    @Test
    fun preSadisticHitRuleForbidsMazoBeforeChoiceCHit() {
        assertTrue(PachinkoSGamePolicy.PRE_SADISTIC_HIT_NO_MAZO_RULE.contains("マゾ"))
        assertTrue(PachinkoSGamePolicy.DEFAULT_RUSH_LV1.contains("マゾ"))
    }

    @Test
    fun actionTeaserToggleSwitchesSuggestAndMissDirectivesNonDestructively() {
        val base = PachinkoSGamePolicy.Config(
            choiceCSuggestRule = "spoken-rule",
            actionTeaserSuggestRule = "teaser-rule",
            missDirective = "base-miss",
            actionTeaserMissAddon = "teaser-miss-addon",
            yMissDirective = "base-y-miss",
            actionTeaserYMissAddon = "teaser-y-miss-addon",
            actionTeaserMode = false
        )
        assertEquals("spoken-rule", PachinkoSGamePolicy.effectiveSuggestRule(base))
        assertEquals("base-miss", PachinkoSGamePolicy.effectiveMissDirective(base, PachinkoSGamePolicy.Route.SADISTIC))

        val teaserOn = base.copy(actionTeaserMode = true)
        assertEquals("teaser-rule", PachinkoSGamePolicy.effectiveSuggestRule(teaserOn))
        val sMiss = PachinkoSGamePolicy.effectiveMissDirective(teaserOn, PachinkoSGamePolicy.Route.SADISTIC)
        assertTrue(sMiss.contains("base-miss"))
        assertTrue(sMiss.contains("teaser-miss-addon"))
        val yMiss = PachinkoSGamePolicy.effectiveMissDirective(teaserOn, PachinkoSGamePolicy.Route.POSSESSIVE)
        assertTrue(yMiss.contains("base-y-miss"))
        assertTrue(yMiss.contains("teaser-y-miss-addon"))
    }

    @Test
    fun allPachinkoSettingsKeysAreWatchedByRealtimeCloudSync() {
        assertTrue(ChatRealtimeCloudSync.isWatchedSettingsKey(PachinkoSGamePolicy.CONFIG_SYNC_KEY))
        for (key in ChatRichTextFormatter.PACHINKO_SYNC_STRING_KEYS) {
            assertTrue("String key $key should be watched", ChatRealtimeCloudSync.isWatchedSettingsKey(key))
        }
        for (key in ChatRichTextFormatter.PACHINKO_SYNC_BOOLEAN_KEYS) {
            assertTrue("Boolean key $key should be watched", ChatRealtimeCloudSync.isWatchedSettingsKey(key))
        }
    }

    @Test
    fun sRushPresetsRoundTripAndLockSelectedRouteAcrossLevels() {
        val cfg = PachinkoSGamePolicy.Config(
            hitRatePercent = 100,
            rushContinueRatePercent = 100,
            superHitRatePercent = 0,
            rushDurationTurns = 3,
            sRushPresets = listOf(
                PachinkoSGamePolicy.SRushPreset("humiliation", "屈辱ルート", true, "H-LV1", "H-LV2", "H-LV3"),
                PachinkoSGamePolicy.SRushPreset("reverse_camera", "逆撮影ルート", true, "C-LV1", "C-LV2", "C-LV3")
            )
        )
        assertEquals(cfg, PachinkoSGamePolicy.parseConfigJson(PachinkoSGamePolicy.serializeConfigJson(cfg)))

        // 初当たりで index=1 (reverse_camera) を抽選
        val (s1, r1) = PachinkoSGamePolicy.evaluateRoll(cfg, PachinkoSGamePolicy.State(), rollPercent = 0, superRollPercent = 99, presetRollIndex = 1)
        assertEquals("reverse_camera", s1.activePresetId)
        assertTrue(r1.directiveForThisTurn.contains("C-LV1"))
        assertTrue(r1.headline.contains("逆撮影ルート"))

        // Lv.2 昇格時は presetRollIndex=0 が渡されても、同じ reverse_camera ルートが維持される
        val (s2, r2) = PachinkoSGamePolicy.evaluateRoll(cfg, s1, rollPercent = 0, superRollPercent = 99, presetRollIndex = 0)
        assertEquals("reverse_camera", s2.activePresetId)
        assertTrue(r2.directiveForThisTurn.contains("C-LV2"))

        // Lv.3 到達で reverse_camera の Lv.3 指示書が採用され、セッション完走フラグが立つ
        val (s3, r3) = PachinkoSGamePolicy.evaluateRoll(cfg, s2, rollPercent = 0, superRollPercent = 99, presetRollIndex = 0)
        assertTrue(r3.directiveForThisTurn.contains("C-LV3"))
        assertTrue(s3.hasCompletedLv3Climax)
        assertEquals("", s3.activePresetId)
    }

    @Test
    fun rushEndedAppliesOneTurnCooldownWhenEnabledAndSkipsWhenDisabled() {
        val cfgOn = PachinkoSGamePolicy.Config(
            hitRatePercent = 100,
            rushContinueRatePercent = 10,
            superHitRatePercent = 0,
            cooldownAfterRushEnded = true
        )
        val (hitState, _) = PachinkoSGamePolicy.evaluateRoll(cfgOn, PachinkoSGamePolicy.State(), rollPercent = 0, superRollPercent = 99)
        assertEquals(0, hitState.cCooldownTurns)

        // 継続抽選失敗 (roll=99 >= 10) -> RUSH_ENDED で cCooldownTurns = 1
        val (endedState, endedRes) = PachinkoSGamePolicy.evaluateRoll(cfgOn, hitState, rollPercent = 99, superRollPercent = 99)
        assertEquals(PachinkoSGamePolicy.Outcome.RUSH_ENDED, endedRes.outcome)
        assertEquals(1, endedState.cCooldownTurns)
        assertEquals(0, endedState.bCooldownTurns)
        assertEquals(endedState, PachinkoSGamePolicy.parseStateJson(PachinkoSGamePolicy.serializeStateJson(endedState)))

        // 別ルート(B)を1回回すと C のクールダウンが 0 に戻る
        val (afterOtherTurn, _) = PachinkoSGamePolicy.evaluateRoll(cfgOn, endedState, rollPercent = 99, superRollPercent = 99, route = PachinkoSGamePolicy.Route.POSSESSIVE)
        assertEquals(0, afterOtherTurn.cCooldownTurns)

        // OFF のときはクールダウンが付かない
        val cfgOff = cfgOn.copy(cooldownAfterRushEnded = false)
        val (endedOff, _) = PachinkoSGamePolicy.evaluateRoll(cfgOff, hitState, rollPercent = 99, superRollPercent = 99)
        assertEquals(0, endedOff.cCooldownTurns)
    }

    @Test
    fun midRushDirectivesForbidPrematureEndingWhileLv3AllowsClimaxConclusion() {
        val cfg = PachinkoSGamePolicy.Config(enabled = true)
        val lv1 = PachinkoSGamePolicy.directiveForLevel(cfg, level = 1, remainingAfterThisTurn = 2)
        val lv2 = PachinkoSGamePolicy.directiveForLevel(cfg, level = 2, remainingAfterThisTurn = 2)
        val lv3 = PachinkoSGamePolicy.directiveForLevel(cfg, level = 3, remainingAfterThisTurn = 0)
        assertTrue(lv1.contains("途中終了禁止"))
        assertTrue(lv2.contains("途中終了禁止"))
        assertFalse(lv3.contains("途中終了禁止"))
    }

    @Test
    fun urRollMarksClimaxCompleteWithoutImmediatelyEnteringPillowTalk() {
        val cfg = PachinkoSGamePolicy.Config(enabled = true)
        val lv2State = PachinkoSGamePolicy.State(
            rushRemainingTurns = 2,
            rushLevel = 2,
            activeRushRoute = PachinkoSGamePolicy.Route.SADISTIC
        )
        val (s3, _) = PachinkoSGamePolicy.evaluateRoll(cfg, lv2State, rollPercent = 0, superRollPercent = 50)
        assertTrue(s3.hasCompletedLv3Climax)
        assertFalse(s3.hasEnteredPillowTalk)
        val entered = s3.copy(hasEnteredPillowTalk = true)
        assertEquals(entered, PachinkoSGamePolicy.parseStateJson(PachinkoSGamePolicy.serializeStateJson(entered)))
    }

    @Test
    fun srLastsTwoTurnsAfterHitAndSsrLastsThreeTurnsAfterHitForBothRoutes() {
        val cfg = PachinkoSGamePolicy.Config(
            enabled = true,
            rushDurationTurns = 3,
            rushDurationTurnsLv2 = 4,
            superHitRatePercent = 0
        )
        for (route in listOf(PachinkoSGamePolicy.Route.SADISTIC, PachinkoSGamePolicy.Route.POSSESSIVE)) {
            val (srState, srRes) = PachinkoSGamePolicy.evaluateRoll(
                cfg, PachinkoSGamePolicy.State(), rollPercent = 0, superRollPercent = 99, route = route
            )
            assertEquals(1, srRes.newLevel)
            assertEquals(2, srState.rushRemainingTurns)
            assertEquals(3, srRes.remainingTurns)

            val (ssrState, ssrRes) = PachinkoSGamePolicy.evaluateRoll(
                cfg, srState, rollPercent = 0, superRollPercent = 99, route = route
            )
            assertEquals(2, ssrRes.newLevel)
            assertEquals(3, ssrState.rushRemainingTurns)
            assertEquals(4, ssrRes.remainingTurns)
        }
    }
}
