package id.ac.tsu.notulen

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.sqrt

/**
 * Offline pipeline:
 *  1. Speaker diarization (pyannote segmentation + 3D-Speaker embeddings) in 20-minute blocks
 *     so long meetings fit in memory.
 *  2. Speakers from different blocks are linked by comparing their voice embeddings.
 *  3. Each speaker turn is transcribed with Whisper (max 28 s per piece).
 */
class Transcriber(
    private val ctx: Context,
    private val numSpeakers: Int,             // <= 0 : detect automatically
    private val progress: (String, Float) -> Unit,
    private val cancelled: () -> Boolean,
) {
    private val st = Settings(ctx)
    private val threads = st.threads

    private data class Seg(val start: Double, val end: Double, val key: Int) // key = global cluster item
    private class Item(val block: Int, var emb: FloatArray?, val dur: Double)

    fun run(audio: File): List<Turn> {
        val total = WavIO.numSamples(audio)
        if (total < SAMPLE_RATE) throw IllegalStateException("Rekaman terlalu pendek.")
        val blockLen = 20L * 60 * SAMPLE_RATE
        val nBlocks = ((total + blockLen - 1) / blockLen).toInt()

        // ---------- 1. diarization per block
        val sd = OfflineSpeakerDiarization(
            null,
            OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(
                        ModelManager.segmentation(ctx).absolutePath
                    ),
                    numThreads = threads,
                ),
                embedding = SpeakerEmbeddingExtractorConfig(
                    model = ModelManager.embedding(ctx).absolutePath, numThreads = threads
                ),
                clustering = FastClusteringConfig(
                    numClusters = if (nBlocks == 1 && numSpeakers > 0) numSpeakers else -1,
                    threshold = st.threshold,
                ),
                minDurationOn = 0.3f,
                minDurationOff = 0.5f,
            )
        )
        val extractor = SpeakerEmbeddingExtractor(
            null, SpeakerEmbeddingExtractorConfig(model = ModelManager.embedding(ctx).absolutePath, numThreads = threads)
        )

        val items = ArrayList<Item>()
        val segs = ArrayList<Seg>()
        try {
            for (b in 0 until nBlocks) {
                checkCancel()
                val from = b * blockLen
                val to = minOf(total, from + blockLen)
                val label = if (nBlocks > 1) "Memisahkan pembicara (bagian ${b + 1}/$nBlocks)" else "Memisahkan pembicara"
                progress(label, 0.3f * b / nBlocks)
                val samples = WavIO.read(audio, from, to)
                val result = sd.processWithCallback(samples, { done: Int, all: Int, _: Long ->
                    if (all > 0) progress(label, 0.3f * (b + done.toFloat() / all) / nBlocks)
                    if (cancelled()) 1 else 0
                })
                checkCancel()
                val offset = from.toDouble() / SAMPLE_RATE
                val local = result.groupBy { it.speaker }
                for ((_, list) in local) {
                    val key = items.size
                    val dur = list.sumOf { (it.end - it.start).toDouble() }
                    // voice print of this speaker in this block (only needed to link blocks)
                    val emb = if (nBlocks > 1) {
                        val longest = list.sortedByDescending { it.end - it.start }.take(6)
                        averageEmbedding(extractor, longest.map { s ->
                            val a = (s.start * SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                            val z = (s.end * SAMPLE_RATE).toInt().coerceIn(a, samples.size)
                            samples.copyOfRange(a, z)
                        })
                    } else null
                    items += Item(b, emb, dur)
                    list.forEach { segs += Seg(offset + it.start, offset + it.end, key) }
                }
            }
        } finally {
            sd.release()
            extractor.release()
        }
        if (segs.isEmpty()) return emptyList()

        // ---------- 2. link speakers across blocks
        val clusterOf = linkSpeakers(items)
        // renumber speakers by first appearance
        val sorted = segs.sortedBy { it.start }
        val order = LinkedHashMap<Int, Int>()
        sorted.forEach { s -> val c = clusterOf[s.key]; if (c !in order) order[c] = order.size }

        // ---------- 3. build pieces and transcribe
        data class Piece(val start: Double, val end: Double, val spk: Int)
        val pieces = ArrayList<Piece>()
        for (s in sorted) {
            val spk = order[clusterOf[s.key]]!!
            if (s.end - s.start < 0.4) continue
            val last = pieces.lastOrNull()
            if (last != null && last.spk == spk && s.start - last.end < 0.8 && s.end - last.start <= 28.0) {
                pieces[pieces.size - 1] = last.copy(end = maxOf(last.end, s.end))
            } else {
                pieces += Piece(s.start, s.end, spk)
            }
        }
        // split pieces longer than 28 s at the quietest point
        val final = ArrayList<Piece>()
        for (p in pieces) {
            var a = p.start
            while (p.end - a > 28.0) {
                val cut = quietestPoint(audio, a + 20.0, a + 28.0)
                final += Piece(a, cut, p.spk); a = cut
            }
            final += Piece(a, p.end, p.spk)
        }

        val model = st.whisperModel
        val recognizer = OfflineRecognizer(
            null,
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = ModelManager.encoder(ctx, model).absolutePath,
                        decoder = ModelManager.decoder(ctx, model).absolutePath,
                        language = st.language,
                        task = "transcribe",
                    ),
                    tokens = ModelManager.tokens(ctx, model).absolutePath,
                    numThreads = threads,
                    modelType = "whisper",
                ),
                decodingMethod = "greedy_search",
            )
        )
        val turns = ArrayList<Turn>()
        try {
            final.forEachIndexed { i, p ->
                checkCancel()
                progress("Mengubah suara menjadi teks (${i + 1}/${final.size})", 0.3f + 0.7f * i / final.size)
                val samples = WavIO.read(audio, (p.start * SAMPLE_RATE).toLong(), (p.end * SAMPLE_RATE).toLong())
                val stream = recognizer.createStream()
                stream.acceptWaveform(samples, SAMPLE_RATE)
                recognizer.decode(stream)
                val text = cleanText(recognizer.getResult(stream).text, p.end - p.start)
                stream.release()
                if (text.isEmpty()) return@forEachIndexed
                val last = turns.lastOrNull()
                if (last != null && last.speaker == p.spk && p.start - last.end < 1.5) {
                    turns[turns.size - 1] = last.copy(end = p.end, text = last.text + " " + text)
                } else {
                    turns += Turn(p.start, p.end, p.spk, text)
                }
            }
        } finally {
            recognizer.release()
        }
        progress("Selesai", 1f)
        return turns
    }

    private fun checkCancel() {
        if (cancelled()) throw InterruptedException("Dibatalkan")
    }

    private fun averageEmbedding(ex: SpeakerEmbeddingExtractor, clips: List<FloatArray>): FloatArray? {
        var acc: FloatArray? = null
        for (c in clips) {
            if (c.size < SAMPLE_RATE / 2) continue
            val s = ex.createStream()
            s.acceptWaveform(c, SAMPLE_RATE)
            s.inputFinished()
            if (ex.isReady(s)) {
                val e = normalize(ex.compute(s))
                acc = acc?.let { a -> FloatArray(a.size) { a[it] + e[it] } } ?: e
            }
            s.release()
        }
        return acc?.let { normalize(it) }
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        v.forEach { n += it * it }
        val d = sqrt(n).toFloat().takeIf { it > 1e-6f } ?: 1f
        return FloatArray(v.size) { v[it] / d }
    }

    private fun cos(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    /** Agglomerative linking of per-block speakers. Returns cluster id per item. */
    private fun linkSpeakers(items: List<Item>): IntArray {
        val n = items.size
        val cluster = IntArray(n) { it }
        val blocks = items.map { it.block }.toSet()
        if (blocks.size <= 1) return cluster

        // clusters: members, centroid (duration-weighted), blocks they cover
        val members = HashMap<Int, MutableList<Int>>()
        val centroid = HashMap<Int, FloatArray>()
        for (i in 0 until n) {
            members[i] = mutableListOf(i)
            items[i].emb?.let { centroid[i] = it }
        }
        val linkThreshold = 0.45f
        while (true) {
            val ids = members.keys.toList()
            if (numSpeakers > 0 && ids.size <= numSpeakers) break
            var best = -2f; var bi = -1; var bj = -1
            for (x in ids.indices) for (y in x + 1 until ids.size) {
                val i = ids[x]; val j = ids[y]
                val ci = centroid[i] ?: continue
                val cj = centroid[j] ?: continue
                // in automatic mode, never merge two speakers the diarizer already separated in the same block
                if (numSpeakers <= 0) {
                    val bI = members[i]!!.map { items[it].block }.toSet()
                    if (members[j]!!.any { items[it].block in bI }) continue
                }
                val c = cos(ci, cj)
                if (c > best) { best = c; bi = i; bj = j }
            }
            if (bi < 0) break
            if (numSpeakers <= 0 && best < linkThreshold) break
            val wi = members[bi]!!.sumOf { items[it].dur }.toFloat()
            val wj = members[bj]!!.sumOf { items[it].dur }.toFloat()
            val a = centroid[bi]!!; val b = centroid[bj]!!
            centroid[bi] = normalize(FloatArray(a.size) { a[it] * wi + b[it] * wj })
            members[bi]!!.addAll(members[bj]!!)
            members.remove(bj); centroid.remove(bj)
        }
        members.forEach { (cid, list) -> list.forEach { cluster[it] = cid } }
        return cluster
    }

    private fun quietestPoint(audio: File, from: Double, to: Double): Double {
        val a = (from * SAMPLE_RATE).toLong()
        val s = WavIO.read(audio, a, (to * SAMPLE_RATE).toLong())
        val win = SAMPLE_RATE / 5
        if (s.size < win * 2) return to
        var bestE = Double.MAX_VALUE; var bestI = s.size - win
        var i = 0
        while (i + win <= s.size) {
            var e = 0.0
            for (k in i until i + win) e += s[k] * s[k]
            if (e < bestE) { bestE = e; bestI = i }
            i += win / 2
        }
        return (a + bestI + win / 2).toDouble() / SAMPLE_RATE
    }

    private val hallucinations = listOf(
        "terima kasih telah menonton", "terima kasih sudah menonton", "terima kasih telah mendengarkan",
        "jangan lupa like", "jangan lupa subscribe", "subtitle", "terjemahan oleh", "thanks for watching",
        "selamat menonton", "music", "musik"
    )

    private fun cleanText(raw: String, dur: Double): String {
        var t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.none { it.isLetterOrDigit() }) return ""
        // collapse runaway repetitions ("ya ya ya ya ya ya ...")
        t = t.replace(Regex("""(\b[\p{L}\p{N}']+\b)([\s,.]+\1\b){4,}""", RegexOption.IGNORE_CASE), "$1")
        val norm = t.lowercase().trim(' ', '.', '!', ',', '[', ']', '(', ')')
        if (dur < 4.0 && hallucinations.any { norm == it || (norm.contains(it) && norm.length < it.length + 8) }) return ""
        return t
    }
}
