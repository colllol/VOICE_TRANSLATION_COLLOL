package com.livevoice.app.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator
import kotlin.math.sin

class PersonalVoiceTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private fun voiced(hz: Int = 183) = ShortArray(144000) {
        (8500 * sin(2 * Math.PI * hz * it / 24000)).toInt().toShort()
    }

    @Test fun rejectsSilenceShortClicksAndClipping() {
        assertFalse(PersonalVoice.usable(ShortArray(144000)))
        assertFalse(PersonalVoice.usable(voiced().copyOf(143999)))
        assertFalse(PersonalVoice.usable(ShortArray(144000) { if (it < 3000) 31000 else 0 }))
        assertFalse(PersonalVoice.usable(ShortArray(144000) { Short.MIN_VALUE }))
        assertTrue(PersonalVoice.usable(voiced()))
    }

    @Test fun longTranslationIsSpokenInOrderWithinTheNativeLimit() {
        val phrase = "Please send the report today. ".repeat(23).trim()
        val parts = PocketSpeech.chunks(phrase).toList()
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length in 1..300 && it.isNotBlank() })
        assertEquals(phrase, parts.joinToString(" "))
        assertEquals(listOf("Hello there!"), PocketSpeech.chunks(" Hello there! ").toList())
        assertTrue(PocketSpeech.chunks("  ").none())
    }

    @Test fun unbrokenTextNeverSplitsASurrogatePair() {
        val text = "x" + "\uD83D\uDE00".repeat(320)
        val parts = PocketSpeech.chunks(text).toList()
        assertTrue(parts.all { it.length in 1..300 && !it.last().isHighSurrogate() })
        assertEquals(text, parts.joinToString(""))
    }

    @Test fun recordingNeedsExplicitOptInAndEnglishMic() {
        assertTrue(PersonalVoice.route("en", mic = true, enabled = true))
        assertFalse(PersonalVoice.route("vi", mic = true, enabled = true))
        assertFalse(PersonalVoice.route("en", mic = false, enabled = true))
        assertFalse(PersonalVoice.route("en", mic = true, enabled = false))
    }

    @Test fun saveNeedsConsentReplaceDisablesAndDeletePersists() {
        val file = folder.root.resolve("sample")
        val store = PersonalVoice(file) { key }
        assertNull(store.read())
        assertThrows(IllegalArgumentException::class.java) { store.save(voiced(), consent = false) }
        assertFalse(file.exists())
        store.save(voiced(), consent = true)
        assertFalse(store.read()!!.enabled)
        store.enable(true)
        val reopened = PersonalVoice(file) { key }
        assertTrue(reopened.read()!!.enabled)
        assertArrayEquals(voiced(), reopened.read()!!.pcm)
        assertThrows(IllegalArgumentException::class.java) { store.save(ShortArray(144000), true) }
        assertTrue(store.read()!!.enabled)
        store.save(voiced(202), true)
        assertFalse(reopened.read()!!.enabled)
        assertArrayEquals(voiced(202), reopened.read()!!.pcm)
        store.delete()
        assertNull(reopened.read())
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun encryptedSampleRejectsTamperingAndCanStillBeDeleted() {
        val file = folder.root.resolve("sample")
        val store = PersonalVoice(file) { key }
        store.save(voiced(), true)
        val first = file.readBytes()
        store.save(voiced(), true)
        assertFalse(first.contentEquals(file.readBytes()))
        first[16] = (first[16].toInt() xor 1).toByte()
        file.writeBytes(first)
        assertThrows(java.security.GeneralSecurityException::class.java) { store.read() }
        store.delete()
        assertNull(store.read())
    }
}
