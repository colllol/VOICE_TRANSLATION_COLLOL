package com.livevoice.app.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GlossaryStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun khong_co_file_tra_glossary_rong() {
        val dir: File = tmp.newFolder("files-empty")
        val g = GlossaryStore.load(dir)
        assertEquals(0, g.size)
    }

    @Test
    fun tao_file_mau_khi_chua_co() {
        val dir: File = tmp.newFolder("files-template")
        assertTrue(GlossaryStore.ensureTemplate(dir))
        val f = GlossaryStore.file(dir)
        assertTrue(f.isFile)
        // File mẫu chỉ có chú thích ⇒ không có mục từ nào, pipeline chạy như không có glossary.
        assertEquals(0, GlossaryStore.load(dir).size)
    }

    @Test
    fun khong_ghi_de_file_nguoi_dung_da_sua() {
        val dir: File = tmp.newFolder("files-own")
        val f = GlossaryStore.file(dir)
        f.writeText("tủ điểm = tử điểm\n")
        assertFalse(GlossaryStore.ensureTemplate(dir))
        assertEquals("tủ điểm = tử điểm\n", f.readText())
        assertEquals(1, GlossaryStore.load(dir).size)
    }

    @Test
    fun doc_duoc_file_that() {
        val dir: File = tmp.newFolder("files-real")
        GlossaryStore.file(dir).writeText("quy hoạch = qui hoạch, quy hoặch\n")
        val out = GlossaryStore.load(dir).apply("thông tin qui hoạch khu đất")
        assertEquals("thông tin quy hoạch khu đất", out.text)
    }
}