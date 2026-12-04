package com.livevoice.mt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Kiểm chứng bản Kotlin **bằng ORT desktop thật** (không mock, không skip khi thiếu model).
 *
 * Golden lấy từ `tools/mt_desktop_check.py` (Python + `tokenizers` + `onnxruntime`), quy ước
 * **một eos** (`encode()` đã tự chèn eos; cộng thêm eos là sai — xem chú thích trong harness).
 * Nếu tokenizer hoặc decode loop Kotlin lệch dù một id hay một chữ, test đỏ.
 *
 * Chạy: `./gradlew :mtcore:test -Dlv.models=D:/Android/models/opus`
 */
class MarianMtTest {

    @Test
    fun `cau dai khong bi cat cut boi tran token`() {
        val src = "Hôm nay tôi muốn nói về một vấn đề rất quan trọng trong công việc hằng ngày, " +
            "đó là việc chuẩn bị kỹ càng trước khi bắt đầu một dự án mới và kiểm tra lại kết quả sau khi hoàn thành."
        MarianMt(dir("vi-en")).use { mt ->
            mt.translate("Xin chào.")
            val r = mt.translate(src)
            assertFalse("không được chạm trần token: ${r.text}", r.capped)
            assertFalse("không được dừng vì phát hiện lặp: ${r.text}", r.repeated)
            assertTrue("câu dài phải sinh nhiều token, out=${r.outTokens}", r.outTokens >= 20)
            println("[vi-en dài] src=${r.srcTokens} out=${r.outTokens} capped=${r.capped} -> ${r.text}")
        }
    }

    @Test
    fun `output cap adapts to source length`() {
        assertEquals(48, outputCap(1))
        assertEquals(48, outputCap(16))
        assertEquals(90, outputCap(30))
        assertEquals(300, outputCap(100))
        assertEquals(320, outputCap(200))
    }

    @Test
    fun `loop detector ignores normal short repeats but catches decode cycles`() {
        // Hai bản sao là cách nói bình thường ("rất rất"); ba bản sao liên tiếp của **cùng**
        // một token thì gần như luôn là vòng giải mã.
        assertEquals(0, loopLength(listOf(1, 1)))
        assertEquals(1, loopLength(listOf(1, 1, 1)))
        assertEquals(3, loopLength(listOf(1, 2, 3, 1, 2, 3)))
        assertEquals(1, loopLength(listOf(1, 2, 1, 1, 1)))
        assertEquals(0, loopLength(listOf(7, 8, 9, 7, 8)))
    }

    private val root: File = File(System.getProperty("lv.models") ?: "D:/Android/models/opus")

    private fun dir(pair: String): File {
        val d = File(root, pair)
        assumeTrue("Thiếu model tại ${d.absolutePath}", d.isDirectory)
        assertTrue("Thiếu ${d}/tok.txt — chạy scripts/export_mt_assets.py",
            File(d, "tok.txt").isFile)
        assertTrue("Thiếu ${d}/encoder_model_quantized.onnx", File(d, "encoder_model_quantized.onnx").isFile)
        assertTrue("Thiếu ${d}/decoder_model_merged_quantized.onnx",
            File(d, "decoder_model_merged_quantized.onnx").isFile)
        return d
    }

    @Test
    fun `tokenizer vi-en khop id voi Rust tokenizers`() {
        val tk = UnigramTokenizer.load(File(dir("vi-en"), "tok.txt"))
        assertEquals(53739, tk.vocabSize)
        assertEquals(53738, tk.startId)
        assertEquals(0, tk.eosId)
        assertEquals(2, tk.unkId)
        assertEquals(8, tk.heads)
        assertEquals(64, tk.headDim)
        assertEquals(6, tk.layers)

        assertArrayEquals(
            intArrayOf(830, 286, 117, 188, 176, 2, 0),
            tk.encode("Cảm ơn bạn rất nhiều."),
        )
        assertArrayEquals(
            intArrayOf(509, 1140, 3, 188, 459, 35, 383, 117, 2, 0),
            tk.encode("Xin chào, rất vui được gặp bạn."),
        )
        assertArrayEquals(intArrayOf(30001, 0), tk.encode("café"))
        assertArrayEquals(intArrayOf(36549, 15891, 0), tk.encode("ABC def"))
        // Khoảng trắng thừa phải gộp, không sinh mảnh rỗng.
        assertArrayEquals(tk.encode("nhiều khoảng trắng"), tk.encode("  nhiều   khoảng trắng  "))
    }

