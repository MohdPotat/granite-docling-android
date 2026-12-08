package io.github.mohdpotat.gdv2.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * The two GGUF files for Granite Docling V2 500M (Q4_K_M text model + F16 vision projector), converted for
 * llama.cpp PR #33607 by MohammadAminDHM. URLs are pinned to one Hugging Face commit and checked by SHA-256.
 *
 * Files live in the app's external files dir, so they can also be copied in with
 *   adb push <file> /sdcard/Android/data/io.github.mohdpotat.gdv2/files/models/
 */
object ModelFiles {
    class Spec(val fileName: String, val size: Long, val sha256: String) {
        val url: String get() = "$BASE/$fileName"
    }

    private const val REPO = "MohammadAminDHM/granite-docling-v2-500m-llama.cpp"
    private const val REVISION = "7f34c7ea62b71daefa4fbbd3551199295ed061de"
    private const val BASE = "https://huggingface.co/$REPO/resolve/$REVISION"

    val TEXT = Spec(
        "granite-docling-v2-500m-text-Q4_K_M.gguf", 265_754_112L,
        "8c16fceb7ecbc41e797ba899e39b10eaffc3a20e3fddbb8dda30195b11313225",
    )
    val MMPROJ = Spec(
        "granite-docling-v2-500m-mmproj-f16.gguf", 347_105_600L,
        "45359a72a2a41de459999ff324708696d8dd4d90c71e7fc87ffcfb6c50546bcc",
    )
    val ALL = listOf(TEXT, MMPROJ)
    val totalBytes: Long get() = ALL.sumOf { it.size }

    fun dir(context: Context): File =
        (context.getExternalFilesDir("models") ?: File(context.filesDir, "models")).apply { mkdirs() }

    fun file(context: Context, spec: Spec) = File(dir(context), spec.fileName)
    private fun marker(context: Context, spec: Spec) = File(dir(context), spec.fileName + ".verified")

    /** Both files present, full size, and hash-checked once. */
    fun ready(context: Context): Boolean = ALL.all { s ->
        val f = file(context, s)
        f.length() == s.size && marker(context, s).let { it.exists() && it.readText() == s.sha256 }
    }

    /**
     * Downloads what is missing (resuming partial files) and verifies hashes.
     * [progress] gets (bytes done across both files, total bytes, status line).
     */
    suspend fun fetch(context: Context, progress: (Long, Long, String) -> Unit) = withContext(Dispatchers.IO) {
        var doneBefore = 0L
        for (s in ALL) {
            val f = file(context, s)
            if (f.length() != s.size) download(s, f) { done -> progress(doneBefore + done, totalBytes, "Downloading ${s.fileName}") }
            progress(doneBefore + s.size, totalBytes, "Checking ${s.fileName}")
            val m = marker(context, s)
            if (!(m.exists() && m.readText() == s.sha256)) {
                val got = sha256(f)
                if (got != s.sha256) {
                    f.delete()
                    throw IllegalStateException("${s.fileName}: SHA-256 mismatch (got $got). The file was deleted; try again.")
                }
                m.writeText(s.sha256)
            }
            doneBefore += s.size
        }
        progress(totalBytes, totalBytes, "Model ready")
    }

    private suspend fun download(s: Spec, dest: File, progress: (Long) -> Unit) {
        val part = File(dest.path + ".part")
        if (dest.exists() && dest.length() != s.size) dest.delete()
        var have = if (part.exists()) part.length() else 0L
        if (have > s.size) { part.delete(); have = 0 }
        val conn = (URL(s.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        try {
            val code = conn.responseCode
            if (code == 200 && have > 0) { have = 0; part.delete() }  // server ignored the range: start over
            if (code != 200 && code != 206) throw IllegalStateException("HTTP $code for ${s.url}")
            conn.inputStream.use { input ->
                FileOutputStream(part, have > 0).use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = have
                    var lastReport = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > (1 shl 20)) { progress(done); lastReport = done }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (part.length() != s.size) throw IllegalStateException("${s.fileName}: got ${part.length()} of ${s.size} bytes")
        if (!part.renameTo(dest)) throw IllegalStateException("cannot rename ${part.name}")
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
