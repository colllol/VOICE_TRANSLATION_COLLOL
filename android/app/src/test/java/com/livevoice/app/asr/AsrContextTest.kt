package com.livevoice.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrContextTest {
    @Test fun `prompt includes glossary and recent text within bound`() {
        val context = AsrContext(maxChars = 40)
        context.observe("Câu trước về dự án")
        context.observe("Câu gần nhất")
        val prompt = context.prompt(listOf("LiveVoice", "Whisper"))
        assertTrue(prompt.length <= 40)
        assertTrue(prompt.contains("Câu gần nhất"))
    }

    @Test fun `empty context has glossary only`() {
        val context = AsrContext()
        assertEquals("Hà Nội, LiveVoice.", context.prompt(listOf("Hà Nội", "LiveVoice")))
    }

    @Test fun `reset removes rolling transcript`() {
        val context = AsrContext()
        context.observe("xin chào")
        context.reset()
        assertEquals("", context.prompt())
    }
}
