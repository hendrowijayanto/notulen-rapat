package id.ac.tsu.notulen

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the offline models from the sherpa-onnx GitHub releases on first use.
 * Everything runs on the phone afterwards; no audio ever leaves the device.
 */
object ModelManager {
    private const val BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

    data class WhisperOption(val key: String, val label: String, val note: String)

    val whisperOptions = listOf(
        WhisperOption("tiny", "Whisper Tiny", "Paling cepat, akurasi rendah. Unduhan ± 100 MB."),
        WhisperOption("base", "Whisper Base", "Seimbang cepat & akurat. Unduhan ± 200 MB."),
        WhisperOption("small", "Whisper Small", "Paling akurat untuk bahasa Indonesia, proses lebih lama. Unduhan ± 600 MB."),
    )

    fun root(ctx: Context) = File(ctx.filesDir, "models").apply { mkdirs() }
    fun diarDir(ctx: Context) = File(root(ctx), "diarization").apply { mkdirs() }
    fun whisperDir(ctx: Context, key: String) = File(root(ctx), "whisper-$key").apply { mkdirs() }

    fun segmentation(ctx: Context) = File(diarDir(ctx), "segmentation.onnx")
    fun embedding(ctx: Context) = File(diarDir(ctx), "embedding.onnx")
    fun vad(ctx: Context) = File(diarDir(ctx), "silero_vad.onnx")
    fun encoder(ctx: Context, key: String) = File(whisperDir(ctx, key), "encoder.int8.onnx")
    fun decoder(ctx: Context, key: String) = File(whisperDir(ctx, key), "decoder.int8.onnx")
    fun tokens(ctx: Context, key: String) = File(whisperDir(ctx, key), "tokens.txt")

    fun diarReady(ctx: Context) = segmentation(ctx).length() > 0 && embedding(ctx).length() > 0 && vad(ctx).length() > 0
    fun whisperReady(ctx: Context, key: String) =
        encoder(ctx, key).length() > 0 && decoder(ctx, key).length() > 0 && tokens(ctx, key).length() > 0

    fun allReady(ctx: Context, key: String) = diarReady(ctx) && whisperReady(ctx, key)

    fun deleteWhisper(ctx: Context, key: String) {
        whisperDir(ctx, key).deleteRecursively()
    }

    /** Downloads whatever is missing for the given whisper model. Blocking; call from a worker thread. */
    fun downloadAll(ctx: Context, key: String, progress: (String, Float) -> Unit, cancelled: () -> Boolean) {
        if (!segmentation(ctx).exists() || segmentation(ctx).length() == 0L) {
            progress("Mengunduh model pemisah pembicara (1/3)", 0f)
            downloadTar(
                "$BASE/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
                mapOf("/model.onnx" to segmentation(ctx)),
                { p -> progress("Mengunduh model pemisah pembicara (1/3)", p) }, cancelled
            )
        }
        if (!embedding(ctx).exists() || embedding(ctx).length() == 0L) {
            progress("Mengunduh model pengenal suara (2/3)", 0f)
            downloadFile(
                "$BASE/speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
                embedding(ctx), { p -> progress("Mengunduh model pengenal suara (2/3)", p) }, cancelled
            )
        }
        if (vad(ctx).length() == 0L) {
            progress("Mengunduh model pendeteksi suara", 0f)
            downloadFile(
                "$BASE/asr-models/silero_vad.onnx", vad(ctx),
                { p -> progress("Mengunduh model pendeteksi suara", p) }, cancelled
            )
        }
        if (!whisperReady(ctx, key)) {
            val label = "Mengunduh model Whisper $key (3/3)"
            progress(label, 0f)
            downloadTar(
                "$BASE/asr-models/sherpa-onnx-whisper-$key.tar.bz2",
                mapOf(
                    "-encoder.int8.onnx" to encoder(ctx, key),
                    "-decoder.int8.onnx" to decoder(ctx, key),
                    "-tokens.txt" to tokens(ctx, key),
                ),
                { p -> progress(label, p) }, cancelled
            )
        }
        if (!allReady(ctx, key)) throw IllegalStateException("Model tidak lengkap setelah diunduh. Coba unduh ulang.")
    }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(8) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30_000
            c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", "NORA/1.0")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IllegalStateException("Redirect tanpa lokasi")
                u = URL(URL(u), loc).toString()
                c.disconnect()
            } else if (code == 200) {
                return c
            } else {
                c.disconnect()
                throw IllegalStateException("Gagal mengunduh (HTTP $code). Periksa koneksi internet.")
            }
        }
        throw IllegalStateException("Terlalu banyak redirect")
    }

    private class Counting(inp: InputStream, val total: Long, val cb: (Float) -> Unit, val cancelled: () -> Boolean) :
        FilterInputStream(inp) {
        var n = 0L
        var lastReport = 0L
        private fun tick(k: Int) {
            if (k > 0) n += k
            if (cancelled()) throw InterruptedException("Dibatalkan")
            if (total > 0 && n - lastReport > 512 * 1024) {
                lastReport = n
                cb((n.toFloat() / total).coerceIn(0f, 1f))
            }
        }

        override fun read(): Int {
            val r = super.read(); if (r >= 0) tick(1); return r
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = super.read(b, off, len); tick(r); return r
        }
    }

    private fun downloadFile(url: String, dest: File, cb: (Float) -> Unit, cancelled: () -> Boolean) {
        val c = open(url)
        val tmp = File(dest.path + ".part")
        try {
            Counting(BufferedInputStream(c.inputStream), c.contentLengthLong, cb, cancelled).use { inp ->
                tmp.outputStream().use { out -> inp.copyTo(out, 256 * 1024) }
            }
            if (!tmp.renameTo(dest)) throw IllegalStateException("Gagal menyimpan ${dest.name}")
        } finally {
            tmp.delete()
            c.disconnect()
        }
    }

    /** Streams a .tar.bz2 and keeps only entries whose names end with the given suffixes. */
    private fun downloadTar(url: String, wanted: Map<String, File>, cb: (Float) -> Unit, cancelled: () -> Boolean) {
        val c = open(url)
        val found = mutableSetOf<String>()
        try {
            val counting = Counting(BufferedInputStream(c.inputStream, 256 * 1024), c.contentLengthLong, cb, cancelled)
            TarArchiveInputStream(BZip2CompressorInputStream(counting)).use { tar ->
                while (true) {
                    val e = tar.nextEntry ?: break
                    if (e.isDirectory) continue
                    val match = wanted.entries.firstOrNull { (suffix, _) ->
                        e.name.endsWith(suffix) && !(suffix == "/model.onnx" && e.name.endsWith(".int8.onnx"))
                    } ?: continue
                    val dest = match.value
                    val tmp = File(dest.path + ".part")
                    tmp.outputStream().use { out -> tar.copyTo(out, 256 * 1024) }
                    if (!tmp.renameTo(dest)) throw IllegalStateException("Gagal menyimpan ${dest.name}")
                    found += match.key
                    if (found.size == wanted.size) break
                }
            }
        } finally {
            c.disconnect()
        }
        if (found.size != wanted.size) throw IllegalStateException("Isi arsip model tidak sesuai: $url")
    }
}
