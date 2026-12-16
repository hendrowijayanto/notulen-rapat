package id.ac.tsu.notulen

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val SAMPLE_RATE = 16000
const val CH_RECORD = "rekam"
const val CH_TASK = "proses"

class NotulenApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_RECORD, "Perekaman rapat", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_TASK, "Proses transkripsi & unduhan", NotificationManager.IMPORTANCE_LOW)
        )
        Store.recoverInterrupted(this)
    }
}

// ---------------------------------------------------------------- model data

object Status {
    const val RECORDING = "RECORDING"
    const val RECORDED = "RECORDED"
    const val PROCESSING = "PROCESSING"
    const val DONE = "DONE"
    const val ERROR = "ERROR"
}

data class Meeting(
    val id: String,
    val title: String,
    val createdAt: Long,
    val durationSec: Double,
    val status: String,
    val error: String? = null,
    val speakers: Map<Int, String> = emptyMap(),
    val live: Boolean = false,
) {
    fun speakerName(i: Int): String = speakers[i] ?: "Pembicara ${i + 1}"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("title", title); put("createdAt", createdAt)
        put("durationSec", durationSec); put("status", status)
        put("error", error ?: JSONObject.NULL)
        put("live", live)
        put("speakers", JSONObject().apply { speakers.forEach { (k, v) -> put(k.toString(), v) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Meeting {
            val sp = mutableMapOf<Int, String>()
            o.optJSONObject("speakers")?.let { s -> s.keys().forEach { k -> sp[k.toInt()] = s.getString(k) } }
            return Meeting(
                id = o.getString("id"),
                title = o.optString("title", "Rapat"),
                createdAt = o.optLong("createdAt"),
                durationSec = o.optDouble("durationSec", 0.0),
                status = o.optString("status", Status.RECORDED),
                error = if (o.isNull("error")) null else o.optString("error"),
                speakers = sp,
                live = o.optBoolean("live", false),
            )
        }
    }
}

data class Turn(val start: Double, val end: Double, val speaker: Int, val text: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("start", start); put("end", end); put("speaker", speaker); put("text", text)
    }

    companion object {
        fun fromJson(o: JSONObject) = Turn(
            o.getDouble("start"), o.getDouble("end"), o.getInt("speaker"), o.getString("text")
        )
    }
}

// ---------------------------------------------------------------- storage

object Store {
    fun root(ctx: Context) = File(ctx.filesDir, "meetings").apply { mkdirs() }
    fun dir(ctx: Context, id: String) = File(root(ctx), id).apply { mkdirs() }
    fun audio(ctx: Context, id: String) = File(dir(ctx, id), "audio.wav")

    fun list(ctx: Context): List<Meeting> =
        root(ctx).listFiles()?.mapNotNull { d -> load(ctx, d.name) }?.sortedByDescending { it.createdAt }
            ?: emptyList()

    fun load(ctx: Context, id: String): Meeting? = try {
        val f = File(File(root(ctx), id), "meta.json")
        if (f.exists()) Meeting.fromJson(JSONObject(f.readText())) else null
    } catch (e: Exception) {
        null
    }

    @Synchronized
    fun save(ctx: Context, m: Meeting) {
        val f = File(dir(ctx, m.id), "meta.json")
        val tmp = File(f.path + ".tmp")
        tmp.writeText(m.toJson().toString(2))
        tmp.renameTo(f)
        AppState.bump()
    }

    fun update(ctx: Context, id: String, change: (Meeting) -> Meeting) {
        synchronized(this) {
            val m = load(ctx, id) ?: return
            save(ctx, change(m))
        }
    }

    fun loadTurns(ctx: Context, id: String): List<Turn> = try {
        val f = File(dir(ctx, id), "transcript.json")
        if (!f.exists()) emptyList() else {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { Turn.fromJson(a.getJSONObject(it)) }
        }
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    fun saveTurns(ctx: Context, id: String, turns: List<Turn>) {
        val a = JSONArray()
        turns.forEach { a.put(it.toJson()) }
        val f = File(dir(ctx, id), "transcript.json")
        val tmp = File(f.path + ".tmp")
        tmp.writeText(a.toString(1))
        tmp.renameTo(f)
        AppState.bump()
    }

    fun delete(ctx: Context, id: String) {
        File(root(ctx), id).deleteRecursively()
        AppState.bump()
    }

    /** After a crash or forced stop: fix meetings left in RECORDING / PROCESSING. */
    fun recoverInterrupted(ctx: Context) {
        list(ctx).forEach { m ->
            when (m.status) {
                Status.RECORDING -> {
                    val f = audio(ctx, m.id)
                    if (f.exists()) WavIO.fixHeader(f)
                    save(ctx, m.copy(status = Status.RECORDED, durationSec = WavIO.durationSec(f)))
                }
                Status.PROCESSING -> save(
                    ctx, m.copy(status = Status.ERROR, error = "Proses terhenti (aplikasi ditutup). Silakan proses ulang.")
                )
            }
        }
    }
}

// ---------------------------------------------------------------- settings

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var whisperModel: String
        get() = p.getString("whisper", "base") ?: "base"
        set(v) = p.edit().putString("whisper", v).apply()

    /** "id", "en" or "" (auto-detect) */
    var language: String
        get() = p.getString("lang", "id") ?: "id"
        set(v) = p.edit().putString("lang", v).apply()

    /** pyannote clustering threshold; larger = fewer speakers */
    var threshold: Float
        get() = p.getFloat("threshold", 0.5f)
        set(v) = p.edit().putFloat("threshold", v).apply()

    /** "rapat" (far-field, with AGC/noise suppression), "standar", "mentah" */
    var micMode: String
        get() = p.getString("mic", "rapat") ?: "rapat"
        set(v) = p.edit().putString("mic", v).apply()

    /** digital boost for quiet / distant voices before recognition */
    var boost: Boolean
        get() = p.getBoolean("boost", true)
        set(v) = p.edit().putBoolean("boost", v).apply()

    /** 0.2 (very sensitive, picks up soft voices) .. 0.6 (only clear voices) */
    var vadThreshold: Float
        get() = p.getFloat("vad", 0.35f)
        set(v) = p.edit().putFloat("vad", v).apply()

    /** transcribe while recording */
    var liveEnabled: Boolean
        get() = p.getBoolean("live", true)
        set(v) = p.edit().putBoolean("live", v).apply()

    var threads: Int
        get() = p.getInt("threads", Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
        set(v) = p.edit().putInt("threads", v).apply()
}

// ---------------------------------------------------------------- shared UI state

data class RecState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val meetingId: String? = null,
    val elapsedMs: Long = 0,
    val level: Float = 0f,
    val finishing: Boolean = false,
    val live: Boolean = false,         // live transcription running
    val liveLagSec: Double = 0.0,      // how far the live text is behind the audio
    val liveNote: String? = null,
    val liveTurns: List<Turn> = emptyList(),
)

data class TaskState(
    val kind: String,          // "process" or "download"
    val meetingId: String? = null,
    val label: String,
    val progress: Float,       // 0..1, or <0 for indeterminate
)

object AppState {
    val recording = MutableStateFlow(RecState())
    val task = MutableStateFlow<TaskState?>(null)
    val message = MutableStateFlow<String?>(null)
    val version = MutableStateFlow(0)
    fun rec(change: (RecState) -> RecState) = recording.update(change)
    fun bump() {
        version.value = version.value + 1
    }
}

// ---------------------------------------------------------------- WAV (16 kHz, mono, PCM16)

object WavIO {
    fun header(dataBytes: Long): ByteArray {
        val b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + dataBytes).toInt())
        b.put("WAVE".toByteArray()); b.put("fmt ".toByteArray())
        b.putInt(16); b.putShort(1); b.putShort(1)
        b.putInt(SAMPLE_RATE); b.putInt(SAMPLE_RATE * 2); b.putShort(2); b.putShort(16)
        b.put("data".toByteArray()); b.putInt(dataBytes.toInt())
        return b.array()
    }

    fun fixHeader(f: File) {
        RandomAccessFile(f, "rw").use { r ->
            val data = (r.length() - 44).coerceAtLeast(0)
            r.seek(0); r.write(header(data))
        }
    }

    fun numSamples(f: File): Long = if (f.exists()) ((f.length() - 44) / 2).coerceAtLeast(0) else 0

    fun durationSec(f: File): Double = numSamples(f).toDouble() / SAMPLE_RATE

    /** Reads samples [from, to) as floats in [-1, 1]. */
    fun read(f: File, from: Long, to: Long): FloatArray {
        val n = (to - from).coerceAtLeast(0).toInt()
        val out = FloatArray(n)
        RandomAccessFile(f, "r").use { r ->
            r.seek(44 + from * 2)
            val buf = ByteArray(64 * 1024)
            var idx = 0
            while (idx < n) {
                val want = minOf(buf.size, (n - idx) * 2)
                val got = r.read(buf, 0, want)
                if (got <= 0) break
                var i = 0
                while (i + 1 < got) {
                    val s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
                    out[idx++] = s.toShort() / 32768f
                    i += 2
                }
            }
        }
        return out
    }
}

