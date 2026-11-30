package com.livevoice.app.bench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.livevoice.app.summary.Transcript

/**
 * Công cụ đo của bản debug: bơm vài câu vào nhật ký hội thoại trong RAM.
 *
 * Vì sao cần: kiểm luồng "Tóm tắt" end-to-end (dựng prompt → gọi endpoint → hiện kết quả) đòi
 * hỏi phải có câu trong [Transcript], mà trên máy thật muốn có câu thì phải nói vào micro. Bơm
 * thẳng dữ liệu giả giúp tách phép thử phần tóm tắt khỏi phần ASR, và tái lập được nhiều lần.
 *
 * Chỉ tồn tại trong build type debug (khai báo ở src/debug/AndroidManifest.xml) và không bao
 * giờ tự chạy: chỉ khi có người gửi broadcast bằng adb.
 *
 *   adb shell am broadcast -a com.livevoice.SEED -n com.livevoice.app/.bench.SeedTranscriptReceiver
 */
class SeedTranscriptReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val lines = SAMPLES
        Transcript.start()
        lines.forEach { (source, translated) -> Transcript.append(source, translated) }
        Log.i(TAG, "đã bơm ${lines.size} câu mẫu vào Transcript (size=${Transcript.size()})")
    }

    private companion object {
        const val TAG = "LiveVoice/Seed"

        /**
         * Hội thoại mẫu ngắn, có nội dung để model tóm tắt được: một câu hỏi, một câu trả lời
         * có số liệu, một câu chốt việc còn thiếu người phụ trách.
         */
        val SAMPLES = listOf(
            "We need to ship the order this week. Can you confirm the quantity?" to
                "Chúng ta cần giao đơn hàng trong tuần này. Bạn xác nhận lại số lượng được không?",
            "We have two hundred units ready, but the packaging is delayed until Friday." to
                "Chúng tôi có hai trăm chiếc sẵn sàng, nhưng khâu đóng gói bị hoãn tới thứ Sáu.",
            "Then let's deliver on Friday and I will confirm the quantity tomorrow morning." to
                "Vậy hãy giao vào thứ Sáu và tôi sẽ xác nhận số lượng vào sáng mai.",
            "One more thing: who is responsible for the customs paperwork?" to
                "Còn một việc nữa: ai chịu trách nhiệm giấy tờ hải quan?",
        )
    }
}
