package com.livevoice.app

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DuplexCaptureTest {
    @After fun clear() = SessionBus.reset()


    @Test fun onlyDuplexRequiresProjectionAlongsideMic() {
        assertEquals(listOf("in"), captureRoutes(Direction.IN).map { it.lane })
        assertEquals(listOf("out"), captureRoutes(Direction.OUT).map { it.lane })
        assertTrue(captureRoutes(Direction.IN).none { it.playback })
        assertTrue(captureRoutes(Direction.OUT).none { it.playback })
        val routes = captureRoutes(Direction.BOTH)
        assertEquals("out", routes.single { !it.playback }.lane)
        assertEquals("in", routes.single { it.playback }.lane)
    }

    @Test fun splitReadsPreserveBeginningAndKeepLanesSeparate() {
        val mic = WsFrames(16000)
        val media = WsFrames(48000)
        val first = ByteArray(640) { it.toByte() }
        val sent = mutableListOf<ByteArray>()
        mic.feed(first, 160) { sent.add(it) }
        val incoming = mutableListOf<ByteArray>()
        media.feed(ByteArray(1920), 1920) { incoming.add(it) }
        assertArrayEquals(ByteArray(640), incoming.single())
        assertTrue(sent.isEmpty())
        mic.feed(first.copyOfRange(160, 640) + first, 1120) { sent.add(it) }
        assertEquals(2, sent.size)
        sent.forEach { assertArrayEquals(first, it) }
    }

    @Test fun changingModeDoesNotLeakPreviousSourceChoice() {
        val pc = SessionConfig("", "", "en", "vi", Direction.BOTH, TranslationService.MODE_WS)
        assertTrue(pc.needsPlayback)
        assertFalse(pc.deviceMic)
        assertFalse(pc.copy(mode = TranslationService.MODE_LOCAL).needsPlayback)
        assertTrue(pc.copy(mode = TranslationService.MODE_LOCAL, source = TranslationService.SOURCE_CALL).needsPlayback)
        assertFalse(pc.copy(direction = Direction.IN, source = TranslationService.SOURCE_CALL).needsPlayback)
    }

    @Test fun interleavedCaptionsStayPaired() {
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"in-1","text":"Hello"}""", SessionBus)
        handleServerMessage("""{"type":"asr.final","lane":"out","utteranceId":"out-1","text":"Cảm ơn"}""", SessionBus)
        handleServerMessage("""{"type":"mt.final","lane":"in","utteranceId":"in-1","text":"Xin chào"}""", SessionBus)
        val pair = SessionBus.state.value.hud
        assertEquals("Hello", pair.sourceText)
        assertEquals("Xin chào", pair.translatedText)
        handleServerMessage("""{"type":"mt.final","lane":"out","utteranceId":"out-1","text":"Thanks"}""", SessionBus)
        assertEquals("Cảm ơn", SessionBus.state.value.hud.sourceText)
    }

    @Test fun nextSourceNeverShowsPreviousTranslation() {
        handleServerMessage("""{"type":"mt.final","lane":"in","utteranceId":"in-1","text":"Cũ"}""", SessionBus)
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"in-2","text":"New"}""", SessionBus)
        assertEquals("", SessionBus.state.value.hud.translatedText)
    }

    @Test fun lateTranslationDoesNotReplaceNewerUtterance() {
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"in-1","text":"Old"}""", SessionBus)
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"in-2","text":"New"}""", SessionBus)
        handleServerMessage("""{"type":"mt.final","lane":"in","utteranceId":"in-1","text":"Vieille"}""", SessionBus)

        val hud = SessionBus.state.value.hud
        assertEquals("New", hud.sourceText)
        assertEquals("", hud.translatedText)
        assertEquals("in-2", hud.captions.getValue("in").id)
    }

    @Test fun latePartialDoesNotReplaceFinalTranslation() {
        handleServerMessage("""{"type":"asr.final","lane":"out","utteranceId":"out-4","text":"Xin chào"}""", SessionBus)
        handleServerMessage("""{"type":"mt.final","lane":"out","utteranceId":"out-4","text":"Hello","speechSuppressed":"not_requested"}""", SessionBus)
        handleServerMessage("""{"type":"mt.partial","lane":"out","utteranceId":"out-4","text":"Goodbye"}""", SessionBus)

        val hud = SessionBus.state.value.hud
        assertEquals("Xin chào", hud.sourceText)
        assertEquals("Cần kiểm tra (not_requested): Hello", hud.translatedText)
    }

    @Test fun opaqueIdsAdvanceWithSourceAndLateMtCannotTakeOver() {
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"old","text":"A"}""", SessionBus)
        handleServerMessage("""{"type":"asr.partial","lane":"in","utteranceId":"new","text":"B"}""", SessionBus)
        handleServerMessage("""{"type":"mt.final","lane":"in","utteranceId":"old","text":"X"}""", SessionBus)
        assertEquals("B", SessionBus.state.value.hud.sourceText)
        assertEquals("", SessionBus.state.value.hud.translatedText)
    }

    @Test fun finalAsrIgnoresDelayedPartialAndStaleTranslation() {
        handleServerMessage("""{"type":"asr.partial","lane":"in","utteranceId":"in-9","text":"No"}""", SessionBus)
        handleServerMessage("""{"type":"mt.partial","lane":"in","utteranceId":"in-9","text":"Không"}""", SessionBus)
        handleServerMessage("""{"type":"asr.final","lane":"in","utteranceId":"in-9","text":"Now"}""", SessionBus)
        handleServerMessage("""{"type":"asr.partial","lane":"in","utteranceId":"in-9","text":"No"}""", SessionBus)
        assertEquals("Now", SessionBus.state.value.hud.sourceText)
        assertEquals("", SessionBus.state.value.hud.translatedText)
    }

    @Test fun sourceCanCatchUpWithFinalTranslation() {
        handleServerMessage("""{"type":"mt.final","lane":"out","utteranceId":"out-1","text":"Hi"}""", SessionBus)
        handleServerMessage("""{"type":"asr.final","lane":"out","utteranceId":"out-1","text":"Chào"}""", SessionBus)
        val hud = SessionBus.state.value.hud
        assertEquals("Chào", hud.sourceText)
        assertEquals("Hi", hud.translatedText)
    }
}
