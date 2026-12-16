package id.ac.tsu.notulen

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Foreground service for long jobs: model download and meeting transcription. One job at a time. */
class TaskService : Service() {

    companion object {
        private const val NOTIF_ID = 12
        private const val ACTION_DOWNLOAD = "download"
        private const val ACTION_PROCESS = "process"
        private const val ACTION_CANCEL = "cancel"

        @Volatile var busy = false
            private set

        fun download(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, TaskService::class.java).setAction(ACTION_DOWNLOAD))
        }

        fun process(ctx: Context, meetingId: String, numSpeakers: Int) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, TaskService::class.java).setAction(ACTION_PROCESS)
                    .putExtra("id", meetingId).putExtra("n", numSpeakers)
            )
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, TaskService::class.java).setAction(ACTION_CANCEL))
        }
    }

    @Volatile private var cancelled = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(title: String, text: String, p: Float) = NotificationCompat.Builder(this, CH_TASK)
        .setSmallIcon(R.drawable.ic_notif)
        .setContentTitle(title)
        .setContentText(text)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setProgress(100, (p * 100).toInt().coerceIn(0, 100), p < 0)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        )
        .addAction(
            0, "Batalkan",
            PendingIntent.getService(
                this, 2, Intent(this, TaskService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_CANCEL) { cancelled = true; return START_NOT_STICKY }

        ServiceCompat.startForeground(
            this, NOTIF_ID, notification("NORA", "Menyiapkan…", -1f),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        if (busy) {
            AppState.message.value = "Masih ada proses lain yang berjalan. Tunggu sampai selesai."
            return START_NOT_STICKY
        }
        busy = true; cancelled = false

        val meetingId = intent?.getStringExtra("id")
        val n = intent?.getIntExtra("n", -1) ?: -1
        Thread {
            val wl = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notulen:proses").apply { acquire(8 * 60 * 60 * 1000L) }
            try {
                when (action) {
                    ACTION_DOWNLOAD -> runDownload()
                    ACTION_PROCESS -> if (meetingId != null) runProcess(meetingId, n)
                }
            } finally {
                if (wl.isHeld) wl.release()
                busy = false
                AppState.task.value = null
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.apply { name = "task"; start() }
        return START_NOT_STICKY
    }

    private var lastNotif = 0L
    private fun report(kind: String, id: String?, title: String, label: String, p: Float) {
        AppState.task.value = TaskState(kind, id, label, p)
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotif > 1500) {
            lastNotif = now
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, notification(title, label + if (p >= 0) " • ${(p * 100).toInt()}%" else "", p))
        }
    }

    private fun runDownload() {
        val key = Settings(this).whisperModel
        try {
            ModelManager.downloadAll(this, key, { label, p -> report("download", null, "NORA • Mengunduh model", label, p) }) { cancelled }
            AppState.message.value = "Model siap. Aplikasi sekarang bisa bekerja tanpa internet."
        } catch (e: InterruptedException) {
            AppState.message.value = "Unduhan dibatalkan."
        } catch (e: Throwable) {
            AppState.message.value = "Unduhan gagal: ${e.message}"
        }
        AppState.bump()
    }

    private fun runProcess(id: String, n: Int) {
        val audio = Store.audio(this, id)
        Store.update(this, id) { it.copy(status = Status.PROCESSING, error = null) }
        val t0 = SystemClock.elapsedRealtime()
        try {
            val turns = Transcriber(this, n, { label, p -> report("process", id, "NORA • Memproses notulen", label, p) }) { cancelled }
                .run(audio)
            Store.saveTurns(this, id, turns)
            Store.update(this, id) { it.copy(status = Status.DONE, error = null, speakers = emptyMap()) }
            val mins = (SystemClock.elapsedRealtime() - t0) / 60000.0
            AppState.message.value = "Transkripsi selesai (%.1f menit).".format(mins)
        } catch (e: InterruptedException) {
            Store.update(this, id) { it.copy(status = Status.RECORDED, error = null) }
            AppState.message.value = "Proses dibatalkan."
        } catch (e: Throwable) {
            Store.update(this, id) { it.copy(status = Status.ERROR, error = e.message ?: e.toString()) }
            AppState.message.value = "Proses gagal: ${e.message}"
        }
    }
}
