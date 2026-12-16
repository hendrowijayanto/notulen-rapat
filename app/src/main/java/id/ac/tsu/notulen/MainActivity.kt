@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package id.ac.tsu.notulen

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val Primary = Color(0xFF0D47A1)
val SpeakerColors = listOf(
    Color(0xFF1E88E5), Color(0xFFE53935), Color(0xFF43A047), Color(0xFFFB8C00),
    Color(0xFF8E24AA), Color(0xFF00897B), Color(0xFF6D4C41), Color(0xFFD81B60),
    Color(0xFF3949AB), Color(0xFF7CB342),
)

fun speakerColor(i: Int) = SpeakerColors[i % SpeakerColors.size]
private val dateFmt = SimpleDateFormat("EEEE, d MMMM yyyy • HH:mm", Locale("id", "ID"))

sealed class Screen {
    object Home : Screen()
    object Settings : Screen()
    data class Detail(val id: String) : Screen()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Primary, secondary = Color(0xFFFFA000),
                    primaryContainer = Color(0xFFD6E4FF), background = Color(0xFFF7F9FC),
                )
            ) { App() }
        }
    }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val rec by AppState.recording.collectAsState()
    val msg by AppState.message.collectAsState()

    LaunchedEffect(msg) {
        msg?.let { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show(); AppState.message.value = null }
    }
    // when a recording finishes, open it
    var wasRecording by remember { mutableStateOf(rec.active) }
    LaunchedEffect(rec.active) {
        if (wasRecording && !rec.active && rec.meetingId != null) screen = Screen.Detail(rec.meetingId!!)
        wasRecording = rec.active
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (rec.active) {
            RecordingScreen(rec)
            return@Surface
        }
        when (val s = screen) {
            is Screen.Home -> HomeScreen(onOpen = { screen = Screen.Detail(it) }, onSettings = { screen = Screen.Settings })
            is Screen.Settings -> {
                BackHandler { screen = Screen.Home }
                SettingsScreen(onBack = { screen = Screen.Home })
            }
            is Screen.Detail -> {
                BackHandler { screen = Screen.Home }
                DetailScreen(s.id, onBack = { screen = Screen.Home }, onSettings = { screen = Screen.Settings })
            }
        }
    }
}

// ============================================================ Home

@Composable
fun HomeScreen(onOpen: (String) -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val version by AppState.version.collectAsState()
    val task by AppState.task.collectAsState()
    val meetings = remember(version) { Store.list(ctx) }
    var askTitle by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    if (showAbout) AboutDialog { showAbout = false }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.RECORD_AUDIO] == true) askTitle = true
        else AppState.message.value = "Izin mikrofon diperlukan untuk merekam rapat."
    }
    fun startFlow() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(ctx, it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) askTitle = true else permLauncher.launch(missing.toTypedArray())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("NORA", fontWeight = FontWeight.Bold)
                        Text("Notulen Rapat Otomatis", fontSize = 11.sp, color = Color.White.copy(alpha = 0.8f))
                    }
                },
                actions = {
                    IconButton(onClick = { showAbout = true }) { Icon(Icons.Filled.Info, "Tentang") }
                    IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Pengaturan") }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Primary, titleContentColor = Color.White, actionIconContentColor = Color.White
                )
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { startFlow() },
                icon = { Icon(Icons.Filled.Mic, null) },
                text = { Text("Mulai Rekam") },
                containerColor = Color(0xFFD32F2F), contentColor = Color.White,
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            task?.let { TaskBanner(it) }
            val settings = remember { Settings(ctx) }
            if (!ModelManager.allReady(ctx, settings.whisperModel) && task == null) {
                Card(
                    Modifier.fillMaxWidth().padding(12.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0))
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Model belum diunduh", fontWeight = FontWeight.Bold)
                        Text(
                            "Sekali saja diperlukan internet untuk mengunduh model suara. Setelah itu aplikasi bekerja offline.",
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { TaskService.download(ctx) }) { Text("Unduh sekarang") }
                    }
                }
            }
            if (meetings.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                        Icon(Icons.Filled.RecordVoiceOver, null, Modifier.size(72.dp), tint = Color.LightGray)
                        Text("Belum ada rekaman rapat", color = Color.Gray)
                        Text("Tekan \"Mulai Rekam\" saat rapat dimulai.", color = Color.Gray, fontSize = 13.sp)
                    }
                }
            } else {
                LazyColumn(contentPadding = PaddingValues(12.dp, 4.dp, 12.dp, 96.dp)) {
                    items(meetings, key = { it.id }) { m ->
                        Card(
                            Modifier.fillMaxWidth().padding(vertical = 5.dp).clickable { onOpen(m.id) },
                            colors = CardDefaults.cardColors(containerColor = Color.White),
                            elevation = CardDefaults.cardElevation(1.dp)
                        ) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFD6E4FF)),
                                    contentAlignment = Alignment.Center
                                ) { Icon(Icons.Filled.Groups, null, tint = Primary) }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(m.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(dateFmt.format(Date(m.createdAt)), fontSize = 12.sp, color = Color.Gray)
                                    Text("Durasi ${fmtTime(m.durationSec)}", fontSize = 12.sp, color = Color.Gray)
                                }
                                StatusChip(m.status)
                            }
                        }
                    }
                }
            }
        }
    }

    if (askTitle) {
        var title by remember { mutableStateOf("Rapat " + SimpleDateFormat("d MMM yyyy", Locale("id", "ID")).format(Date())) }
        AlertDialog(
            onDismissRequest = { askTitle = false },
            title = { Text("Judul rapat") },
            text = {
                Column {
                    OutlinedTextField(title, { title = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Letakkan HP di tengah meja agar semua suara terekam jelas. Mohon informasikan kepada peserta bahwa rapat direkam.",
                        fontSize = 12.sp, color = Color.Gray
                    )
                }
            },
            confirmButton = {
                Button(onClick = { askTitle = false; RecordService.start(ctx, title.ifBlank { "Rapat" }) }) { Text("Mulai") }
            },
            dismissButton = { TextButton(onClick = { askTitle = false }) { Text("Batal") } }
        )
    }
}

