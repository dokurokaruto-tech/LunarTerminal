package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRealtimeCloudSyncConfigMergeTest {

    @Test
    fun mergePreservesUntouchedRemoteSettingsAndUnknownKeys() {
        val remote = JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", 2000L)
            put("deviceId", "tablet")
            put("user_persona_prefs", JSONObject().apply {
                put("active_persona_id", "remote_persona")
            })
            put("chat_settings", JSONObject().apply {
                put("ai_system_prompt", "remote_prompt")
                put("openrouter_favorite_entries_v2", """[{"modelId":"deepseek/deepseek-v4-flash","memo":"keep"}]""")
                put("future_unknown_key", "preserve_me")
            })
            put("set_current_images", JSONObject().apply {
                put("albumA", "remote_a.png")
            })
        }.toString()

        val local = JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", 3000L)
            put("deviceId", "phone")
            put("user_persona_prefs", JSONObject().apply {
                put("active_persona_id", "stale_local_persona")
            })
            put("chat_settings", JSONObject().apply {
                put("ai_system_prompt", "local_edited_prompt")
                put("openrouter_favorite_entries_v2", "[]")
            })
            put("set_current_images", JSONObject().apply {
                put("albumA", "stale_a.png")
            })
        }.toString()

        val merged = JSONObject(
            ChatRealtimeCloudSync.mergeChatConfigJson(
                localJson = local,
                remoteJson = remote,
                dirtyKeys = setOf("ai_system_prompt")
            )
        )

        assertEquals("remote_persona", merged.getJSONObject("user_persona_prefs").getString("active_persona_id"))
        val settings = merged.getJSONObject("chat_settings")
        assertEquals("local_edited_prompt", settings.getString("ai_system_prompt"))
        assertTrue(settings.getString("openrouter_favorite_entries_v2").contains("deepseek-v4-flash"))
        assertEquals("preserve_me", settings.getString("future_unknown_key"))
        assertEquals("remote_a.png", merged.getJSONObject("set_current_images").getString("albumA"))
    }

    @Test
    fun mergeWithWildcardStillPreservesUnknownRemoteKeys() {
        val remote = JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", 2000L)
            put("deviceId", "tablet")
            put("user_persona_prefs", JSONObject().apply {
                put("active_persona_id", "old_persona")
                put("future_persona_field", "keep_persona_extra")
            })
            put("chat_settings", JSONObject().apply {
                put("ai_system_prompt", "old_prompt")
                put("future_setting_key", 42)
            })
            put("future_top_level", "keep_top")
        }.toString()

        val local = JSONObject().apply {
            put("version", 1)
            put("updatedAtMs", 3000L)
            put("deviceId", "phone")
            put("user_persona_prefs", JSONObject().apply {
                put("active_persona_id", "new_persona")
            })
            put("chat_settings", JSONObject().apply {
                put("ai_system_prompt", "new_prompt")
            })
        }.toString()

        val merged = JSONObject(
            ChatRealtimeCloudSync.mergeChatConfigJson(
                localJson = local,
                remoteJson = remote,
                dirtyKeys = setOf("*")
            )
        )

        assertEquals("keep_top", merged.getString("future_top_level"))
        assertEquals("new_persona", merged.getJSONObject("user_persona_prefs").getString("active_persona_id"))
        assertEquals("keep_persona_extra", merged.getJSONObject("user_persona_prefs").getString("future_persona_field"))
        assertEquals("new_prompt", merged.getJSONObject("chat_settings").getString("ai_system_prompt"))
        assertEquals(42, merged.getJSONObject("chat_settings").getInt("future_setting_key"))
    }
}
