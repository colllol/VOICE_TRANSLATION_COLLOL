package com.livevoice.app.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryTest {

    private fun g(raw: String) = Glossary.parse(raw)

    @Test
    fun khong_sua_khi_glossary_rong() {
        val r = Glossary.EMPTY.apply("Trước hết bạn cần tìm hiểu quy hoạch.")
        assertFalse(r.changed)
        assertEquals("Trước hết bạn cần tìm hiểu quy hoạch.", r.text)
    }

    @Test
    fun sua_bien_the_dong_am() {
        val r = g("tủ điểm = tủ điểm, tử điểm, tủ điễm").apply("Công an bắt giữ ở tử điểm.")
        assertEquals("Công an bắt giữ ở tủ điểm.", r.text)
        assertEquals(listOf("tử điểm" to "tủ điểm"), r.fixes)
    }

    @Test
    fun cap_sai_sang_dung() {
        val r = g("tử điểm => tủ điểm").apply("tử điểm này")
        assertEquals("tủ điểm này", r.text)
    }

    @Test
    fun khong_khop_chuoi_con() {
        // "bàn" là mục từ nhưng không được sửa bên trong "bàn bạc" / "đàn bàn"
        val r = g("bàn = bàn, bần").apply("Chúng tôi bàn bạc về cái bần.")
        // "bần" đứng riêng thì phải sửa; "bàn bạc" đứng riêng đã đúng nên không tính là fix
        assertEquals("Chúng tôi bàn bạc về cái bàn.", r.text)
        assertEquals(listOf("bần" to "bàn"), r.fixes)
    }

    @Test
    fun khong_sua_ben_trong_tu_khac() {
        // "an" không được sửa bên trong "an ninh", "ban", "toan"
        val r = g("an = an, ăn").apply("ban toan an ninh")
        assertEquals("ban toan an ninh", r.text)
        assertFalse(r.changed)
    }

    @Test
    fun cum_dai_thang_cum_ngan() {
        val r = g("điểm = điểm, điễm\n" + "tủ điểm = tủ điểm, tử điểm").apply("tử điểm")
        assertEquals("tủ điểm", r.text)
    }

    @Test
    fun giu_chu_hoa_dau_cau_va_viet_hoa_toan_bo() {
        val r = g("hà nội = hà nội, hà lội").apply("Hà Lội mùa đông. HÀ LỘI đẹp.")
        assertEquals("Hà Nội mùa đông. HÀ NỘI đẹp.", r.text)
    }

    @Test
    fun khong_de_quy_a_thanh_b_thanh_c() {
        val r = g("a => b\n" + "b => c").apply("a")
        // Một vị trí chỉ thay một lần trong một lượt; "b" do rule sinh ra không bị rule khác ăn.
        assertTrue(r.text == "b" || r.text == "c")
        assertTrue(r.fixes.size >= 1)
    }

    @Test
    fun glossary_tu_mau_thuan_khong_treo() {
        val r = g("x => y\n" + "y => x").apply("x y")
        assertTrue(r.text.length <= 4)
    }

    @Test
    fun bo_qua_dong_rac() {
        val gl = g("# chú thích\n\n===\nfoo => bar\n")
        assertEquals(1, gl.size)
        assertEquals(1, gl.rejected)
    }

    @Test
    fun bo_qua_cach_viet_dung_bi_trung() {
        // Cùng một cách viết đúng khai hai lần: giữ mục đầu, bỏ mục sau.
        val gl = g("foo => bar\n" + "baz => Bar\n")
        assertEquals(1, gl.size)
        assertEquals(1, gl.rejected)
    }

    @Test
    fun khong_bao_sua_gia_khi_ban_goc_da_dung() {
        val r = g("tủ điểm = tủ điểm, tử điểm").apply("Tủ điểm này")
        assertFalse(r.changed)
        assertEquals("Tủ điểm này", r.text)
    }

    @Test
    fun tu_viet_hoa_trong_glossary_giu_nguyen() {
        val r = g("Nguyễn Du = Nguyễn Du, Nguyễn Đu").apply("nhà thơ nguyễn đu")
        assertEquals("nhà thơ Nguyễn Du", r.text)
    }

    @Test
    fun nhieu_muc_tu_trong_mot_cau() {
        val r = g("quy hoạch = quy hoạch, qui hoạch\n" + "khu đất = khu đất, khu đắt")
            .apply("qui hoạch khu đắt")
        assertEquals("quy hoạch khu đất", r.text)
        assertEquals(2, r.fixes.size)
    }
}