@Composable
fun StatusChip(status: String) {
    val (label, color) = when (status) {
        Status.DONE -> "Selesai" to Color(0xFF2E7D32)
        Status.PROCESSING -> "Diproses" to Color(0xFF1565C0)
        Status.RECORDING -> "Merekam" to Color(0xFFD32F2F)
        Status.ERROR -> "Gagal" to Color(0xFFC62828)
        else -> "Belum diproses" to Color(0xFFEF6C00)
    }
    Text(
        label, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
fun TaskBanner(t: TaskState) {
    val ctx = LocalContext.current
    Card(
        Modifier.fillMaxWidth().padding(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFE3F2FD))
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t.label, Modifier.weight(1f), fontSize = 13.sp)
                if (t.progress >= 0) Text("${(t.progress * 100).toInt()}%", fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(6.dp))
            if (t.progress >= 0) LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = { TaskService.cancel(ctx) }) { Text("Batalkan") }
        }
    }
}

// ============================================================ Recording

@Composable
fun RecordingScreen(rec: RecState) {
    val ctx = LocalContext.current
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(rec.liveTurns.size, rec.liveTurns.lastOrNull()?.text?.length) {
        if (rec.liveTurns.isNotEmpty()) listState.animateScrollToItem(rec.liveTurns.size - 1)
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        // ---- header: status, timer, level meter
        Column(
            Modifier.fillMaxWidth().background(Primary).padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                when {
                    rec.finishing -> "MENYELESAIKAN TRANSKRIPSI…"
                    rec.paused -> "DIJEDA"
                    else -> "● MEREKAM"
                },
                color = if (rec.paused || rec.finishing) Color.White else Color(0xFFFF8A80),
                fontWeight = FontWeight.Bold, letterSpacing = 2.sp, fontSize = 13.sp
            )
            Text(fmtTime(rec.elapsedMs / 1000.0), color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Light)
            val bars = 24
            Row(Modifier.height(34.dp), verticalAlignment = Alignment.CenterVertically) {
                repeat(bars) { i ->
                    val center = 1f - kotlin.math.abs(i - bars / 2f) / (bars / 2f)
                    val h = (4 + 30 * rec.level * (0.4f + 0.6f * center)).dp
                    Box(Modifier.padding(horizontal = 2.dp).width(5.dp).height(h).clip(RoundedCornerShape(3.dp))
                        .background(Color.White.copy(alpha = 0.8f)))
                }
            }
            val info = when {
                rec.liveNote != null -> rec.liveNote
                rec.live && rec.liveLagSec > 8 -> "Teks tertinggal ±${rec.liveLagSec.toInt()} detik dari suara"
                rec.live -> "Transkripsi langsung aktif"
                else -> null
            }
            if (info != null) Text(info, color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }

        // ---- live transcript
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (rec.liveTurns.isEmpty()) {
                Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.RecordVoiceOver, null, Modifier.size(56.dp), tint = Color.LightGray)
                    Text(
                        if (rec.live) "Teks akan muncul beberapa detik setelah pembicara selesai berbicara."
                        else "Perekaman tetap berjalan walau layar dimatikan.",
                        color = Color.Gray, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                }
            } else {
                LazyColumn(state = listState, contentPadding = PaddingValues(10.dp, 8.dp, 10.dp, 16.dp)) {
                    items(rec.liveTurns) { t ->
                        TurnRow(t, "Pembicara ${t.speaker + 1}", isPlaying = false, onPlay = null, onEdit = {}, onSpeaker = {})
                    }
                }
            }
        }

        // ---- controls
        if (rec.finishing) {
            Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(12.dp))
                Text("Menyelesaikan kalimat terakhir…")
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalIconButton(
                    onClick = { RecordService.send(ctx, if (rec.paused) RecordService.ACTION_RESUME else RecordService.ACTION_PAUSE) },
                    modifier = Modifier.size(60.dp)
                ) { Icon(if (rec.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause, "Jeda", Modifier.size(30.dp)) }
                FilledIconButton(
                    onClick = { RecordService.send(ctx, RecordService.ACTION_STOP) },
                    modifier = Modifier.size(76.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color(0xFFD32F2F))
                ) { Icon(Icons.Filled.Stop, "Berhenti", Modifier.size(40.dp), tint = Color.White) }
            }
        }
    }
}