    @Test
    fun `tokenizer en-vi khop id voi Rust tokenizers`() {
        val tk = UnigramTokenizer.load(File(dir("en-vi"), "tok.txt"))
        assertEquals(53685, tk.vocabSize)
        assertEquals(53684, tk.startId)
        assertArrayEquals(
            intArrayOf(1247, 4, 1466, 10, 1335, 12, 2, 0),
            tk.encode("Hello, nice to meet you."),
        )
        assertArrayEquals(
            intArrayOf(611, 32, 7, 13954, 3072, 4113, 6, 0),
            tk.encode("Where is the nearest train station?"),
        )
    }

    @Test
    fun `ky tu ngoai vocab roi vao id unk`() {
        val tk = UnigramTokenizer.load(File(dir("vi-en"), "tok.txt"))
        // Rust `tokenizers`: "\ufdfd" -> ['▁', '﷽', '</s>'] = [301, 2, 0].
        // id 2 là unk của bản export này (vocab[2] = "." nên decode ra dấu chấm).
        assertArrayEquals(intArrayOf(301, 2, 0), tk.encode("\ufdfd"))
        assertEquals(tk.unkId, tk.encode("\ufdfd")[1])
        assertArrayEquals(intArrayOf(301, 2, 0), tk.encode("🙂"))
    }

    @Test
    fun `decode bo pad va tien to gach duoi`() {
        val tk = UnigramTokenizer.load(File(dir("vi-en"), "tok.txt"))
        assertEquals("Cảm ơn bạn rất nhiều.", tk.decode(tk.encode("Cảm ơn bạn rất nhiều.")))
        assertEquals("", tk.decode(intArrayOf(0)))
    }

    @Test
    fun `dich vi-en khop golden desktop`() {
        val golden = listOf(
            "Cảm ơn bạn rất nhiều." to "Thank you very much.",
            "Hôm nay trời đẹp quá." to "It's a beautiful day.",
            "Tôi muốn đặt một bàn cho hai người." to "I'd like to make a reservation for you.",
            "Xin chào, rất vui được gặp bạn." to "Hello, nice to meet you.",
        )
        MarianMt(dir("vi-en")).use { mt ->
            // Lần đầu nạp session ORT, không tính vào số đo.
            mt.translate("Xin chào.")
            for ((src, expected) in golden) {
                val r = mt.translate(src)
                assertEquals("Nguồn: $src", expected, r.text)
                assertTrue("Số token ra phải > 0: $src", r.outTokens > 0)
                println("[vi-en] $src -> ${r.text} | src=${r.srcTokens} out=${r.outTokens} " +
                    "enc=${r.encMs}ms dec=${r.decMs}ms (${"%.1f".format(r.msPerToken)} ms/token)")
            }
        }
    }

    @Test
    fun `dich en-vi khop golden desktop`() {
        val golden = listOf(
            "Hello, nice to meet you." to "Xin chào, rất vui được gặp anh.",
            "Where is the nearest train station?" to "Trạm xe lửa ở đâu?",
            "Thank you very much." to "Cảm ơn rất nhiều.",
        )
        MarianMt(dir("en-vi")).use { mt ->
            mt.translate("Hello.")
            for ((src, expected) in golden) {
                val r = mt.translate(src)
                assertEquals("Nguồn: $src", expected, r.text)
                println("[en-vi] $src -> ${r.text} | src=${r.srcTokens} out=${r.outTokens} " +
                    "enc=${r.encMs}ms dec=${r.decMs}ms (${"%.1f".format(r.msPerToken)} ms/token)")
            }
        }
    }
}