fun fmtTime(sec: Double): String {
    val s = sec.toLong()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%02d:%02d".format(s / 60, s % 60)
}

// ---------------------------------------------------------------- gain for distant voices

object Gain {
    private const val TARGET_RMS = 0.08f   // about -22 dBFS: a comfortable speech level for Whisper
    private const val MAX_GAIN = 20f

    /** Scales an utterance so soft or distant speakers reach a normal level (peak-limited). */
    fun normalize(x: FloatArray): FloatArray {
        if (x.isEmpty()) return x
        // RMS over the louder half of 20 ms frames, so pauses inside the utterance don't count
        val frame = 320
        val energies = ArrayList<Float>()
        var i = 0
        while (i + frame <= x.size) {
            var e = 0f
            for (k in i until i + frame) e += x[k] * x[k]
            energies += e / frame
            i += frame
        }
        if (energies.isEmpty()) return x
        energies.sortDescending()
        val top = energies.take(maxOf(1, energies.size / 2))
        val rms = kotlin.math.sqrt(top.average()).toFloat()
        if (rms < 1e-5f) return x
        var peak = 0f
        for (v in x) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
        var g = (TARGET_RMS / rms).coerceIn(1f, MAX_GAIN)
        if (peak * g > 0.98f) g = maxOf(1f, 0.98f / peak)
        if (g <= 1.05f) return x
        return FloatArray(x.size) { x[it] * g }
    }
}

/** Slow automatic gain for the live voice detector, so soft voices still trigger it. */
class SoftAgc(private val maxGain: Float = 8f) {
    private var gain = 1f
    private var level = 0.02f
    fun process(x: FloatArray): FloatArray {
        var e = 0f
        for (v in x) e += v * v
        val rms = kotlin.math.sqrt(e / maxOf(1, x.size))
        // follow speech level quickly upward, slowly downward; ignore near-silence
        if (rms > 0.002f) level = if (rms > level) 0.7f * level + 0.3f * rms else 0.995f * level + 0.005f * rms
        val want = (0.08f / level).coerceIn(1f, maxGain)
        gain = 0.95f * gain + 0.05f * want
        return FloatArray(x.size) { (x[it] * gain).coerceIn(-1f, 1f) }
    }
}