// ============================================================ Detail

class Player {
    private var mp: MediaPlayer? = null
    var playingStart by mutableStateOf<Double?>(null)
        private set

    fun play(file: File, start: Double) {
        stop()
        mp = MediaPlayer().apply {
            setDataSource(file.absolutePath)
            prepare()
            seekTo((start * 1000).toInt())
            setOnCompletionListener { this@Player.stop() }
            start()
        }
        playingStart = start
    }

    fun positionSec(): Double = (mp?.currentPosition ?: 0) / 1000.0

    fun stop() {
        mp?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
        mp = null
        playingStart = null
    }
}

@Composable
fun DetailScreen(id: String, onBack: () -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val version by AppState.version.collectAsState()
    val task by AppState.task.collectAsState()
    val meeting = remember(version) { Store.load(ctx, id) }
    var turns by remember(version) { mutableStateOf(Store.loadTurns(ctx, id)) }
    val player = remember { Player() }
    DisposableEffect(Unit) { onDispose { player.stop() } }

    var menu by remember { mutableStateOf(false) }
    var askProcess by remember { mutableStateOf(false) }
    var renameSpeaker by remember { mutableStateOf<Int?>(null) }
    var editTurn by remember { mutableStateOf<Int?>(null) }
    var renameTitle by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    if (meeting == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val settings = remember { Settings(ctx) }

    // stop playback at end of the turn being played
    val playing = player.playingStart
    LaunchedEffect(playing) {
        if (playing != null) {
            val t = turns.firstOrNull { it.start == playing }
            while (player.playingStart == playing) {
                if (t != null && player.positionSec() >= t.end + 0.3) { player.stop(); break }
                delay(200)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(Modifier.clickable { renameTitle = true }) {
                        Text(meeting.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 18.sp)
                        Text("${fmtTime(meeting.durationSec)} • ketuk untuk ganti judul", fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.75f))
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali") } },
                actions = {
                    if (meeting.status == Status.DONE) {
                        IconButton(onClick = { shareText(ctx, meeting, turns) }) { Icon(Icons.Filled.Share, "Bagikan") }
                    }
                    IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Menu") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (meeting.status == Status.DONE) {
                            DropdownMenuItem(text = { Text("Salin teks") }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) },
                                onClick = {
                                    menu = false
                                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                                    cm.setPrimaryClip(ClipData.newPlainText("notulen", exportText(meeting, turns)))
                                    AppState.message.value = "Teks notulen disalin."
                                })
                            DropdownMenuItem(text = { Text("Bagikan rekaman audio") }, leadingIcon = { Icon(Icons.Filled.AudioFile, null) },
                                onClick = { menu = false; shareAudio(ctx, meeting) })
                        }
                        if (meeting.status != Status.PROCESSING) {
                            DropdownMenuItem(text = { Text("Proses ulang") }, leadingIcon = { Icon(Icons.Filled.Refresh, null) },
                                onClick = { menu = false; askProcess = true })
                        }
                        DropdownMenuItem(text = { Text("Hapus") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                            onClick = { menu = false; confirmDelete = true })
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Primary, titleContentColor = Color.White,
                    navigationIconContentColor = Color.White, actionIconContentColor = Color.White
                )
            )
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            task?.let { if (it.meetingId == id || it.kind == "download") TaskBanner(it) }

            when (meeting.status) {
                Status.RECORDED, Status.ERROR -> Card(
                    Modifier.fillMaxWidth().padding(12.dp),
                    colors = CardDefaults.cardColors(containerColor = Color.White)
                ) {
                    Column(Modifier.padding(16.dp)) {
                        if (meeting.status == Status.ERROR) {
                            Text("Proses sebelumnya gagal:", color = Color(0xFFC62828), fontWeight = FontWeight.Bold)
                            Text(meeting.error ?: "-", fontSize = 13.sp)
                            Spacer(Modifier.height(8.dp))
                        }
                        Text("Rekaman tersimpan. Ubah menjadi teks notulen dengan pemisahan pembicara.", fontSize = 14.sp)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { askProcess = true }, enabled = task == null) {
                            Icon(Icons.Filled.AutoAwesome, null); Spacer(Modifier.width(8.dp)); Text("Proses jadi teks")
                        }
                    }
                }
                Status.PROCESSING -> if (task == null) Text("Menunggu proses…", Modifier.padding(16.dp))
            }

            if (meeting.status == Status.DONE && meeting.live && task == null) {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Ini hasil transkripsi langsung. Untuk pemisahan pembicara yang lebih rapi, proses ulang rekamannya.",
                            fontSize = 12.sp, modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { askProcess = true }) { Text("Proses ulang") }
                    }
                }
            }
            if (meeting.status == Status.DONE) {
                val speakerIds = turns.map { it.speaker }.distinct().sorted()
                if (speakerIds.isNotEmpty()) {
                    Text("Peserta (ketuk untuk ganti nama):", fontSize = 12.sp, color = Color.Gray,
                        modifier = Modifier.padding(start = 14.dp, top = 8.dp))
                    FlowRow(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
                        speakerIds.forEach { s ->
                            AssistChip(
                                onClick = { renameSpeaker = s },
                                label = { Text(meeting.speakerName(s)) },
                                leadingIcon = { Avatar(s, 22) },
                                modifier = Modifier.padding(3.dp)
                            )
                        }
                    }
                    HorizontalDivider()
                }
                if (turns.isEmpty()) {
                    Text("Tidak ada ucapan yang terdeteksi.", Modifier.padding(16.dp), color = Color.Gray)
                }
                LazyColumn(contentPadding = PaddingValues(10.dp, 8.dp, 10.dp, 40.dp)) {
                    itemsIndexed(turns) { idx, t ->
                        TurnRow(
                            t, meeting.speakerName(t.speaker),
                            isPlaying = player.playingStart == t.start,
                            onPlay = {
                                if (player.playingStart == t.start) player.stop()
                                else try { player.play(Store.audio(ctx, id), t.start) } catch (e: Exception) {
                                    AppState.message.value = "Audio tidak bisa diputar."
                                }
                            },
                            onEdit = { editTurn = idx },
                            onSpeaker = { renameSpeaker = t.speaker },
                        )
                    }
                }
            }
        }
    }

    // ---------- dialogs
    if (askProcess) {
        var n by remember { mutableStateOf("") }
        val ready = ModelManager.allReady(ctx, settings.whisperModel)
        AlertDialog(
            onDismissRequest = { askProcess = false },
            title = { Text("Proses jadi teks") },
            text = {
                Column {
                    if (!ready) {
                        Text("Model belum diunduh. Unduh dulu di Pengaturan (perlu internet sekali saja).", color = Color(0xFFC62828))
                    } else {
                        Text("Jumlah pembicara (isi jika tahu, agar pemisahan lebih tepat):")
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            n, { v -> n = v.filter { it.isDigit() }.take(2) },
                            placeholder = { Text("Kosongkan = otomatis") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Model: Whisper ${settings.whisperModel}. Proses berjalan di HP tanpa internet dan bisa memakan waktu " +
                                "kira-kira sama dengan durasi rapat (tergantung HP). Boleh ditinggal; notifikasi akan muncul.",
                            fontSize = 12.sp, color = Color.Gray
                        )
                    }
                }
            },
            confirmButton = {
                if (ready) Button(onClick = {
                    askProcess = false; player.stop()
                    TaskService.process(ctx, id, n.toIntOrNull()?.takeIf { it > 0 } ?: -1)
                }) { Text("Mulai proses") }
                else Button(onClick = { askProcess = false; onSettings() }) { Text("Ke Pengaturan") }
            },
            dismissButton = { TextButton(onClick = { askProcess = false }) { Text("Batal") } }
        )
    }

    renameSpeaker?.let { s ->
        var name by remember(s) { mutableStateOf(meeting.speakerName(s)) }
        AlertDialog(
            onDismissRequest = { renameSpeaker = null },
            icon = { Avatar(s, 40) },
            title = { Text("Nama pembicara") },
            text = {
                Column {
                    OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Misal: Pak Dekan") })
                    Text("Memberi nama yang sama pada dua pembicara akan menggabungkannya.", fontSize = 12.sp, color = Color.Gray)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val clean = name.trim()
                    val existing = meeting.speakers.entries.firstOrNull { it.key != s && it.value.equals(clean, true) }?.key
                        ?: turns.map { it.speaker }.distinct().firstOrNull { it != s && meeting.speakerName(it).equals(clean, true) }
                    if (existing != null) {
                        val merged = turns.map { if (it.speaker == s) it.copy(speaker = existing) else it }
                        turns = merged; Store.saveTurns(ctx, id, merged)
                    } else {
                        Store.update(ctx, id) { m -> m.copy(speakers = m.speakers + (s to clean.ifBlank { "Pembicara ${s + 1}" })) }
                    }
                    renameSpeaker = null
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { renameSpeaker = null }) { Text("Batal") } }
        )
    }

    editTurn?.let { idx ->
        val t = turns.getOrNull(idx) ?: return@let
        var text by remember(idx) { mutableStateOf(t.text) }
        var spk by remember(idx) { mutableStateOf(t.speaker) }
        val speakerIds = turns.map { it.speaker }.distinct().sorted()
        AlertDialog(
            onDismissRequest = { editTurn = null },
            title = { Text("Ubah ucapan [${fmtTime(t.start)}]") },
            text = {
                Column {
                    Text("Pembicara:", fontSize = 12.sp, color = Color.Gray)
                    FlowRow {
                        speakerIds.forEach { s ->
                            FilterChip(selected = spk == s, onClick = { spk = s },
                                label = { Text(meeting.speakerName(s)) }, leadingIcon = { Avatar(s, 20) },
                                modifier = Modifier.padding(2.dp))
                        }
                        FilterChip(selected = spk !in speakerIds, onClick = { spk = (speakerIds.maxOrNull() ?: -1) + 1 },
                            label = { Text("+ Pembicara baru") }, modifier = Modifier.padding(2.dp))
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp))
                }
            },
            confirmButton = {
                Button(onClick = {
                    val updated = turns.toMutableList()
                    if (text.isBlank()) updated.removeAt(idx) else updated[idx] = t.copy(text = text.trim(), speaker = spk)
                    turns = updated; Store.saveTurns(ctx, id, updated); editTurn = null
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { editTurn = null }) { Text("Batal") } }
        )
    }

    if (renameTitle) {
        var title by remember { mutableStateOf(meeting.title) }
        AlertDialog(
            onDismissRequest = { renameTitle = false },
            title = { Text("Judul rapat") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = {
                Button(onClick = { Store.update(ctx, id) { it.copy(title = title.ifBlank { "Rapat" }) }; renameTitle = false }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { renameTitle = false }) { Text("Batal") } }
        )
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Hapus rapat ini?") },
            text = { Text("Rekaman audio dan teks notulen akan dihapus permanen dari HP ini.") },
            confirmButton = {
                Button(onClick = { player.stop(); confirmDelete = false; Store.delete(ctx, id); onBack() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828))) { Text("Hapus") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Batal") } }
        )
    }
}

