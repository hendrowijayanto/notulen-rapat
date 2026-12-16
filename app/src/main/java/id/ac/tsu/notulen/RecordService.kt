package id.ac.tsu.notulen

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.sqrt

/** Records 16 kHz mono PCM to audio.wav in a foreground service, so it keeps going with the screen off. */
class RecordService : Service() {

    companion object {
        private const val NOTIF_ID = 11
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_PAUSE = "pause"
        const val ACTION_RESUME = "resume"
        const val EXTRA_TITLE = "title"

        fun start(ctx: Context, title: String) {
            val i = Intent(ctx, RecordService::class.java).setAction(ACTION_START).putExtra(EXTRA_TITLE, title)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun send(ctx: Context, action: String) {
            ctx.startService(Intent(ctx, RecordService::class.java).setAction(action))
        }
    }

    @Volatile private var running = false
    @Volatile private var paused = false
    private var thread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!running) begin(intent.getStringExtra(EXTRA_TITLE) ?: "Rapat")
            ACTION_PAUSE -> { paused = true; AppState.rec { it.copy(paused = true) } }
            ACTION_RESUME -> { paused = false; AppState.rec { it.copy(paused = false) } }
            ACTION_STOP -> running = false
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notification(text: String) = NotificationCompat.Builder(this, CH_RECORD)
        .setSmallIcon(R.drawable.ic_notif)
        .setContentTitle("NORA • Merekam rapat")
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE
            )
        )
        .addAction(
            0, "Berhenti",
            PendingIntent.getService(
                this, 1, Intent(this, RecordService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    @SuppressLint("MissingPermission")
    private fun begin(title: String) {
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification("Ketuk untuk membuka"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
        val id = "m" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().take(4)
        Store.save(this, Meeting(id, title, System.currentTimeMillis(), 0.0, Status.RECORDING))

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val mode = Settings(this).micMode
        val source = when (mode) {
            "rapat" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            "mentah" -> MediaRecorder.AudioSource.UNPROCESSED
            else -> MediaRecorder.AudioSource.MIC
        }
        fun open(src: Int) = try {
            AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 4, SAMPLE_RATE))
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        } catch (e: Exception) {
            null
        }
        val rec = open(source) ?: open(MediaRecorder.AudioSource.MIC)
        val effects = ArrayList<android.media.audiofx.AudioEffect>()
        if (rec != null && mode == "rapat") {
            try {
                if (android.media.audiofx.AutomaticGainControl.isAvailable())
                    android.media.audiofx.AutomaticGainControl.create(rec.audioSessionId)?.let { it.enabled = true; effects += it }
                if (android.media.audiofx.NoiseSuppressor.isAvailable())
                    android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)?.let { it.enabled = true; effects += it }
            } catch (_: Exception) {}
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            AppState.message.value = "Mikrofon tidak bisa dibuka. Pastikan izin mikrofon diberikan."
            Store.update(this, id) { it.copy(status = Status.ERROR, error = "Mikrofon tidak bisa dibuka") }
            stopSelf(); return
        }

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notulen:rekam").apply { acquire(6 * 60 * 60 * 1000L) }

        running = true; paused = false
        val settings = Settings(this)
        val engine = if (settings.liveEnabled && ModelManager.allReady(this, settings.whisperModel)) {
            LiveEngine(this, id).also { it.start() }
        } else null
        AppState.recording.value = RecState(
            active = true, meetingId = id, live = engine != null,
            liveNote = if (engine == null && settings.liveEnabled) "Model belum diunduh: teks diproses setelah rapat." else null
        )
        val file = Store.audio(this, id)

        thread = Thread {
            val out = BufferedOutputStream(FileOutputStream(file), 64 * 1024)
            out.write(WavIO.header(0))
            val buf = ShortArray(SAMPLE_RATE / 10)
            val bytes = ByteArray(buf.size * 2)
            var written = 0L
            var lastNotif = 0L
            rec.startRecording()
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    for (i in 0 until n) {
                        val s = buf[i].toInt()
                        sum += (s * s).toDouble()
                        bytes[2 * i] = (s and 0xff).toByte()
                        bytes[2 * i + 1] = ((s shr 8) and 0xff).toByte()
                    }
                    val level = (sqrt(sum / n) / 6000.0).toFloat().coerceIn(0f, 1f)
                    if (!paused) {
                        out.write(bytes, 0, n * 2)
                        written += n
                        if (engine != null) engine.feed(FloatArray(n) { buf[it] / 32768f })
                    }
                    val ms = written * 1000 / SAMPLE_RATE
                    AppState.rec { it.copy(
                        elapsedMs = ms, level = if (paused) 0f else level
                    ) }
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotif > 5000) {
                        lastNotif = now
                        val nm = getSystemService(android.app.NotificationManager::class.java)
                        nm.notify(NOTIF_ID, notification((if (paused) "Dijeda • " else "") + fmtTime(ms / 1000.0)))
                    }
                }
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                effects.forEach { try { it.release() } catch (_: Exception) {} }
                rec.release()
                out.flush(); out.close()
                WavIO.fixHeader(file)
                val duration = WavIO.durationSec(file)
                Store.update(this, id) { it.copy(status = Status.RECORDED, durationSec = duration) }
                if (engine != null) {
                    AppState.rec { it.copy(finishing = true, level = 0f) }
                    val turns = engine.finish()
                    if (!engine.failed) {
                        Store.saveTurns(this, id, turns)
                        Store.update(this, id) { it.copy(status = Status.DONE, live = true, speakers = emptyMap()) }
                    } else if (duration > 1.0) {
                        try {
                            TaskService.process(this, id, -1)
                        } catch (e: Exception) {
                            AppState.message.value = "Silakan tekan \"Proses jadi teks\" untuk rapat ini."
                        }
                    }
                }
                AppState.recording.value = RecState(active = false, meetingId = id)
                wakeLock?.let { if (it.isHeld) it.release() }
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.apply { name = "recorder"; start() }
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }
}
