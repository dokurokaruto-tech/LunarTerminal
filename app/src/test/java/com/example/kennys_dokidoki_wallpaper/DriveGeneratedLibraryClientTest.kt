package com.example.kennys_dokidoki_wallpaper

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DriveGeneratedLibraryClientTest {

    @Test
    fun parseMetadataIndex_extractsTagsCardStatesAndParameters() {
        val raw = JSONObject(
            """
            {
              "GEN_20261126_0001.png": {
                "tags": ["ハルウララ", "朝", "ハルウララ", "  "],
                "card_states": { "q-1": 1, "c-2": 3, "invalid": 9 },
                "parameters": {
                  "width": 1100,
                  "height": 2200,
                  "steps": 30,
                  "sampler_name": "Euler a",
                  "prompt": "masterpiece, haru urara",
                  "negative_prompt": "low quality",
                  "seed": 4116316790
                },
                "random_picked_ids": ["r-1", "r-2"],
                "random_categories": ["pose"]
              }
            }
            """.trimIndent()
        )

        val parsed = DriveGeneratedLibraryClient.parseMetadataIndex(raw)
        val meta = parsed["GEN_20261126_0001.png"]
        assertNotNull(meta)
        assertEquals(listOf("ハルウララ", "朝"), meta!!.tags)
        assertEquals(mapOf("q-1" to 1, "c-2" to 3), meta.cardStates)
        assertEquals(1100, meta.width)
        assertEquals(2200, meta.height)
        assertEquals(30, meta.steps)
        assertEquals("Euler a", meta.sampler)
        assertEquals("masterpiece, haru urara", meta.prompt)
        assertEquals("low quality", meta.negativePrompt)
        assertEquals(4116316790L, meta.seed)
        assertEquals(setOf("r-1", "r-2"), meta.randomPickedIds)
        assertEquals(setOf("pose"), meta.randomEnabledCategories)
        assertEquals(meta, parsed["gen_20261126_0001.png"])
    }

    @Test
    fun parseMetadataIndex_handlesEmptyOrPartialEntryGracefully() {
        val raw = JSONObject("""{"img.png": {}}""")
        val parsed = DriveGeneratedLibraryClient.parseMetadataIndex(raw)
        val meta = parsed["img.png"]
        assertNotNull(meta)
        assertEquals(emptyList<String>(), meta!!.tags)
        assertEquals(emptyMap<String, Int>(), meta.cardStates)
        assertNull(meta.seed)
        assertNull(meta.prompt)
    }
}
