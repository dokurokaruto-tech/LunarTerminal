package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionOverlayRuleEngineTest {

    @Test
    fun configRoundTripPreservesAllRuleFields() {
        val original = TransitionOverlayConfig(
            globalEnabled = true,
            assetThemeId = "live2d_vivid_wave",
            rules = listOf(
                TransitionOverlayRule(
                    id = "custom_shutter",
                    label = "カスタム遷移",
                    enabled = true,
                    trigger = TransitionTriggerSpec(TransitionTriggerType.UI_ACTION, "menu_icon_tap"),
                    animation = "shutter0",
                    loopRange = TransitionLoopRange(66, 201),
                    minDurationMs = 450L,
                    timeoutMs = 2000L,
                    dismissPolicy = TransitionDismissPolicy.TARGET_READY,
                    blockInput = false,
                    priority = 77,
                    cooldownMs = 500L,
                    fallback = TransitionFallbackPolicy.PROCEDURAL
                )
            )
        )

        val jsonStr = original.toJson().toString()
        val restored = TransitionOverlayConfig.fromJsonString(jsonStr)

        assertEquals(original.globalEnabled, restored.globalEnabled)
        assertEquals(original.assetThemeId, restored.assetThemeId)
        assertEquals(1, restored.rules.size)
        val r = restored.rules.first()
        assertEquals("custom_shutter", r.id)
        assertEquals("カスタム遷移", r.label)
        assertTrue(r.enabled)
        assertEquals(TransitionTriggerType.UI_ACTION, r.trigger.type)
        assertEquals("menu_icon_tap", r.trigger.target)
        assertEquals("shutter0", r.animation)
        assertEquals(TransitionLoopRange(66, 201), r.loopRange)
        assertEquals(450L, r.minDurationMs)
        assertEquals(2000L, r.timeoutMs)
        assertEquals(TransitionDismissPolicy.TARGET_READY, r.dismissPolicy)
        assertFalse(r.blockInput)
        assertEquals(77, r.priority)
        assertEquals(500L, r.cooldownMs)
        assertEquals(TransitionFallbackPolicy.PROCEDURAL, r.fallback)
    }

    @Test
    fun defaultDemoConfigIncludesRequiredDemoTriggers() {
        val config = TransitionOverlayConfig()
        val engine = TransitionOverlayRuleEngine()

        val aiGesture = engine.matchRule(
            config,
            TransitionTriggerType.UI_ACTION,
            TransitionOverlayConfig.TARGET_HOME_AI_CHAT_GESTURE,
            nowMs = 1000L
        )
        assertNotNull(aiGesture)
        assertEquals(TransitionOverlayConfig.ANIM_SHUTTER_1, aiGesture?.animation)

        val menuTap = engine.matchRule(
            config,
            TransitionTriggerType.UI_ACTION,
            TransitionOverlayConfig.TARGET_MENU_ICON_TAP,
            nowMs = 1000L
        )
        assertNotNull(menuTap)
        assertEquals(TransitionOverlayConfig.ANIM_SHUTTER_0, menuTap?.animation)
        assertEquals(TransitionLoopRange(66, 201), menuTap?.loopRange)

        val loadStart = engine.matchRule(
            config,
            TransitionTriggerType.LIFECYCLE,
            TransitionOverlayConfig.TARGET_SCREEN_LOAD_START,
            nowMs = 1000L
        )
        assertNotNull(loadStart)
        assertEquals(TransitionOverlayConfig.ANIM_SHUTTER_2, loadStart?.animation)
    }

    @Test
    fun higherPriorityRuleWinsAndCooldownPreventsRapidRefire() {
        val low = TransitionOverlayRule(
            id = "low",
            enabled = true,
            trigger = TransitionTriggerSpec(TransitionTriggerType.UI_ACTION, "menu_icon_tap"),
            animation = "shutter3",
            priority = 20,
            cooldownMs = 500L
        )
        val high = TransitionOverlayRule(
            id = "high",
            enabled = true,
            trigger = TransitionTriggerSpec(TransitionTriggerType.UI_ACTION, "menu_icon_tap"),
            animation = "shutter1",
            priority = 90,
            cooldownMs = 500L
        )
        val config = TransitionOverlayConfig(globalEnabled = true, rules = listOf(low, high))
        val engine = TransitionOverlayRuleEngine()

        val first = engine.matchRule(config, TransitionTriggerType.UI_ACTION, "menu_icon_tap", nowMs = 1000L)
        assertEquals("high", first?.id)
        engine.recordFired("high", nowMs = 1000L)

        // Within cooldown of 'high', 'low' is still eligible
        val second = engine.matchRule(config, TransitionTriggerType.UI_ACTION, "menu_icon_tap", nowMs = 1200L)
        assertEquals("low", second?.id)

        // Once cooldown passes, 'high' wins again
        val third = engine.matchRule(config, TransitionTriggerType.UI_ACTION, "menu_icon_tap", nowMs = 1600L)
        assertEquals("high", third?.id)
    }

    @Test
    fun globalDisabledMatchesNothing() {
        val config = TransitionOverlayConfig(globalEnabled = false)
        val engine = TransitionOverlayRuleEngine()
        assertNull(
            engine.matchRule(
                config,
                TransitionTriggerType.UI_ACTION,
                TransitionOverlayConfig.TARGET_MENU_ICON_TAP,
                nowMs = 1000L
            )
        )
    }

    @Test
    fun dismissPoliciesRespectMinDurationTargetReadyAndTimeout() {
        // Before minDurationMs -> never dismiss (unless timeout reached)
        assertFalse(
            TransitionOverlayRuleEngine.shouldDismiss(
                policy = TransitionDismissPolicy.TARGET_READY,
                elapsedMs = 300L,
                minDurationMs = 500L,
                timeoutMs = 2000L,
                animationFinished = true,
                targetReady = true
            )
        )
        // After minDurationMs with targetReady -> dismiss
        assertTrue(
            TransitionOverlayRuleEngine.shouldDismiss(
                policy = TransitionDismissPolicy.TARGET_READY,
                elapsedMs = 520L,
                minDurationMs = 500L,
                timeoutMs = 2000L,
                animationFinished = false,
                targetReady = true
            )
        )
        // ANIMATION_END waits until animation finishes
        assertFalse(
            TransitionOverlayRuleEngine.shouldDismiss(
                policy = TransitionDismissPolicy.ANIMATION_END,
                elapsedMs = 600L,
                minDurationMs = 400L,
                timeoutMs = 2000L,
                animationFinished = false,
                targetReady = true
            )
        )
        assertTrue(
            TransitionOverlayRuleEngine.shouldDismiss(
                policy = TransitionDismissPolicy.ANIMATION_END,
                elapsedMs = 600L,
                minDurationMs = 400L,
                timeoutMs = 2000L,
                animationFinished = true,
                targetReady = false
            )
        )
        // Timeout always forces dismiss
        assertTrue(
            TransitionOverlayRuleEngine.shouldDismiss(
                policy = TransitionDismissPolicy.TIMEOUT_ONLY,
                elapsedMs = 2000L,
                minDurationMs = 400L,
                timeoutMs = 2000L,
                animationFinished = false,
                targetReady = false
            )
        )
    }
}
