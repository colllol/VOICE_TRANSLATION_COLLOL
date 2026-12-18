package com.livevoice.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Cầu nối trạng thái giữa TranslationService (chạy nền) và UI Compose.
 * Singleton tiến trình; service ghi, UI đọc qua StateFlow.
 */
object SessionBus {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile
    var player: AudioPlayer? = null

    private val lock = Any()

    fun update(block: (UiState) -> UiState) {
        synchronized(lock) { _state.value = block(_state.value) }
    }

    fun setConn(c: ConnState) = update { it.copy(conn = c) }

    fun setError(msg: String) = update { it.copy(conn = ConnState.ERROR, errorMsg = msg) }

    fun setLastVoice(voiceId: String) {
        if (voiceId.isEmpty()) return
        update {
            it.copy(hud = it.hud.copy(lastVoiceId = voiceId, syntheticVoice = isSyntheticVoice(voiceId)))
        }
    }

    fun enqueuePlayback(pcm: ByteArray, sampleRate: Int) {
        player?.enqueue(pcm, sampleRate)
    }

    fun reset() {
        synchronized(lock) { _state.value = UiState(conn = ConnState.DISCONNECTED) }
    }
}
