package com.livevoice.app.summary

import com.livevoice.app.data.*
import org.junit.Assert.*
import org.junit.Test

class HistoryFlowTest {
    @Test fun idleFlushKeepsAllRecognitionTime() {
        val b = com.livevoice.app.local.SentenceBuffer()
        b.add("xin", "xin", 0, 180)
        b.add("chào", "chào", 0, 70)
        assertEquals(250L, b.flush()!!.asrMs)
        assertEquals(12L, b.add("ok.", "ok.", 0, 12)!!.asrMs)
    }

    @Test fun staleCompletionCannotReopenMicDuringNewSpeech() {
        val gate = com.livevoice.app.local.PlaybackGate()
        gate.begin("a", 10)
        gate.begin("b", 20)
        gate.finish("a", 30)
        assertTrue(gate.blocked(800))
        gate.finish("b", 900)
        assertTrue(gate.blocked(990))
        assertFalse(gate.blocked(1500))
        gate.begin("c", 2000)
        assertFalse(gate.blocked(100000))
    }

    @Test fun wordPreservesUnicodeAndEscapesXml() {
        val bytes = SummaryWord.create("Xin & <你好>\nOK\u0001")
        java.util.zip.ZipInputStream(bytes.inputStream()).use { zip ->
            val parts = generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
            assertTrue(parts.keys.containsAll(listOf("[Content_Types].xml", "_rels/.rels", "word/document.xml")))
            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(parts.getValue("word/document.xml").inputStream())
            assertTrue(doc.documentElement.textContent.contains("Xin & <你好>"))
            assertTrue(doc.documentElement.textContent.endsWith("OK"))
        }
    }

    @Test fun clearLiveMustNotReuseSavedSequenceNumbers() {
        Transcript.start("vi", "en")
        val first = Transcript.append("một", "one")!!
        Transcript.clear()
        val second = Transcript.append("hai", "two")!!
        assertTrue(second.seq > first.seq)
    }

    @Test fun exportedLabelsFollowTheSession() {
        Transcript.start("vi", "en")
        val input = Transcript.append("mưa", "rain")!!
        val output = TranscriptExport.plainText(listOf(input))
        assertTrue(output.contains("VI: mưa"))
        assertTrue(output.contains("EN: rain"))
    }
}