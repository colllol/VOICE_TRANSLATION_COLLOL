package com.livevoice.app

import org.junit.Assert.*
import org.junit.Test

class MetricsLabelsTest {
    @Test fun `local ghi ASR MT và loại trừ các phần chưa đo`() {
        val metrics = MetricsView(e2eMs = 160, asrMs = 120, mtMs = 40, tier = "on-device")
        assertEquals("ASR+MT", metrics.processingLabel)
        assertTrue(metrics.processingNote.contains("VAD"))
        assertTrue(metrics.processingNote.contains("hàng đợi"))
        assertTrue(metrics.processingNote.contains("TTS"))
    }

    @Test fun `câu chưa chạy MT không được ghi nhãn ASR MT`() {
        // Mảnh đang gom câu, hoặc câu không nạp được MT: e2eMs chỉ là thời gian ASR.
        val pending = MetricsView(e2eMs = 120, asrMs = 120, mtMs = 0, tier = "on-device")
        assertEquals("ASR", pending.processingLabel)
        assertTrue(pending.processingNote.contains("chưa chạy MT"))
        assertFalse(pending.processingNote.contains("Chỉ tính ASR+MT"))

        val missingMt = MetricsView(e2eMs = 120, asrMs = 120, tier = "on-device")
        assertEquals("ASR", missingMt.processingLabel)
    }

    @Test fun `PC không bị gán nhãn local`() {
        val metrics = MetricsView(e2eMs = 120, tier = "fast")
        assertEquals("Xử lý (máy chủ)", metrics.processingLabel)
        assertFalse(metrics.processingNote.contains("ASR+MT"))
    }
}
