package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelFavoritesTest {

    @Test
    fun serializeAndParseRoundTripPreservesModelAndProvider() {
        val entries = listOf(
            FavoriteModelEntry("deepseek/deepseek-v4-flash", "baidu/fp8", "Baidu", "★最安・約69%削減"),
            FavoriteModelEntry("deepseek/deepseek-v4.1-flash-1017", "relace/fp4", "Relace"),
            FavoriteModelEntry("qwen/qwen4-35b-a3b", null, null)
        )
        val json = ModelFavorites.serializeJson(entries)
        val parsed = ModelFavorites.parseJson(json)
        assertEquals(3, parsed.size)
        assertEquals("deepseek/deepseek-v4-flash", parsed[0].modelId)
        assertEquals("baidu/fp8", parsed[0].providerTag)
        assertEquals("Baidu", parsed[0].providerName)
        assertEquals("★最安・約69%削減", parsed[0].memo)
        assertEquals("qwen/qwen4-35b-a3b", parsed[2].modelId)
        assertNull(parsed[2].providerTag)
        assertNull(parsed[2].providerName)
    }

    @Test
    fun sameModelWithDifferentProvidersAreDistinctEntries() {
        val entries = listOf(
            FavoriteModelEntry("deepseek/deepseek-v4.1-flash-1017", "relace/fp4", "Relace"),
            FavoriteModelEntry("deepseek/deepseek-v4.1-flash-1017", "deepinfra/fp8/flex", "DeepInfra"),
            FavoriteModelEntry("deepseek/deepseek-v4.1-flash-1017", "relace/fp4", "Relace Duplicate")
        )
        val parsed = ModelFavorites.parseJson(ModelFavorites.serializeJson(entries))
        assertEquals(2, parsed.size)
        assertEquals(
            setOf("relace/fp4", "deepinfra/fp8/flex"),
            ModelFavorites.favoriteTagsForModel(parsed, "deepseek/deepseek-v4.1-flash-1017")
        )
        assertTrue(ModelFavorites.isFavorited(parsed, "deepseek/deepseek-v4.1-flash-1017", "relace/fp4"))
        assertFalse(ModelFavorites.isFavorited(parsed, "deepseek/deepseek-v4.1-flash-1017", null))
    }

    @Test
    fun syncKeyIsWatchedByRealtimeCloudSync() {
        assertTrue(ChatRealtimeCloudSync.isWatchedSettingsKey(ModelFavorites.SYNC_KEY))
    }

    @Test
    fun parseAndSerializePreservesUnknownFutureFields() {
        val raw = """[{"modelId":"deepseek/deepseek-v4-flash","providerTag":"baidu/fp8","providerName":"Baidu","memo":"安い","futureBadge":"eco","priority":1}]"""
        val parsed = ModelFavorites.parseJson(raw)
        assertEquals(1, parsed.size)
        val reserialized = ModelFavorites.serializeJson(parsed)
        val reparsed = ModelFavorites.parseJson(reserialized)
        assertEquals("eco", reparsed[0].extraFields["futureBadge"])
        assertEquals(1, reparsed[0].extraFields["priority"])
    }
}
