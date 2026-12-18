package com.livevoice.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * Kiểm tra quy tắc chọn model ASR. Chạy trên JVM thuần — [AsrModels] cố ý không phụ thuộc
 * Android để những quy tắc dưới đây được kiểm chứng thật, không phải đọc bằng mắt.
 */
class AsrModelsTest {

    private fun tempDir(): File = Files.createTempDirectory("lv-asr-models").toFile()

    /**
     * Tạo file rỗng đúng kích thước (sparse): `resolve` chỉ kiểm tồn tại + length, nên không
     * cần ghi 59 MB thật cho mỗi test.
     */
    private fun sparseModel(dir: File, model: AsrModel, size: Long = model.bytes): File {
        val file = File(dir, model.fileName)
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        return file
    }

    @Test
    fun `tiếng Việt chọn PhoWhisper`() {
        assertEquals(AsrModels.PHOWHISPER_BASE_Q5_1, AsrModels.primaryFor("vi"))
    }

    @Test
    fun `mã ngôn ngữ có vùng và hoa thường vẫn nhận ra tiếng Việt`() {
        listOf("vi", "VI", "vi-VN", "vi_VN", " vi ").forEach {
            assertEquals("sai với '$it'", AsrModels.PHOWHISPER_BASE_Q5_1, AsrModels.primaryFor(it))
        }
    }

    @Test
    fun `tiếng Anh và ngôn ngữ chưa biết dùng model đa ngữ`() {
        listOf("en", "en-US", "", "ja", "zh").forEach {
            assertEquals("sai với '$it'", AsrModels.WHISPER_BASE_Q5_1, AsrModels.primaryFor(it))
        }
    }

    @Test
    fun `PhoWhisper không bao giờ là ứng viên của tiếng Anh`() {
        assertEquals(listOf(AsrModels.WHISPER_BASE_Q5_1), AsrModels.candidatesFor("en"))
        assertFalse(AsrModels.WHISPER_BASE_Q5_1.handles("vi").not())
        assertFalse(AsrModels.PHOWHISPER_BASE_Q5_1.handles("en"))
        assertFalse(AsrModels.PHOWHISPER_BASE_Q5_1.handles(""))
    }

    @Test
    fun `tiếng Việt có đường lùi về model đa ngữ`() {
        assertEquals(
            listOf(AsrModels.PHOWHISPER_BASE_Q5_1, AsrModels.WHISPER_BASE_Q5_1),
            AsrModels.candidatesFor("vi"),
        )
    }

    @Test
    fun `đủ hai model thì tiếng Việt lấy PhoWhisper, không phải fallback`() {
        val dir = tempDir()
        sparseModel(dir, AsrModels.PHOWHISPER_BASE_Q5_1)
        sparseModel(dir, AsrModels.WHISPER_BASE_Q5_1)

        val resolved = AsrModels.resolve(dir, "vi")

        assertEquals(AsrModels.PHOWHISPER_BASE_Q5_1, resolved?.model)
        assertFalse("không được báo fallback khi có model ưu tiên", resolved!!.fallback)
        assertEquals(File(dir, "ggml-PhoWhisper-base-q5_1.bin").absolutePath, resolved.path)
    }

    @Test
    fun `thiếu PhoWhisper thì tiếng Việt lùi về model đa ngữ và báo fallback`() {
        val dir = tempDir()
        sparseModel(dir, AsrModels.WHISPER_BASE_Q5_1)

        val resolved = AsrModels.resolve(dir, "vi")

        assertEquals(AsrModels.WHISPER_BASE_Q5_1, resolved?.model)
        assertTrue("phải báo fallback để UI không im lặng hạ chất lượng", resolved!!.fallback)
    }

    @Test
    fun `file cụt do tải dở bị coi như không có`() {
        val dir = tempDir()
        // PhoWhisper có mặt nhưng thiếu 1 byte — đúng kiểu tải bị ngắt giữa chừng.
        sparseModel(dir, AsrModels.PHOWHISPER_BASE_Q5_1, AsrModels.PHOWHISPER_BASE_Q5_1.bytes - 1)
        sparseModel(dir, AsrModels.WHISPER_BASE_Q5_1)

        val resolved = AsrModels.resolve(dir, "vi")

        assertEquals(AsrModels.WHISPER_BASE_Q5_1, resolved?.model)
        assertTrue(resolved!!.fallback)
    }

    @Test
    fun `không có model nào thì trả null thay vì đoán bừa`() {
        assertNull(AsrModels.resolve(tempDir(), "vi"))
        assertNull(AsrModels.resolve(tempDir(), "en"))
    }

    @Test
    fun `sha256 từ chối file sai nội dung và tên lạ`() {
        val dir = tempDir()
        val file = File(dir, AsrModels.PHOWHISPER_BASE_Q5_1.fileName)
        file.writeText("không phải model")

        assertFalse(AsrModels.verifySha256(file))
        assertFalse(AsrModels.verifySha256(File(dir, "ggml-la.bin")))
        assertFalse(AsrModels.verifySha256(File(dir, "khong-ton-tai.bin")))
    }

    @Test
    fun `byId tìm đúng và trả null với id lạ`() {
        assertEquals(AsrModels.PHOWHISPER_SMALL_F16, AsrModels.byId("phowhisper-small-f16"))
        assertNull(AsrModels.byId("phowhisper-small-f16 "))
        assertNull(AsrModels.byId("whisper-large"))
    }

    @Test
    fun `resolveExact nạp đúng model chỉ định, không lùi về mặc định`() {
        val dir = tempDir()
        // Chỉ có model nhỏ (mặc định cho tiếng Việt), không có bản small được chỉ định.
        sparseModel(dir, AsrModels.PHOWHISPER_BASE_Q5_1)

        assertNull(
            "thiếu file thì phải trả null, không được lặng lẽ dùng base",
            AsrModels.resolveExact(dir, AsrModels.PHOWHISPER_SMALL_F16),
        )

        sparseModel(dir, AsrModels.PHOWHISPER_SMALL_F16)
        val got = AsrModels.resolveExact(dir, AsrModels.PHOWHISPER_SMALL_F16)
        assertEquals(AsrModels.PHOWHISPER_SMALL_F16, got?.model)
        assertFalse(got!!.fallback)
    }

    @Test
    fun `resolveExact từ chối file sai kích thước`() {
        val dir = tempDir()
        sparseModel(dir, AsrModels.PHOWHISPER_SMALL_F16, size = 1000L)
        assertNull(AsrModels.resolveExact(dir, AsrModels.PHOWHISPER_SMALL_F16))
    }
}
