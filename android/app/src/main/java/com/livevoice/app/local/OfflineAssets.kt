package com.livevoice.app.local

import android.content.Context
import java.io.File
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/** Called on the pipeline loader, never on the main thread. Keep user models separate. */
internal object OfflineAssets {
    fun root(files: File) = File(files, "models/offline-v7")

    @Synchronized fun prepare(context: Context, group: String): File {
        val dir = root(context.filesDir)
        context.assets.open("offline/manifest.tsv").bufferedReader().useLines { rows ->
            rows.forEach { row ->
                val (sha, bytes, path) = row.split('\t')
                if (path.startsWith("$group/")) {
                    install(File(dir, path), bytes.toLong(), sha) { context.assets.open("offline/$path") }
                }
            }
        }
        return File(dir, group)
    }

    fun install(file: File, size: Long, sha: String, open: () -> InputStream) {
        val stamp = File(file.parentFile, "${file.name}.sha256")
        if (file.isFile && file.length() == size && stamp.isFile && stamp.readText() == sha) return
        check(file.parentFile!!.let { it.isDirectory || it.mkdirs() })
        val tmp = File(file.parentFile, "${file.name}.part")
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            DigestInputStream(open(), hash).use { input ->
                tmp.outputStream().use { output -> check(input.copyTo(output, 256 * 1024) == size) }
            }
            check(hash.digest().joinToString("") { "%02x".format(it) } == sha)
            check(tmp.renameTo(file))
            stamp.writeText(sha)
        } finally { tmp.delete() }
    }
}