@Composable
fun Avatar(speaker: Int, size: Int) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(speakerColor(speaker)),
        contentAlignment = Alignment.Center
    ) { Icon(Icons.Filled.Person, null, tint = Color.White, modifier = Modifier.size((size * 0.7f).dp)) }
}

@Composable
fun TurnRow(t: Turn, name: String, isPlaying: Boolean, onPlay: (() -> Unit)?, onEdit: () -> Unit, onSpeaker: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.clickable { onSpeaker() }) { Avatar(t.speaker, 40) }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, fontWeight = FontWeight.Bold, color = speakerColor(t.speaker), fontSize = 14.sp,
                    modifier = Modifier.clickable { onSpeaker() })
                Spacer(Modifier.width(8.dp))
                Text(fmtTime(t.start), fontSize = 11.sp, color = Color.Gray)
                Spacer(Modifier.weight(1f))
                if (onPlay != null) IconButton(onClick = onPlay, modifier = Modifier.size(30.dp)) {
                    Icon(if (isPlaying) Icons.Filled.StopCircle else Icons.Filled.PlayCircle, "Putar",
                        tint = speakerColor(t.speaker))
                }
            }
            Surface(
                shape = RoundedCornerShape(topStart = 2.dp, topEnd = 14.dp, bottomEnd = 14.dp, bottomStart = 14.dp),
                color = speakerColor(t.speaker).copy(alpha = 0.08f),
                modifier = Modifier.fillMaxWidth().clickable { onEdit() }
            ) {
                Text(t.text, Modifier.padding(12.dp), fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
    }
}

