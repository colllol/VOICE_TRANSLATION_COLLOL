package com.livevoice.mt

import java.io.File
import java.text.Normalizer
import org.junit.Assert.*
import org.junit.Test

/**
 * Assertions ngữ nghĩa của quality gate: kiểm từ khoá/điểm nghĩa, không ép trùng nguyên văn.
 * Normalization bỏ dấu cho tiếng Việt để checker không bị ảnh hưởng bởi khác biệt dấu thanh.
 */
object MtQualityAssertions {
    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace("đ", "d").replace("Đ", "d")
            .lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")

    fun assertTranslation(case: MtQualityCase, actual: String) {
        val normalized = normalize(actual)
        fun matches(expression: String): Boolean = expression.split('/').any { variant ->
            val token = normalize(variant)
            if (token.isBlank()) false
            else if (token.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
                normalized.contains(token)
            } else {
                " $normalized ".contains(" $token ")
            }
        }
        val missing = case.mustContain.filterNot(::matches)
        assertTrue(
            "MT ${case.source}→${case.target} thiếu $missing: '$actual' (input: '${case.input}')",
            missing.isEmpty(),
        )
        assertFalse(
            "MT ${case.source}→${case.target} còn chứa ${case.forbidden}: '$actual' (input: '${case.input}')",
            case.forbidden.any(::matches),
        )
    }
}

data class MtQualityCase(
    val source: String,
    val target: String,
    val input: String,
    val mustContain: List<String>,
    val forbidden: List<String>,
)

class MtQualityAssertionsTest {
    private fun case() = MtQualityCase(
        source = "zh", target = "vi", input = "火车站在哪里？",
        mustContain = listOf("ga", "dau"), forbidden = listOf("tau"),
    )

    @Test fun `output sai nghĩa bị giữ đỏ`() {
        val error = runCatching { MtQualityAssertions.assertTranslation(case(), "Tàu ở đâu?") }
            .exceptionOrNull()
        assertTrue(error is AssertionError)
        assertTrue(error!!.message!!.contains("thiếu [ga]"))
    }

    @Test fun `paraphrase đúng nghĩa vẫn đạt`() {
        MtQualityAssertions.assertTranslation(case(), "Nhà ga ở đâu vậy?")
    }

    @Test fun `tram tau là nơi chốn không phải phương tiện`() {
        MtQualityAssertions.assertTranslation(
            MtQualityCase("en", "vi", "Where is the train station?",
                listOf("nhà ga/trạm tàu/trạm xe lửa", "đâu"), emptyList()),
            "Trạm tàu ở đâu?",
        )
    }

    @Test fun `từ khóa tiếng Trung liền nhau vẫn đạt`() {
        MtQualityAssertions.assertTranslation(
            MtQualityCase("vi", "zh", "Nhà ga ở đâu?",
                listOf("火车站/车站", "哪里/哪儿"), emptyList()),
            "火车站在哪里？",
        )
    }

    @Test fun `từ ghép khác nghĩa không được nhận nhầm`() {
        val error = runCatching {
            MtQualityAssertions.assertTranslation(
                MtQualityCase("vi", "en", "Nhà ga ở đâu?", listOf("station"), emptyList()),
                "It is stationary.",
            )
        }.exceptionOrNull()
        assertTrue(error is AssertionError)
    }

    @Test fun `fixture có cặp vi en và zh vi`() {
        val cases = loadMtQualityCases()
        assertTrue(cases.any { it.source == "vi" && it.target == "en" })
        assertTrue(cases.any { it.source == "zh" && it.target == "vi" })
        assertTrue(cases.all { it.mustContain.isNotEmpty() })
    }
}

internal fun loadMtQualityCases(): List<MtQualityCase> {
    val file = listOf(
        File("src/test/resources/offline-mt-quality.tsv"),
        File("mtcore/src/test/resources/offline-mt-quality.tsv"),
    ).firstOrNull { it.isFile } ?: error("missing offline-mt-quality.tsv")
    return file.readLines().mapIndexed { index, line ->
        if (index == 0 || line.isBlank()) null else {
            val fields = line.split('\t')
            require(fields.size == 5) { "offline-mt-quality.tsv:${index + 1} cần 5 cột" }
            val (source, target, input, mustContain, forbidden) = fields
            MtQualityCase(
                source, target, input,
                mustContain.split('|').filter { it.isNotBlank() },
                forbidden.split('|').filter { it.isNotBlank() },
            )
        }
    }.filterNotNull()
}
