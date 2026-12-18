package com.livevoice.mt

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class OfflineMtTest {
    private val dir = File("../../models/offline-dev7/assets/offline/mt")

    @Test fun allDirectionsProduceText() {
        val examples = mapOf(
            "en" to "Where is the train station?",
            "vi" to "Nhà ga ở đâu?",
            "zh" to "火车站在哪里？",
            "de" to "Wo ist der Bahnhof?",
            "ko" to "기차역은 어디에 있나요?",
            "ja" to "駅はどこですか？",
        )
        assertTrue("missing packaged vocabulary", File(dir, "bpe.tsv").isFile)
        MarianMt(dir).use { model ->
            for ((source, text) in examples) for (target in examples.keys - source) {
                val result = model.translate(text, source = source, target = target)
                println("$source-$target: ${result.text}")
                assertTrue(result.text.isNotBlank() && result.text != text)
                assertFalse(result.capped || result.repeated)
            }
        }
    }
}