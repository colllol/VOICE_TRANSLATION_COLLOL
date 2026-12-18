package com.livevoice.app.asr

import java.io.File
import java.security.MessageDigest

/**
 * Danh mục model ASR on-device + quy tắc **chọn model theo ngôn ngữ**.
 *
 * Lý do tồn tại (số đo, không phải cảm nhận): trên VIVOS test — 40 câu, 492 âm tiết,
 * transcript của người thật — `whisper-base` đa ngữ sai **30,28 %**, còn
 * `PhoWhisper-base` (fine-tune 844 giờ tiếng Việt) sai **9,96 %**. Hai model cùng cỡ
 * (~59,7 MB ở q5_1), cùng runtime whisper.cpp, cùng tốc độ trên máy (RTF 0,614 so 0,697).
 * Nên với tiếng Việt, chọn PhoWhisper là bắt buộc chứ không phải tuỳ chọn.
 *
 * Ngược lại PhoWhisper **chỉ có tiếng Việt**, nên không được dùng cho tiếng Anh hay cho
 * chế độ tự nhận diện ngôn ngữ — hai trường hợp đó phải quay về `whisper-base` đa ngữ.
 *
 * Lớp này cố ý **không import gì của Android** để unit test chạy được trên JVM.
 */
data class AsrModel(
    val id: String,
    val fileName: String,
    /** Ngôn ngữ model phục vụ; `"*"` = đa ngữ (dùng được cả khi chưa biết ngôn ngữ). */
    val languages: Set<String>,
    val bytes: Long,
    val sha256: String,
) {
    fun handles(language: String): Boolean =
        "*" in languages || AsrModels.normalizeLanguage(language) in languages
}

/**
 * Kết quả chọn model cho một ngôn ngữ.
 *
 * @param fallback true khi model ưu tiên không có trên máy (hoặc sai kích thước) và phải
 *   lùi về model đa ngữ. UI phải hiển thị việc này, không được im lặng: người dùng cần
 *   biết chất lượng tiếng Việt đang thấp hơn mức công bố vì thiếu file model.
 */
data class ResolvedAsrModel(
    val model: AsrModel,
    val file: File,
    val fallback: Boolean,
) {
    val path: String get() = file.absolutePath
}

object AsrModels {

    const val LANG_VI = "vi"

    /**
     * Fine-tune tiếng Việt của whisper-base. Bản gốc `vinai/PhoWhisper-base` (bsd-3-clause),
     * ggml f16 từ `dongxiat/ggml-PhoWhisper-base.bin`, lượng hoá q5_1 bằng
     * `whisper-quantize` của whisper.cpp — cùng mức nén với `ggml-base-q5_1.bin` để phép
     * so là cùng điều kiện.
     */
    val PHOWHISPER_BASE_Q5_1 = AsrModel(
        id = "phowhisper-base-q5_1",
        fileName = "ggml-PhoWhisper-base-q5_1.bin",
        languages = setOf(LANG_VI),
        bytes = 59_707_642L,
        sha256 = "fb9388ae89e3d2dcc3a15c464f9f4c9304bcfc6fb78d00c97ad4fd0a9f899065",
    )

    /**
     * PhoWhisper **small** f16 — không phải model mặc định, chỉ dùng khi bench so sánh có
     * chỉ định rõ. Lý do không đặt làm mặc định: 487 MB (gấp 8 lần bản base q5_1), và chưa có
     * số đo chất lượng/độ trễ của nó trên máy thật. Đặt làm mặc định khi chưa đo là đánh đổi
     * bộ nhớ của người dùng lấy một giả thuyết.
     *
     * Không lượng hoá: file gốc từ `dongxiat/ggml-PhoWhisper-small` là f16. Lượng hoá q5_1
     * cần `whisper-quantize` của whisper.cpp, máy này chưa có bản build.
     */
    val PHOWHISPER_SMALL_F16 = AsrModel(
        id = "phowhisper-small-f16",
        fileName = "ggml-PhoWhisper-small.bin",
        languages = setOf(LANG_VI),
        bytes = 487_601_984L,
        sha256 = "db8de368e822fce5dcdce7c0c4c80c4b554c27655516dea5ec8c093e22f58785",
    )

