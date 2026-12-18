package com.livevoice.app.bench

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Đọc WAV PCM16 mono 16 kHz thành float32 [-1, 1] cho whisper.cpp.
 *
 * Chỉ chấp nhận đúng định dạng ASR cần; nếu khác thì ném lỗi thay vì tự resample —
 * resample sai thầm lặng làm sai toàn bộ số đo RTF.
 */
object WavReader {

    class UnsupportedFormatException(message: String) : Exception(message)

    fun read(file: File): FloatArray {
        val bytes = file.readBytes()
        if (bytes.size < 44) throw UnsupportedFormatException("file quá ngắn: ${bytes.size} byte")
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            throw UnsupportedFormatException("không phải RIFF/WAVE: ${file.name}")
        }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataLength = -1

        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    channels = buf.getShort(body + 2).toInt()
                    sampleRate = buf.getInt(body + 4)
                    bitsPerSample = buf.getShort(body + 14).toInt()
                }
                "data" -> {
                    dataOffset = body
                    dataLength = minOf(size, bytes.size - body)
                }
            }
            if (dataOffset >= 0 && channels > 0) break
            pos = body + size + (size and 1) // chunk lẻ byte được pad 1 byte
        }

        if (channels != 1) throw UnsupportedFormatException("cần mono, file có $channels kênh")
        if (sampleRate != 16_000) throw UnsupportedFormatException("cần 16000 Hz, file có $sampleRate")
        if (bitsPerSample != 16) throw UnsupportedFormatException("cần PCM 16-bit, file có $bitsPerSample")
        if (dataOffset < 0 || dataLength <= 0) throw UnsupportedFormatException("không thấy chunk data")

        val samples = dataLength / 2
        val out = FloatArray(samples)
        for (i in 0 until samples) {
            out[i] = buf.getShort(dataOffset + i * 2) / 32768f
        }
        return out
    }
}