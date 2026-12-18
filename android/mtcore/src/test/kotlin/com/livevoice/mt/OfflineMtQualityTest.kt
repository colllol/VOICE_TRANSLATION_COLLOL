package com.livevoice.mt

import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class OfflineMtQualityTest(private val case: MtQualityCase) {
    @Test fun semanticQualityGate() {
        val result = model.translate(case.input, source = case.source, target = case.target)
        println("${case.source}-${case.target}: '${case.input}' -> '${result.text}'")
        MtQualityAssertions.assertTranslation(case, result.text)
    }

    companion object {
        private val model by lazy { MarianMt(File("../../models/offline-dev7/assets/offline/mt")) }

        @JvmStatic @Parameterized.Parameters(name = "{index}: {0}")
        fun cases(): Collection<Array<Any>> = loadMtQualityCases().also {
            check(it.isNotEmpty()) { "quality fixture rỗng" }
        }.map { arrayOf<Any>(it) }

        @JvmStatic @org.junit.AfterClass
        fun closeModel() { model.close() }
    }
}