// ============================================================ Settings

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val st = remember { Settings(ctx) }
    val version by AppState.version.collectAsState()
    val task by AppState.task.collectAsState()
    var model by remember { mutableStateOf(st.whisperModel) }
    var lang by remember { mutableStateOf(st.language) }
    var live by remember { mutableStateOf(st.liveEnabled) }
    var mic by remember { mutableStateOf(st.micMode) }
    var boost by remember { mutableStateOf(st.boost) }
    var vadT by remember { mutableFloatStateOf(st.vadThreshold) }
    var threshold by remember { mutableFloatStateOf(st.threshold) }
    var threads by remember { mutableFloatStateOf(st.threads.toFloat()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Pengaturan") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali") } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Primary, titleContentColor = Color.White, navigationIconContentColor = Color.White
                )
            )
        }
    ) { pad ->
        LazyColumn(Modifier.padding(pad), contentPadding = PaddingValues(16.dp)) {
            item {
                task?.let { TaskBanner(it) }
                Text("Model pengenal ucapan", fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
            }
            items(ModelManager.whisperOptions) { o ->
                val ready = remember(version, o.key) { ModelManager.whisperReady(ctx, o.key) }
                Card(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { model = o.key; st.whisperModel = o.key },
                    colors = CardDefaults.cardColors(containerColor = if (model == o.key) Color(0xFFD6E4FF) else Color.White)
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = model == o.key, onClick = { model = o.key; st.whisperModel = o.key })
                        Column(Modifier.weight(1f)) {
                            Text(o.label, fontWeight = FontWeight.SemiBold)
                            Text(o.note, fontSize = 12.sp, color = Color.Gray)
                            Text(if (ready) "✓ Sudah diunduh" else "Belum diunduh", fontSize = 12.sp,
                                color = if (ready) Color(0xFF2E7D32) else Color(0xFFEF6C00))
                        }
                        if (ready && model != o.key) {
                            IconButton(onClick = { ModelManager.deleteWhisper(ctx, o.key); AppState.bump() }) {
                                Icon(Icons.Filled.Delete, "Hapus model")
                            }
                        }
                    }
                }
            }
            item {
                val ready = remember(version, model) { ModelManager.allReady(ctx, model) }
                Spacer(Modifier.height(6.dp))
                Button(onClick = { TaskService.download(ctx) }, enabled = !ready && task == null, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Download, null); Spacer(Modifier.width(8.dp))
                    Text(if (ready) "Model siap dipakai" else "Unduh model yang dipilih")
                }
                Text("Gunakan Wi-Fi. Setelah diunduh, aplikasi berjalan sepenuhnya offline.", fontSize = 12.sp, color = Color.Gray)

                Spacer(Modifier.height(20.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Transkripsi langsung saat merekam", fontWeight = FontWeight.Bold)
                        Text("Teks muncul selama rapat berlangsung. Paling lancar dengan model Tiny atau Base.",
                            fontSize = 12.sp, color = Color.Gray)
                    }
                    Switch(checked = live, onCheckedChange = { live = it; st.liveEnabled = it })
                }

                Spacer(Modifier.height(20.dp))
                Text("Mode mikrofon", fontWeight = FontWeight.Bold)
                listOf(
                    "rapat" to ("Ruang rapat (disarankan)" to "Penguat otomatis + peredam bising, untuk HP di tengah meja."),
                    "standar" to ("Standar" to "Mikrofon biasa. Coba jika mode ruang rapat terdengar terpotong."),
                    "mentah" to ("Tanpa olahan" to "Suara asli tanpa olahan, cocok untuk mikrofon eksternal (USB-C)."),
                ).forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth().clickable { mic = k; st.micMode = k }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = mic == k, onClick = { mic = k; st.micMode = k })
                        Column {
                            Text(v.first, fontSize = 14.sp)
                            Text(v.second, fontSize = 12.sp, color = Color.Gray)
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Perkuat suara pelan / jauh", fontWeight = FontWeight.Bold)
                        Text("Menaikkan volume ucapan yang lirih sebelum diubah menjadi teks.", fontSize = 12.sp, color = Color.Gray)
                    }
                    Switch(checked = boost, onCheckedChange = { boost = it; st.boost = it })
                }

                Spacer(Modifier.height(12.dp))
                Text("Kepekaan menangkap suara", fontWeight = FontWeight.Bold)
                Text("Geser ke kiri agar suara pelan/jauh tetap tertangkap. Geser ke kanan jika ruangan bising dan muncul teks aneh.",
                    fontSize = 12.sp, color = Color.Gray)
                Slider(value = vadT, onValueChange = { vadT = it }, valueRange = 0.2f..0.6f,
                    onValueChangeFinished = { st.vadThreshold = vadT })
                Row {
                    Text("Sangat peka", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.weight(1f))
                    Text("%.2f".format(vadT), fontSize = 11.sp)
                    Text("Hanya suara jelas", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End)
                }

                Spacer(Modifier.height(20.dp))
                Text("Bahasa rapat", fontWeight = FontWeight.Bold)
                Row {
                    listOf("id" to "Indonesia", "en" to "Inggris", "" to "Otomatis").forEach { (k, v) ->
                        FilterChip(selected = lang == k, onClick = { lang = k; st.language = k }, label = { Text(v) },
                            modifier = Modifier.padding(end = 6.dp))
                    }
                }

                Spacer(Modifier.height(20.dp))
                Text("Kepekaan pemisahan pembicara", fontWeight = FontWeight.Bold)
                Text(
                    "Geser ke kiri jika dua orang berbeda dianggap satu orang. Geser ke kanan jika satu orang terpecah jadi beberapa pembicara.",
                    fontSize = 12.sp, color = Color.Gray
                )
                Slider(value = threshold, onValueChange = { threshold = it }, valueRange = 0.3f..0.9f,
                    onValueChangeFinished = { st.threshold = threshold })
                Row {
                    Text("Lebih banyak pembicara", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.weight(1f))
                    Text("%.2f".format(threshold), fontSize = 11.sp)
                    Text("Lebih sedikit", fontSize = 11.sp, color = Color.Gray, modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End)
                }

                Spacer(Modifier.height(20.dp))
                Text("Jumlah thread CPU: ${threads.toInt()}", fontWeight = FontWeight.Bold)
                Slider(value = threads, onValueChange = { threads = it }, valueRange = 1f..8f, steps = 6,
                    onValueChangeFinished = { st.threads = threads.toInt() })
                Text("Lebih banyak = lebih cepat, tetapi HP lebih panas dan boros baterai.", fontSize = 12.sp, color = Color.Gray)

                Spacer(Modifier.height(24.dp))
                AboutCard()
            }
        }
    }
}