    /** Model đa ngữ: mặc định cho tiếng Anh, cho tự nhận diện, và là đường lùi của tiếng Việt. */
    val WHISPER_BASE_Q5_1 = AsrModel(
        id = "whisper-base-q5_1",
        fileName = "ggml-base-q5_1.bin",
        languages = setOf("*"),
        bytes = 59_707_625L,
        sha256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
    )

    val all: List<AsrModel> = listOf(PHOWHISPER_BASE_Q5_1, WHISPER_BASE_Q5_1, PHOWHISPER_SMALL_F16)

    /** Tìm theo id. `null` khi id lạ — **không** lặng lẽ lùi về model khác. */
    fun byId(id: String): AsrModel? = all.firstOrNull { it.id == id }

    /**
     * Nạp đúng model được chỉ định, bỏ qua quy tắc chọn theo ngôn ngữ.
     *
     * Dùng cho bench A/B và cho người dùng chủ động chọn model. Trả `null` khi file thiếu/sai
     * kích thước — **không** lùi về model mặc định, vì lúc đó con số đo được là của model khác
     * mà nhãn vẫn ghi model đã chỉ định.
     */
    fun resolveExact(dir: File, model: AsrModel): ResolvedAsrModel? {
        val file = File(dir, model.fileName)
        return if (file.isFile && file.length() == model.bytes) {
            ResolvedAsrModel(model, file, fallback = false)
        } else {
            null
        }
    }

    /**
     * Chuẩn hoá mã ngôn ngữ về dạng 2 chữ thường: "vi-VN" -> "vi", "EN_us" -> "en".
     * Chuỗi rỗng giữ nguyên nghĩa "chưa biết ngôn ngữ" — khác hẳn với "không hỗ trợ".
     */
    fun normalizeLanguage(language: String): String =
        language.trim().substringBefore('-').substringBefore('_').lowercase()

    /** Model ưu tiên cho ngôn ngữ. Ngôn ngữ lạ hoặc chưa biết -> model đa ngữ. */
    fun primaryFor(language: String): AsrModel =
        if (normalizeLanguage(language) == LANG_VI) PHOWHISPER_BASE_Q5_1 else WHISPER_BASE_Q5_1

    /**
     * Thứ tự thử: model ưu tiên trước, rồi model đa ngữ. Với tiếng Anh / tự nhận diện thì
     * danh sách chỉ có một phần tử — không có đường lùi nào tốt hơn chính nó.
     */
    fun candidatesFor(language: String): List<AsrModel> {
        val primary = primaryFor(language)
        return if (primary.id == WHISPER_BASE_Q5_1.id) listOf(WHISPER_BASE_Q5_1)
        else listOf(primary, WHISPER_BASE_Q5_1)
    }

    /**
     * Tìm file model dùng được trong [dir].
     *
     * Chỉ kiểm **sự tồn tại và kích thước** ở đây (rẻ, chạy được mỗi lần mở app). Băm sha256
     * tốn hàng trăm ms trên máy thật nên tách riêng ở [verifySha256] và chỉ gọi sau khi tải
     * về hoặc khi người dùng nghi ngờ file hỏng (OD-6).
     *
     * File sai kích thước bị coi như **không có**: file cụt do tải dở mà vẫn được nạp sẽ làm
     * whisper.cpp đọc rác, hỏng theo kiểu khó lần ra hơn nhiều so với việc lùi model.
     */
    fun resolve(dir: File, language: String, bundledDir: File? = null): ResolvedAsrModel? {
        val directories = listOfNotNull(dir, bundledDir).distinct()
        candidatesFor(language).forEachIndexed { index, model ->
            for (directory in directories) {
                val resolved = resolveExact(directory, model)
                if (resolved != null) return resolved.copy(fallback = index > 0)
            }
        }
        return null
    }

    /** Kiểm tra toàn vẹn file. Trả false cả khi không đọc được file. */
    fun verifySha256(file: File): Boolean {
        val expected = all.firstOrNull { it.fileName == file.name }?.sha256 ?: return false
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) } == expected
        } catch (e: Exception) {
            false
        }
    }
}
