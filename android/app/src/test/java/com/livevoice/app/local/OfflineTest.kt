package com.livevoice.app.local

import com.livevoice.app.mt.MtTranslator
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class OfflineTest {
    @Test fun installationRejectsCorruptionAndReusesGoodCopy() {
        val dir = Files.createTempDirectory("livevoice").toFile()
        try {
            val file = dir.resolve("mt/data")
            val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertTrue(runCatching { OfflineAssets.install(file, 3, sha) { "bad".byteInputStream() } }.isFailure)
            assertFalse(file.exists())
            OfflineAssets.install(file, 3, sha) { "abc".byteInputStream() }
            OfflineAssets.install(file, 3, sha) { error("already installed") }
            assertEquals("abc", file.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun freshInstallSupportsThirtyDirections() {
        val files = Files.createTempDirectory("livevoice").toFile()
        try {
            val pairs = MtTranslator.availablePairs(files)
            assertEquals(30, pairs.toSet().size)
            assertTrue("zh-ko" in pairs && "vi-en" in pairs && "en-de" in pairs)
            assertFalse("en-en" in pairs || "auto-en" in pairs)
        } finally { files.delete() }
    }
}