// ============================================================ Export

fun exportText(m: Meeting, turns: List<Turn>): String {
    val sb = StringBuilder()
    sb.appendLine("NOTULEN RAPAT")
    sb.appendLine("Judul   : ${m.title}")
    sb.appendLine("Waktu   : ${dateFmt.format(Date(m.createdAt))}")
    sb.appendLine("Durasi  : ${fmtTime(m.durationSec)}")
    val names = turns.map { m.speakerName(it.speaker) }.distinct()
    sb.appendLine("Peserta : ${names.joinToString(", ")}")
    sb.appendLine("=".repeat(40)).appendLine()
    turns.forEach { t ->
        sb.appendLine("[${fmtTime(t.start)}] ${m.speakerName(t.speaker)}:")
        sb.appendLine(t.text).appendLine()
    }
    sb.appendLine("-- Dibuat otomatis dengan NORA (Notulen Rapat Otomatis) karya Hendro Wijayanto; mohon diperiksa kembali.")
    return sb.toString()
}

private fun safeName(s: String) = s.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifBlank { "notulen" }.take(60)

fun shareText(ctx: Context, m: Meeting, turns: List<Turn>) {
    val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
    val f = File(dir, "Notulen ${safeName(m.title)}.txt")
    f.writeText(exportText(m, turns))
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val i = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, "Notulen: ${m.title}")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(i, "Bagikan notulen"))
}

