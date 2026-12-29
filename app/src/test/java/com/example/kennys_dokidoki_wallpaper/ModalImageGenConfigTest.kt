package com.example.kennys_dokidoki_wallpaper

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModalImageGenConfigTest {

    @Test
    fun normalizeBaseUrl_addsHttpsAndTrimsSlash() {
        assertEquals(
            "https://kenny--lunar-sd-worker-web.modal.run",
            ModalImageGenProtocol.normalizeBaseUrl("  kenny--lunar-sd-worker-web.modal.run/ ")
        )
        assertEquals(
            "http://127.0.0.1:8000",
            ModalImageGenProtocol.normalizeBaseUrl("http://127.0.0.1:8000///")
        )
        assertEquals("", ModalImageGenProtocol.normalizeBaseUrl("   "))
    }

    @Test
    fun mergePromptWithLoraTriggers_appendsUniqueEnabledTriggersOnly() {
        val loras = listOf(
            ModalLoraSpec(name = "bocchi.safetensors", weight = 0.8f, enabled = true, triggerWords = "hitori gotoh, pink hair"),
            ModalLoraSpec(name = "disabled.safetensors", weight = 0.7f, enabled = false, triggerWords = "should_not_appear"),
            ModalLoraSpec(name = "style.safetensors", weight = 0.6f, enabled = true, triggerWords = "Pink Hair, anime coloring")
        )
        val merged = ModalImageGenProtocol.mergePromptWithLoraTriggers("masterpiece, best quality, hitori gotoh", loras)
        assertEquals("masterpiece, best quality, hitori gotoh, pink hair, anime coloring", merged)
    }

    @Test
    fun buildGenerateRequestJson_includesCheckpointAndActiveLoras() {
        val loras = listOf(
            ModalLoraSpec(name = "char_a.safetensors", weight = 0.85f, enabled = true, triggerWords = "char_a"),
            ModalLoraSpec(name = "off.safetensors", weight = 0.5f, enabled = false)
        )
        val json = ModalImageGenProtocol.buildGenerateRequestJson(
            prompt = "1girl, solo",
            negativePrompt = "lowres, bad anatomy",
            width = 1024,
            height = 1024,
            steps = 28,
            cfgScale = 6.5f,
            sampler = "Euler a",
            seed = 123456L,
            checkpoint = "illustriousXL_v10.safetensors",
            loras = loras,
            batchCount = 1
        )

        assertEquals("1girl, solo, char_a", json.getString("prompt"))
        assertEquals("lowres, bad anatomy", json.getString("negative_prompt"))
        assertEquals(1024, json.getInt("width"))
        assertEquals(1024, json.getInt("height"))
        assertEquals(28, json.getInt("steps"))
        assertEquals(123456L, json.getLong("seed"))
        assertEquals("illustriousXL_v10.safetensors", json.getString("checkpoint"))

        val loraArr = json.getJSONArray("loras")
        assertEquals(1, loraArr.length())
        assertEquals("char_a.safetensors", loraArr.getJSONObject(0).getString("name"))
    }

    @Test
    fun parseCatalogJson_readsCheckpointsAndLoras() {
        val raw = JSONObject().apply {
            put("gpu", "L40S")
            put("checkpoints", JSONArray(listOf("modelA.safetensors", "modelB.safetensors")))
            put("loras", JSONArray().apply {
                put(JSONObject().put("name", "lora1.safetensors"))
                put("lora2.safetensors")
            })
        }
        val catalog = ModalImageGenProtocol.parseCatalogJson(raw, nowMs = 999L)
        assertEquals("L40S", catalog.gpu)
        assertEquals(listOf("modelA.safetensors", "modelB.safetensors"), catalog.checkpoints)
        assertEquals(listOf("lora1.safetensors", "lora2.safetensors"), catalog.loras)
        assertEquals(999L, catalog.fetchedAtMs)
    }

    @Test
    fun parseGenerateResponseJson_supportsObjectAndRawBase64Arrays() {
        val objResp = JSONObject().apply {
            put("images", JSONArray().apply {
                put(JSONObject().put("base64", "data:image/png;base64,AAAA").put("seed", 42L).put("filename", "img0.png"))
            })
        }
        val parsedObj = ModalImageGenProtocol.parseGenerateResponseJson(objResp)
        assertEquals(1, parsedObj.size)
        assertEquals("AAAA", parsedObj[0].base64Png)
        assertEquals(42L, parsedObj[0].seed)
        assertEquals("img0.png", parsedObj[0].filename)

        val strResp = JSONObject().apply {
            put("seed", 77L)
            put("images", JSONArray(listOf("BBBB", "CCCC")))
        }
        val parsedStr = ModalImageGenProtocol.parseGenerateResponseJson(strResp)
        assertEquals(2, parsedStr.size)
        assertEquals("BBBB", parsedStr[0].base64Png)
        assertEquals(77L, parsedStr[0].seed)
        assertNull(parsedStr[0].filename)
    }

    @Test
    fun encodeAndDecodeLorasJson_roundTripsCleanly() {
        val input = listOf(
            ModalLoraSpec(name = "a.safetensors", weight = 0.75f, enabled = true, triggerWords = "tag_a"),
            ModalLoraSpec(name = "b.safetensors", weight = 1.1f, enabled = false)
        )
        val encoded = ModalImageGenProtocol.encodeLorasJson(input)
        val decoded = ModalImageGenProtocol.decodeLorasJson(encoded)
        assertEquals(2, decoded.size)
        assertEquals("a.safetensors", decoded[0].name)
        assertTrue(decoded[0].enabled)
        assertEquals("tag_a", decoded[0].triggerWords)
        assertEquals("b.safetensors", decoded[1].name)
        assertFalse(decoded[1].enabled)
    }
}
