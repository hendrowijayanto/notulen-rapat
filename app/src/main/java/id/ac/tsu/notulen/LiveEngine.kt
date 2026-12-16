package id.ac.tsu.notulen

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Live transcription while recording:
 *   microphone → VAD (silero) cuts utterances → voice print assigns the speaker
 *   (online clustering) → Whisper turns the utterance into text.
 * Text appears a few seconds after each person stops talking.
 */
class LiveEngine(private val ctx: Context, private val meetingId: String) {

    companion object {
        private const val TAG = "LiveEngine"
        private const val MAX_BACKLOG_SEC = 240.0   // phone too slow → fall back to processing after the meeting
        private const val MAX_SPEAKERS = 15
    }

    private val st = Settings(ctx)
    private val queue = LinkedBlockingQueue<FloatArray>()
    private val fed = AtomicLong(0)        // samples handed to the engine
    private val consumed = AtomicLong(0)   // samples processed by VAD
    @Volatile private var stopping = false
    @Volatile var failed = false           // engine gave up; caller should run the full process
        private set

    private val turns = ArrayList<Turn>()
    private val centroids = ArrayList<FloatArray>()
    private val counts = ArrayList<Int>()
    private var lastSpeaker = 0
    private val cosThreshold = (1f - st.threshold).coerceIn(0.3f, 0.65f)

    private val worker = Thread({ loop() }, "live-asr")

    fun start() = worker.start()

    /** Called from the recording thread with each chunk that is written to the file. */
    fun feed(samples: FloatArray) {
        if (failed || stopping) return
        queue.offer(samples)
        fed.addAndGet(samples.size.toLong())
        val backlog = (fed.get() - consumed.get()).toDouble() / SAMPLE_RATE
        if (backlog > MAX_BACKLOG_SEC) giveUp("HP kurang cepat untuk transkripsi langsung; teks akan diproses setelah rapat selesai.")
    }

    /** Stops after the remaining audio is transcribed. Blocking. Returns the turns. */
    fun finish(): List<Turn> {
        stopping = true
        worker.join()
        return synchronized(turns) { ArrayList(turns) }
    }

    private fun giveUp(note: String) {
        if (failed) return
        failed = true
        queue.clear()
        AppState.rec { it.copy(live = false, liveNote = note) }
    }

    private fun publish() {
        val lag = (fed.get() - consumed.get()).toDouble() / SAMPLE_RATE
        val snapshot = synchronized(turns) { ArrayList(turns) }
        AppState.rec { it.copy(live = true, liveTurns = snapshot, liveLagSec = lag) }
    }

    private fun loop() {
        val model = st.whisperModel
        var vad: Vad? = null
        var asr: OfflineRecognizer? = null
        var ex: SpeakerEmbeddingExtractor? = null
        try {
            vad = Vad(
                null, VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = ModelManager.vad(ctx).absolutePath,
                        threshold = st.vadThreshold,
                        minSilenceDuration = 0.6f,
                        minSpeechDuration = 0.3f,
                        windowSize = 512,
                        maxSpeechDuration = 20f,
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                )
            )
            ex = SpeakerEmbeddingExtractor(
                null, SpeakerEmbeddingExtractorConfig(model = ModelManager.embedding(ctx).absolutePath, numThreads = 1)
            )
            asr = OfflineRecognizer(
                null, OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = ModelManager.encoder(ctx, model).absolutePath,
                            decoder = ModelManager.decoder(ctx, model).absolutePath,
                            language = st.language,
                            task = "transcribe",
                        ),
                        tokens = ModelManager.tokens(ctx, model).absolutePath,
                        numThreads = st.threads,
                        modelType = "whisper",
                    ),
                    decodingMethod = "greedy_search",
                )
            )
            publish()

            // VAD works on 512-sample windows
            val window = 512
            val agc = if (st.boost) SoftAgc() else null
            val pending = FloatArray(window)
            var filled = 0
            while (!failed) {
                val chunk = queue.poll(200, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                    if (stopping) break else continue
                }
                var i = 0
                while (i < chunk.size) {
                    val n = minOf(window - filled, chunk.size - i)
                    System.arraycopy(chunk, i, pending, filled, n)
                    filled += n; i += n
                    if (filled == window) {
                        vad.acceptWaveform(agc?.process(pending) ?: pending.copyOf())
                        filled = 0
                    }
                }
                consumed.addAndGet(chunk.size.toLong())
                drain(vad, asr, ex)
            }
            if (!failed) {
                if (filled > 0) vad.acceptWaveform(pending.copyOf(filled).let { agc?.process(it) ?: it })
                vad.flush()
                drain(vad, asr, ex)
                publish()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "live engine failed", e)
            giveUp("Transkripsi langsung berhenti (${e.message}); teks akan diproses setelah rapat selesai.")
        } finally {
            vad?.release(); asr?.release(); ex?.release()
        }
    }

    private fun drain(vad: Vad, asr: OfflineRecognizer, ex: SpeakerEmbeddingExtractor) {
        while (!vad.empty() && !failed) {
            val seg = vad.front()
            vad.pop()
            val samples = seg.samples
            val start = seg.start.toDouble() / SAMPLE_RATE
            val dur = samples.size.toDouble() / SAMPLE_RATE
            if (dur < 0.4) continue

            val spk = assignSpeaker(ex, samples, dur)

            val stream = asr.createStream()
            stream.acceptWaveform(if (st.boost) Gain.normalize(samples) else samples, SAMPLE_RATE)
            asr.decode(stream)
            val text = cleanTranscript(asr.getResult(stream).text, dur)
            stream.release()
            if (text.isEmpty()) continue

            synchronized(turns) {
                val last = turns.lastOrNull()
                if (last != null && last.speaker == spk && start - last.end < 1.5) {
                    turns[turns.size - 1] = last.copy(end = start + dur, text = last.text + " " + text)
                } else {
                    turns += Turn(start, start + dur, spk, text)
                }
            }
            publish()
            if (turns.size % 5 == 0) Store.saveTurns(ctx, meetingId, synchronized(turns) { ArrayList(turns) })
        }
    }

    private fun assignSpeaker(ex: SpeakerEmbeddingExtractor, samples: FloatArray, dur: Double): Int {
        if (dur < 1.0 && centroids.isNotEmpty()) return lastSpeaker
        val s = ex.createStream()
        s.acceptWaveform(samples, SAMPLE_RATE)
        s.inputFinished()
        val emb = if (ex.isReady(s)) normalize(ex.compute(s)) else null
        s.release()
        if (emb == null) return lastSpeaker

        var best = -2f; var bi = -1
        centroids.forEachIndexed { i, c ->
            var dot = 0f
            for (k in c.indices) dot += c[k] * emb[k]
            if (dot > best) { best = dot; bi = i }
        }
        val spk = if (bi >= 0 && (best >= cosThreshold || centroids.size >= MAX_SPEAKERS)) {
            val n = counts[bi].coerceAtMost(30).toFloat()
            val c = centroids[bi]
            centroids[bi] = normalize(FloatArray(c.size) { c[it] * n + emb[it] })
            counts[bi] = counts[bi] + 1
            bi
        } else {
            centroids += emb; counts += 1
            centroids.size - 1
        }
        lastSpeaker = spk
        return spk
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0.0
        v.forEach { n += it * it }
        val d = sqrt(n).toFloat().takeIf { it > 1e-6f } ?: 1f
        return FloatArray(v.size) { v[it] / d }
    }
}