fun shareAudio(ctx: Context, m: Meeting) {
    val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
    val f = File(dir, "Rekaman ${safeName(m.title)}.wav")
    Store.audio(ctx, m.id).copyTo(f, overwrite = true)
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val i = Intent(Intent.ACTION_SEND).setType("audio/wav")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(i, "Bagikan rekaman"))
}

// ============================================================ About

const val CREATOR = "Hendro Wijayanto"
const val INSTAGRAM = "hendro_wijayanto"

fun openInstagram(ctx: Context) {
    val app = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://instagram.com/_u/$INSTAGRAM"))
        .setPackage("com.instagram.android")
    try {
        ctx.startActivity(app)
    } catch (e: Exception) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.instagram.com/$INSTAGRAM/")))
    }
}

@Composable
fun AboutContent() {
    val ctx = LocalContext.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(Primary), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.RecordVoiceOver, null, tint = Color.White, modifier = Modifier.size(36.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text("NORA", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Primary)
        Text("Notulen Rapat Otomatis", fontSize = 13.sp, color = Color.Gray)
        Text("Versi ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Color.Gray)
        Spacer(Modifier.height(14.dp))
        Text("Dibuat oleh", fontSize = 12.sp, color = Color.Gray)
        Text(CREATOR, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        Spacer(Modifier.height(6.dp))
        OutlinedButton(onClick = { openInstagram(ctx) }) {
            Icon(Icons.Filled.PhotoCamera, null, tint = Color(0xFFC13584))
            Spacer(Modifier.width(8.dp))
            Text("@$INSTAGRAM", color = Color(0xFFC13584))
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Rekam rapat, ubah suara menjadi teks, dan pisahkan setiap pembicara secara otomatis. " +
                "Semua diproses offline di HP; rekaman tidak dikirim ke internet.",
            fontSize = 12.sp, color = Color.Gray, textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text("Mesin suara: sherpa-onnx (Whisper, pyannote, Silero VAD)", fontSize = 11.sp, color = Color.LightGray)
    }
}

@Composable
fun AboutDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { AboutContent() },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tutup") } }
    )
}

@Composable
fun AboutCard() {
    Text("Tentang aplikasi", fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color.White)) {
        Box(Modifier.padding(16.dp)) { AboutContent() }
    }
}
