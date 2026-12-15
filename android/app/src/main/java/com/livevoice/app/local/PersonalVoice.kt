package com.livevoice.app.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.abs

/** One authenticated record includes the opt-in, so a new sample never inherits it. */
internal class PersonalVoice(private val file: File, private val key: () -> SecretKey) {
    data class Sample(val pcm: ShortArray, val enabled: Boolean)

    fun exists() = file.isFile

    fun read(): Sample? = synchronized(lock) {
        if (!exists()) return null
        require(file.length() == (12 + 1 + COUNT * 2 + 16).toLong())
        val data = file.readBytes()
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        val plain = cipher.doFinal(data, 12, data.size - 12)
        try {
            val buffer = ByteBuffer.wrap(plain)
            val enabled = buffer.get().toInt() == 1
            val pcm = ShortArray(COUNT)
            buffer.asShortBuffer().get(pcm)
            require(usable(pcm))
            Sample(pcm, enabled)
        } finally {
            plain.fill(0)
        }
    }

    fun save(pcm: ShortArray, consent: Boolean) = synchronized(lock) {
        require(consent && usable(pcm))
        write(pcm, false)
    }

    fun enable(value: Boolean) = synchronized(lock) {
        val sample = checkNotNull(read())
        try { write(sample.pcm, value) } finally { sample.pcm.fill(0) }
    }

    private val pending get() = File(file.parentFile, file.name + ".tmp")

    private fun write(pcm: ShortArray, enabled: Boolean) {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val bytes = ByteBuffer.allocate(1 + COUNT * 2)
        bytes.put(if (enabled) 1.toByte() else 0.toByte()).asShortBuffer().put(pcm)
        try {
            pending.outputStream().use {
                it.write(cipher.iv)
                it.write(cipher.doFinal(bytes.array()))
                it.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            bytes.array().fill(0)
            pending.delete()
        }
    }

    fun delete() = synchronized(lock) {
        Files.deleteIfExists(pending.toPath())
        Files.deleteIfExists(file.toPath())
        Unit
    }

    companion object {
        const val RATE = 24000
        const val COUNT = RATE * 6
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val ALIAS = "livevoice.personal.v1"
        private val lock = Any()

        fun local(context: Context) = PersonalVoice(File(context.noBackupFilesDir, "voice-v1.enc")) {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keys.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
                generateKey()
            }
        }

        fun route(target: String, mic: Boolean, enabled: Boolean) = enabled && mic && target == "en"

        // At least 2 s of non-quiet 20 ms frames; reject heavily clipped recordings.
        fun usable(pcm: ShortArray): Boolean {
            if (pcm.size != COUNT) return false
            val frame = RATE / 50
            var clipped = 0
            var active = 0
            var sum = 0L
            for (i in pcm.indices) {
                val x = pcm[i].toInt()
                if (abs(x) >= 32700) clipped++
                sum += x * x
                if ((i + 1) % frame == 0) {
                    if (sum > frame * 220L * 220L) active++
                    sum = 0
                }
            }
            return active >= 100 && clipped < COUNT / 100
        }
    }
}
