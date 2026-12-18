package com.livevoice.app.local

import org.junit.Assert.*
import org.junit.Test

class SpeechProfileTest {
    @Test fun rejectingQueuedSpeechKeepsPreviousSpeechProtected() {
        val gate = PlaybackGate()
        gate.begin("playing", 100)
        gate.begin("failed", 110)
        gate.finish("failed", 120)
        assertTrue(gate.blocked(700))
        gate.finish("playing", 900)
        assertTrue(gate.blocked(1100))
        assertFalse(gate.blocked(1200))
    }
    private val local = SpeechVoice("engine", "voice-a", "en-US", false, 200)
    private val online = SpeechVoice("engine", "voice-b", "en-US", true, 500)
    private val foreign = SpeechVoice("other", "voice-a", "vi-VN", false, 500)

    @Test fun missingVoiceDoesNotSendTranslationOnline() {
        val profile = SpeechProfile(voiceId = "removed")
        assertNull(profile.pick("en-US", listOf(foreign, online)))
        assertEquals(local, profile.pick("en-US", listOf(foreign, online, local)))
        assertEquals(local, profile.copy(offlineOnly = false).pick("en-US", listOf(online, local)))
    }

    @Test fun manualChoiceMatchesPackageAndRequiresNetworkConsent() {
        val manual = SpeechProfile(voiceId = online.id)
        assertEquals(local, manual.pick("en-US", listOf(online, local)))
        assertEquals(online, manual.copy(offlineOnly = false).pick("en-US", listOf(online, local)))
        val second = local.copy(engine = "second", locale = "en-GB")
        assertEquals(second, manual.copy(voiceId = second.id).pick("en-US", listOf(local, second)))
    }

    @Test fun smartPausesRespectQuestionAndClauseBoundaries() {
        val profile = SpeechProfile()
        assertTrue(profile.pauseAfter("Ready?") > profile.pauseAfter("Ready,"))
        assertEquals(profile.pauseAfter("Ready?"), profile.pauseAfter("你好？ ”"))
        assertEquals(0L, profile.copy(pauses = false).pauseAfter("Ready!"))
    }

    @Test fun stopAndLateCallbacksDoNotAffectNewSession() {
        val gate = PlaybackGate()
        gate.begin("old", 100)
        gate.reset()
        assertFalse(gate.blocked(101))
        gate.begin("new", 105)
        gate.finish("old", 110)
        assertTrue(gate.blocked(800))
        assertEquals(695L, gate.started("new", 800))
        assertNull(gate.started("unknown", 801))
        assertFalse(gate.blocked(50000))
    }

    @Test fun removedManualVoiceNeverFallsBackToAnotherNetworkProvider() {
        val manual = SpeechProfile(voiceId = "removed:offline", offlineOnly = false)
        assertNull(manual.pick("en-US", listOf(online)))
        assertEquals(online, manual.copy(voiceId = "").pick("en-US", listOf(online)))
    }

    @Test fun defaultsAreNaturalAndLocal() {
        val defaults = SpeechProfile()
        assertEquals(95, defaults.rate)
        assertEquals(100, defaults.pitch)
        assertEquals(100, defaults.volume)
        assertTrue(defaults.offlineOnly && defaults.pauses)
        assertTrue(defaults.voiceId.isEmpty())
    }

    @Test fun queueIsBoundedAndResumesAfterCompletion() {
        val gate = PlaybackGate()
        repeat(4) { assertTrue(gate.begin("u$it", it.toLong())) }
        assertFalse(gate.begin("overflow", 10))
        gate.finish("u0", 15)
        assertTrue(gate.begin("next", 20))
        assertNull(gate.started("overflow", 30))
        assertTrue(gate.queued(40))
        assertFalse(gate.queued(50_000))
        assertTrue(gate.begin("after-timeout", 50_001))
    }
}
