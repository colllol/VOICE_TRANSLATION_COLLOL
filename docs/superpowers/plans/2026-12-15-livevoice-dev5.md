# LiveVoice dev5 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans. Steps use checkbox syntax.

**Goal:** Make translated speech easier to understand and separate the four history actions.

**Architecture:** Bind Android TTS voices by package and language. Use the same preferences and speech pipeline for samples and phone translation; isolate preview lifetime from capture.

**Tech Stack:** Kotlin, Android 26+, Compose, JUnit.

**Spec:** Approved configuration §4 in chat: natural 0.95×/1.00×, per-language VI/EN/ZH selection, smart pauses, mic protection, offline priority, optional personal profile and preview. History screenshot: summary above three crowded actions.

## Global Constraints
- No recording, voice cloning, cloud default, calls, account changes or system changes. Personalization means a voice profile from installed voices, not biometric synthesis. No commit requested.

## Review Focus
- Missing/removed voice and incorrect language must not lead to silent online fallback.
- Reopen a warm engine with changed settings.
- Out-of-order queue callbacks must not unmute a playing utterance.
- Stop preview when leaving the page and disable it during translation.
- Four even 48dp+ buttons with gaps, including on large fonts, preserve delete confirmation.

### Task 1: Voice and history
Files under `android/app/src/main/java/com/livevoice/app/`: local/AndroidTts.kt, local/PlaybackGate.kt, local/SpeechProfile.kt, ui/VoiceSettings.kt, ui/SummaryScreens.kt, ui/TranslationSettings.kt. Build in android/app/build.gradle.kts.
- [ ] Run `:app:testDebugUnitTest --tests '*SpeechProfileTest'` under android/ with `src/test/java/com/livevoice/app/local/SpeechProfileTest.kt`; expect failure when second queued request fails while first is playing.
- [ ] Implement SpeechProfile, offline selection, bounded queue, pause handling and preview. Apply settings on open. Check default and removed-voice behavior.
- [ ] Add per-language controls and adaptive history actions. Verify layout and installed voices on unlocked K70 without activating audio.
- [ ] Run `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug`, verify XML and APK checksum. Review only changes from the dev4 working state.
