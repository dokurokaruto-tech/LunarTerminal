package com.example.kennys_dokidoki_wallpaper

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicLockMediaSwitcherTest {

    @After
    fun tearDown() {
        ExternalMediaHub.closeMediaSwitcher()
    }

    private fun sampleExternalSession(pkg: String, label: String, title: String): ExternalMediaSessionInfo {
        return ExternalMediaSessionInfo(
            packageName = pkg,
            appLabel = label,
            title = title,
            artist = "Artist",
            album = "Album",
            artwork = null,
            artworkKey = "art:$pkg",
            isPlaying = true,
            positionMs = 10_000L,
            durationMs = 180_000L,
            playbackSpeed = 1.0f,
            lastUpdateElapsedMs = 0L,
            canSkipNext = true,
            canSkipPrevious = true,
            canSeek = true
        )
    }

    @Test
    fun externalMediaState_defaultsToLocalModeUntilUserSwitchesManually() {
        val defaultState = ExternalMediaState()
        assertTrue("External media should default to preferLocalMode=true", defaultState.preferLocalMode)
        assertFalse(
            "Switch icon should be hidden when no external sessions exist",
            MusicWallpaperRenderer.hasSwitchableExternalMedia(defaultState, null)
        )
    }

    @Test
    fun lockOverlayStrip_hidesTitleSwitcherWhenNoExternalMediaAndShowsWhenAvailable() {
        val w = 1080f
        val h = 2400f
        val layout = MusicWallpaperLayoutStore.activeLockLayout.value
        val titleBounds = MusicWallpaperRenderer.titleSwitcherBounds(w, h, layout)

        val emptyExtState = ExternalMediaState(
            enabled = true,
            hasPermission = true,
            activeSession = null,
            availableSessions = emptyList(),
            preferLocalMode = true
        )
        val noExtHit = MusicWallpaperRenderer.hitTestForBounds(
            w = w,
            h = h,
            x = titleBounds.centerX(),
            y = titleBounds.centerY(),
            layout = layout,
            isMediaSwitcherOpen = false,
            extState = emptyExtState,
            externalSession = null
        )
        assertEquals(MusicWallpaperHit.None, noExtHit)

        val brave = sampleExternalSession("com.brave.browser", "Brave", "Lo-Fi Radio")
        val extState = ExternalMediaState(
            enabled = true,
            hasPermission = true,
            activeSession = null,
            availableSessions = listOf(brave),
            preferLocalMode = true
        )
        assertTrue(MusicWallpaperRenderer.hasSwitchableExternalMedia(extState, null))

        val closedStrip = MusicWallpaperRenderer.controlsStripBounds(
            w = w,
            h = h,
            layout = layout,
            isMediaSwitcherOpen = false,
            extState = extState,
            externalSession = null
        )
        assertTrue("Closed lock overlay strip should include track title top when external media exists", closedStrip.top <= titleBounds.top)
        assertTrue("Closed lock overlay strip should include track title bottom when external media exists", closedStrip.bottom >= titleBounds.bottom)
        assertTrue("Closed lock overlay strip should include track title left when external media exists", closedStrip.left <= titleBounds.left)
        assertTrue("Closed lock overlay strip should include track title right when external media exists", closedStrip.right >= titleBounds.right)

        val hit = MusicWallpaperRenderer.hitTestForBounds(
            w = w,
            h = h,
            x = titleBounds.centerX(),
            y = titleBounds.centerY(),
            layout = layout,
            isMediaSwitcherOpen = false,
            extState = extState,
            externalSession = null
        )
        assertEquals(MusicWallpaperHit.ToggleMediaSwitcher, hit)
    }

    @Test
    fun lockOverlayExpandedSwitcher_coversDropdownRowsAndSelectsSources() {
        val w = 1080f
        val h = 2400f
        val layout = MusicWallpaperLayoutStore.activeLockLayout.value
        val brave = sampleExternalSession("com.brave.browser", "Brave", "Lo-Fi Radio")
        val yt = sampleExternalSession("com.google.android.youtube", "YouTube", "Live Concert")
        val extState = ExternalMediaState(
            enabled = true,
            hasPermission = true,
            activeSession = brave,
            availableSessions = listOf(brave, yt),
            preferLocalMode = false
        )
        val localState = MusicPlayerController.state.value
        val library = MusicLibraryStore.snapshot.value

        val rows = MusicWallpaperRenderer.buildMediaSwitcherRows(
            state = localState,
            library = library,
            extState = extState,
            externalSession = brave
        )
        val geometry = MusicWallpaperRenderer.computeMediaSwitcherDropdownGeometry(w, h, layout, rows)
        val openStrip = MusicWallpaperRenderer.controlsStripBounds(
            w = w,
            h = h,
            layout = layout,
            isMediaSwitcherOpen = true,
            state = localState,
            library = library,
            extState = extState,
            externalSession = brave
        )

        assertTrue("Open strip must cover dropdown panel top", openStrip.top <= geometry.panelRect.top)
        assertTrue("Open strip must cover dropdown panel bottom", openStrip.bottom >= geometry.panelRect.bottom)
        assertTrue("Open strip must cover dropdown panel left", openStrip.left <= geometry.panelRect.left)
        assertTrue("Open strip must cover dropdown panel right", openStrip.right >= geometry.panelRect.right)

        // Row 0 -> LunarTune (null packageName)
        val localRow = geometry.rowRects[0]
        assertEquals(
            MusicWallpaperHit.SelectMediaSource(null),
            MusicWallpaperRenderer.hitTestForBounds(
                w = w,
                h = h,
                x = localRow.centerX(),
                y = localRow.centerY(),
                layout = layout,
                isMediaSwitcherOpen = true,
                state = localState,
                library = library,
                extState = extState,
                externalSession = brave
            )
        )

        // Row 1 -> Brave
        val braveRow = geometry.rowRects[1]
        assertEquals(
            MusicWallpaperHit.SelectMediaSource("com.brave.browser"),
            MusicWallpaperRenderer.hitTestForBounds(
                w = w,
                h = h,
                x = braveRow.centerX(),
                y = braveRow.centerY(),
                layout = layout,
                isMediaSwitcherOpen = true,
                state = localState,
                library = library,
                extState = extState,
                externalSession = brave
            )
        )

        // Row 2 -> YouTube
        val ytRow = geometry.rowRects[2]
        assertEquals(
            MusicWallpaperHit.SelectMediaSource("com.google.android.youtube"),
            MusicWallpaperRenderer.hitTestForBounds(
                w = w,
                h = h,
                x = ytRow.centerX(),
                y = ytRow.centerY(),
                layout = layout,
                isMediaSwitcherOpen = true,
                state = localState,
                library = library,
                extState = extState,
                externalSession = brave
            )
        )

        // Tap outside dropdown -> DismissMediaSwitcher
        assertEquals(
            MusicWallpaperHit.DismissMediaSwitcher,
            MusicWallpaperRenderer.hitTestForBounds(
                w = w,
                h = h,
                x = 20f,
                y = 20f,
                layout = layout,
                isMediaSwitcherOpen = true,
                state = localState,
                library = library,
                extState = extState,
                externalSession = brave
            )
        )
    }

    @Test
    fun externalMediaHub_mediaSwitcherState_togglesAndClosesCleanly() {
        assertFalse(ExternalMediaHub.mediaSwitcherOpen.value)
        assertTrue(ExternalMediaHub.toggleMediaSwitcher())
        assertTrue(ExternalMediaHub.mediaSwitcherOpen.value)
        ExternalMediaHub.closeMediaSwitcher()
        assertFalse(ExternalMediaHub.mediaSwitcherOpen.value)
    }
}
