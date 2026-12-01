package com.livevoice.app.local

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Ghi lại **đúng** mảng float được đưa vào ASR thành file WAV, để so với file gốc.
 *
 * Vì sao cần: khi whisper trả `"you"`/`"[Music]"` cho một câu rõ ràng, có hai khả năng
 * không thể phân biệt bằng log — (a) âm thanh thu vào bị méo/thiếu, (b) âm thanh tốt
 * nhưng bị cắt vụn nên model chỉ thấy mảnh giữa từ. Log chỉ cho biết *độ dài* câu, không
 * cho biết *nội dung*. Ghi ra WAV rồi đưa lại chính file đó vào bench trên cùng máy là
 * vòng kín duy nhất trả lời được: nếu bench đọc đúng file dump thì lỗi nằm ở chỗ cắt câu,
 * nếu bench cũng ra rác thì PCM đã hỏng từ trước ASR.
 *
 * Chỉ bật khi có file cờ `dump/on` trong thư mục external files của app — mặc định tắt,
 * vì ghi đĩa liên tục trong lúc thu sẽ tạo rác và làm chậm luồng âm thanh thật.
 */
object DebugAudioDump {

    private const val TAG = "LiveVoice/Dump"
    private const val MAX_FILES = 40

    private var dir: File? = null
    private var counter = 0
    private var announced = false

    /** Gọi một lần lúc service khởi động; trả về false nếu không bật. */
    fun init(context: Context): Boolean {
        val base = context.getExternalFilesDir(null) ?: return false
        // Thư mục con do chính app tạo: thư mục `dump` cũ do `adb shell` tạo nên owner là
        // shell, app ghi vào bị EACCES dù đã có quyền ghi thư mục cha.
        val d = File(base, "lv_dump")
        // APK debug thì luôn bật: file cờ do `adb shell` tạo có mode 0660 owner shell nên
        // tiến trình app (uid khác) không đọc được — dựa vào nó thì dump im lặng không chạy.
        // Bản release vẫn cần file cờ, nên không bao giờ ghi PCM trên máy người dùng.
        val debuggable =
            (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable && !File(d, "on").exists()) return false
        d.mkdirs()
        dir = d
        if (!announced) {
            announced = true
            Log.i(TAG, "bật dump PCM vào ${d.absolutePath}")
        }
        return true
    }

    val isOn: Boolean get() = dir != null

    /**
     * Ghi [pcm] thành `utt_<n>.wav` 16-bit mono.
     *
     * Ghi cả biên độ đỉnh vào log: nếu đỉnh chỉ vài trăm thì VAD ngưỡng 1500 sẽ cắt câu
     * liên tục, và đó là lời giải thích đủ cho việc ASR chỉ nhận được mảnh vụn.
     */
    fun writeUtterance(pcm: FloatArray, sampleRate: Int) {
        val d = dir ?: return
        if (counter >= MAX_FILES || pcm.isEmpty()) return
        var peak = 0f
        for (v in pcm) {
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
        }
        val file = File(d, "utt_${counter}.wav")
        counter++
        runCatching {
            FileOutputStream(file).use { out ->
                writeWavHeader(out, pcm.size, sampleRate)
                val buf = ByteArray(pcm.size * 2)
                var i = 0
                for (v in pcm) {
                    val s = (v.coerceIn(-1f, 1f) * 32767f).toInt()
                    buf[i] = (s and 0xFF).toByte()
                    buf[i + 1] = ((s shr 8) and 0xFF).toByte()
                    i += 2
                }
                out.write(buf)
            }
            Log.i(
                TAG,
                "utt_${counter - 1}: ${pcm.size * 1000 / sampleRate} ms, peak=${"%.3f".format(peak)} → ${file.name}",
            )
        }.onFailure { Log.w(TAG, "ghi dump lỗi: ${it.message}") }
    }

    private fun writeWavHeader(out: FileOutputStream, samples: Int, sampleRate: Int) {
        val dataBytes = samples * 2
        val header = ByteArray(44)
        fun putAscii(offset: Int, s: String) {
            for (k in s.indices) header[offset + k] = s[k].code.toByte()
        }
        fun putInt(offset: Int, v: Int) {
            header[offset] = (v and 0xFF).toByte()
            header[offset + 1] = ((v shr 8) and 0xFF).toByte()
            header[offset + 2] = ((v shr 16) and 0xFF).toByte()
            header[offset + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(offset: Int, v: Int) {
            header[offset] = (v and 0xFF).toByte()
            header[offset + 1] = ((v shr 8) and 0xFF).toByte()
        }
        putAscii(0, "RIFF")
        putInt(4, 36 + dataBytes)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1) // PCM
        putShort(22, 1) // mono
        putInt(24, sampleRate)
        putInt(28, sampleRate * 2)
        putShort(32, 2)
        putShort(34, 16)
        putAscii(36, "data")
        putInt(40, dataBytes)
        out.write(header)
    }
}