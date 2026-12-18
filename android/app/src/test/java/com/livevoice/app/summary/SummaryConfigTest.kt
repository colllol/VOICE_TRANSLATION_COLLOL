package com.livevoice.app.summary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kiểm luật chọn endpoint và luật "đủ điều kiện gọi" — hai chỗ dễ khiến người dùng bấm
 * "Tóm tắt" mà không hiểu vì sao không chạy.
 */
class SummaryConfigTest {

    @Test
    fun `endpoint chiu duoc baseUrl co hoac khong co duoi`() {
        assertEquals(
            "https://api.groq.com/openai/v1/chat/completions",
            Summarizer.endpoint("https://api.groq.com/openai/v1"),
        )
        assertEquals(
            "https://api.groq.com/openai/v1/chat/completions",
            Summarizer.endpoint("https://api.groq.com/openai/v1/"),
        )
        // Người dùng dán nguyên URL đầy đủ cũng không được thành .../chat/completions/chat/completions.
        assertEquals(
            "http://10.0.0.5:11434/v1/chat/completions",
            Summarizer.endpoint("http://10.0.0.5:11434/v1/chat/completions"),
        )
    }

    @Test
    fun `ollama khong can key`() {
        val cfg = SummaryConfig(
            presetId = "ollama",
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "qwen2.5:7b",
            apiKey = "",
            enabled = true,
        )
        assertTrue(cfg.readyToCall())
    }

    @Test
    fun `preset tra phi thieu key thi khong goi`() {
        val cfg = SummaryConfig(
            presetId = "openai",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            apiKey = "",
            enabled = true,
        )
        assertFalse(cfg.readyToCall())
    }

    @Test
    fun `chua bat thi khong goi du da co key`() {
        val cfg = SummaryConfig(apiKey = "k", enabled = false)
        assertFalse(cfg.readyToCall())
    }

    @Test
    fun `moi preset co du baseUrl va model`() {
        for (p in SummaryPresets.ALL) {
            assertTrue(p.id.isNotBlank())
            assertTrue(p.baseUrl.startsWith("http"), )
            assertTrue(p.model.isNotBlank())
            assertTrue(p.label.isNotBlank())
        }
    }

    @Test
    fun `http loi duoc dien giai bang tieng Viet`() {
        val m = Summarizer.httpMessage(429, "{\"error\":{\"message\":\"Rate limit reached\"}}")
        assertTrue(m.contains("giới hạn tốc độ"))
        assertTrue(m.contains("Rate limit reached"))
        // Không có JSON thì vẫn phải có câu nghĩa, không văng exception.
        assertTrue(Summarizer.httpMessage(500, "").contains("server"))
    }

    @Test
    fun `doc duoc content tu response chuan`() {
        val raw = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"## Tóm tắt\\n- ok\"}}]}"
        assertTrue(Summarizer.extractContent(raw).startsWith("## Tóm tắt"))
        assertEquals("", Summarizer.extractContent("{\"choices\":[]}"))
    }
}
