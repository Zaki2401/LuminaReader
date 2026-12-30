package com.aibookreader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import androidx.media.session.MediaButtonReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

data class ReaderUiState(
    val book: ParsedBook? = null,
    val chapterIndex: Int = 0,
    val chunkIndex: Int = 0,
    val isPlaying: Boolean = false,
    val isSynthesizing: Boolean = false,
    val engineMode: EngineMode = EngineMode.INSTANT_SYSTEM,
    val accentPreference: AccentPreference = AccentPreference.INDIAN,
    val currentProfile: VoiceProfile = BookAudioEngine.profileForGenre("General Fiction"),
    val manualKokoroSid: Int? = null,
    val manualSystemVoiceId: String? = null,
    val manualQwenSpeaker: String? = null,
    val qwenServerUrl: String = "",
    val activePackId: String = BookAudioEngine.voicePacks.first().id,
    val speed: Float = 1.0f,
    val statusText: String = "Ready",
    val activeVoiceLabel: String = "Auto",
    val systemVoices: List<SystemVoiceOption> = emptyList(),
    val systemTtsReady: Boolean = false,
    val chapterElapsedMs: Long = 0L,
    val chapterTotalMs: Long = 0L,
    val isDownloadingChapter: Boolean = false,
    val downloadedLinesInChapter: Int = 0
)

/**
 * Computes chapter-wide elapsed & total duration in milliseconds for music/audiobook-style
 * time progress bars (MM:SS / MM:SS). Uses real measured MediaPlayer durations whenever
 * available and word-rate estimates for chunks not yet synthesized.
 */
object ChapterTimeEstimator {
    private const val BASE_WORDS_PER_SECOND = 2.52 // ~151 WPM natural audiobook narration
    private const val CHUNK_GAP_MS = 280L
    private const val MIN_CHUNK_MS = 900L

    private val measuredDurations = HashMap<String, Long>()

    fun recordMeasuredDuration(bookId: String, chapterIndex: Int, chunkIndex: Int, packId: String, durationMs: Long) {
        if (durationMs <= 200L) return
        measuredDurations["$bookId|$packId|$chapterIndex|$chunkIndex"] = durationMs
    }

    fun clearMeasured() {
        measuredDurations.clear()
    }

    fun estimateChunkDurationMs(text: String, effectiveRate: Float): Long {
        val safeRate = effectiveRate.coerceIn(0.55f, 2.2f)
        val words = text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }.coerceAtLeast(1)
        val spokenMs = ((words / (BASE_WORDS_PER_SECOND * safeRate)) * 1000.0).toLong()
        return (spokenMs + CHUNK_GAP_MS).coerceAtLeast(MIN_CHUNK_MS)
    }

    fun chapterChunkDurationsMs(s: ReaderUiState): LongArray {
        val book = s.book ?: return LongArray(0)
        val chapter = book.chapters.getOrNull(s.chapterIndex) ?: return LongArray(0)
        val effectiveRate = (s.currentProfile.pace * s.speed).coerceIn(0.55f, 2.2f)
        val useMeasured = s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER
        val packId = if (s.engineMode == EngineMode.QWEN_SERVER) {
            "qwen_${s.manualQwenSpeaker ?: BookAudioEngine.qwenSpeakerForGenre(s.currentProfile)}"
        } else {
            s.activePackId
        }
        val speedFactor = s.speed.coerceIn(0.55f, 2.2f)

        return LongArray(chapter.chunks.size) { idx ->
            val measuredRaw = if (useMeasured) {
                measuredDurations["${book.id}|$packId|${s.chapterIndex}|$idx"]
            } else null
            if (measuredRaw != null && measuredRaw > 200L) {
                (measuredRaw / speedFactor).toLong().coerceAtLeast(400L)
            } else {
                estimateChunkDurationMs(chapter.chunks[idx], effectiveRate)
            }
        }
    }

    fun chapterTotalMs(s: ReaderUiState): Long = chapterChunkDurationsMs(s).sum()

    fun chapterOffsetBeforeChunk(s: ReaderUiState, chunkIndex: Int): Long {
        val durations = chapterChunkDurationsMs(s)
        var sum = 0L
        val end = chunkIndex.coerceIn(0, durations.size)
        for (i in 0 until end) sum += durations[i]
        return sum
    }

    fun chapterPositionToChunk(s: ReaderUiState, targetChapterMs: Long): Pair<Int, Long> {
        val durations = chapterChunkDurationsMs(s)
        if (durations.isEmpty()) return 0 to 0L
        val clamped = targetChapterMs.coerceIn(0L, durations.sum())
        var running = 0L
        for (i in durations.indices) {
            val len = durations[i]
            if (clamped < running + len || i == durations.lastIndex) {
                return i to (clamped - running).coerceIn(0L, len)
            }
            running += len
        }
        return durations.lastIndex to 0L
    }

    fun formatMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}

/**
 * Shared in-process state & command bridge between MainActivity and BookPlaybackService.
 * Keeps UI, notification shade, and lock-screen controls 100% synchronized.
 */
object PlaybackController {
    const val PREFS_NAME = "lumina_offline"

    const val ACTION_PLAY_PAUSE = "com.aibookreader.action.PLAY_PAUSE"
    const val ACTION_PLAY = "com.aibookreader.action.PLAY"
    const val ACTION_PAUSE = "com.aibookreader.action.PAUSE"
    const val ACTION_NEXT = "com.aibookreader.action.NEXT"
    const val ACTION_PREV = "com.aibookreader.action.PREV"
    const val ACTION_STOP = "com.aibookreader.action.STOP"
    const val ACTION_RELOAD_VOICE = "com.aibookreader.action.RELOAD_VOICE"
    const val ACTION_SYNC_STATE = "com.aibookreader.action.SYNC_STATE"
    const val ACTION_WARMUP = "com.aibookreader.action.WARMUP"
    const val ACTION_SPEED_CHANGED = "com.aibookreader.action.SPEED_CHANGED"
    const val ACTION_SEEK_CHUNK = "com.aibookreader.action.SEEK_CHUNK"
    const val ACTION_SEEK_CHAPTER_MS = "com.aibookreader.action.SEEK_CHAPTER_MS"
    const val ACTION_JUMP_CHAPTER = "com.aibookreader.action.JUMP_CHAPTER"
    const val ACTION_DOWNLOAD_CHAPTER = "com.aibookreader.action.DOWNLOAD_CHAPTER"
    const val ACTION_CANCEL_DOWNLOAD = "com.aibookreader.action.CANCEL_DOWNLOAD"
    const val ACTION_PREVIEW_VOICE = "com.aibookreader.action.PREVIEW_VOICE"

    const val EXTRA_CHUNK_INDEX = "extra_chunk_index"
    const val EXTRA_CHAPTER_POS_MS = "extra_chapter_pos_ms"
    const val EXTRA_CHAPTER_INDEX = "extra_chapter_index"
    const val EXTRA_PREVIEW_KOKORO_SID = "extra_preview_kokoro_sid"
    const val EXTRA_PREVIEW_SYSTEM_ID = "extra_preview_system_id"

    private val _state = MutableStateFlow(ReaderUiState())
    val state: StateFlow<ReaderUiState> = _state.asStateFlow()

    @Volatile
    var currentBookRef: ParsedBook? = null
        private set

    fun updateState(transform: (ReaderUiState) -> ReaderUiState) {
        _state.update(transform)
    }

    fun setBook(context: Context, book: ParsedBook) {
        currentBookRef = book
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedGenre = prefs.getString("book_${book.id}_genre", null)
        val savedKokoroSid = prefs.getInt("book_${book.id}_sid", -1)
        val savedSysVoice = prefs.getString("book_${book.id}_sys_voice", null)
        val savedQwenSpeaker = prefs.getString("book_${book.id}_qwen_speaker", null)
        val ch = prefs.getInt("book_${book.id}_chapter", 0).coerceIn(0, book.chapters.lastIndex)
        val ck = prefs.getInt("book_${book.id}_chunk", 0).coerceIn(0, book.chapters[ch].chunks.lastIndex)
        val profile = if (!savedGenre.isNullOrBlank()) {
            BookAudioEngine.profileForGenre(savedGenre)
        } else {
            BookAudioEngine.detectGenreOffline(book)
        }

        _state.update { s ->
            val updated = s.copy(
                book = book,
                chapterIndex = ch,
                chunkIndex = ck,
                currentProfile = profile,
                manualKokoroSid = if (savedKokoroSid >= 0) savedKokoroSid else null,
                manualSystemVoiceId = savedSysVoice?.takeIf { it.isNotBlank() },
                manualQwenSpeaker = savedQwenSpeaker?.takeIf { it.isNotBlank() },
                statusText = if (!savedGenre.isNullOrBlank()) {
                    "Resumed '${book.title}' (${book.totalChunks} lines)."
                } else {
                    "Detected genre: ${profile.genre} (offline)!"
                }
            )
            updated.copy(
                activeVoiceLabel = resolveVoiceLabel(context, updated),
                downloadedLinesInChapter = countDownloadedForCurrentChapter(context, updated)
            )
        }
        saveBookProgress(context)
        sendAction(context, ACTION_SYNC_STATE)
    }

    fun loadPrefsIntoState(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val installedBest = BookAudioEngine.bestInstalledPackId(
            context,
            prefs.getString("active_pack_id", null)
        )
        val defaultEngine = if (installedBest != null) EngineMode.KOKORO else EngineMode.INSTANT_SYSTEM
        val engineMode = EngineMode.fromId(prefs.getString("engine_mode", defaultEngine.id))
        val accent = AccentPreference.fromId(prefs.getString("accent_pref", AccentPreference.INDIAN.id))
        val speed = prefs.getFloat("speed", 1.0f).coerceIn(0.6f, 2.0f)
        val qwenUrl = prefs.getString("qwen_server_url", "").orEmpty()
        val packId = installedBest ?: prefs.getString("active_pack_id", BookAudioEngine.voicePacks.first().id)
            ?: BookAudioEngine.voicePacks.first().id

        _state.update { s ->
            val updated = s.copy(
                engineMode = engineMode,
                accentPreference = accent,
                speed = speed,
                qwenServerUrl = qwenUrl,
                activePackId = packId
            )
            updated.copy(
                activeVoiceLabel = resolveVoiceLabel(context, updated),
                downloadedLinesInChapter = countDownloadedForCurrentChapter(context, updated)
            )
        }
    }

    fun saveBookProgress(context: Context) {
        val s = _state.value
        val book = s.book ?: return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("book_${book.id}_chapter", s.chapterIndex)
            .putInt("book_${book.id}_chunk", s.chunkIndex)
            .putString("book_${book.id}_genre", s.currentProfile.genre)
            .putInt("book_${book.id}_sid", s.manualKokoroSid ?: -1)
            .putString("book_${book.id}_sys_voice", s.manualSystemVoiceId ?: "")
            .putString("book_${book.id}_qwen_speaker", s.manualQwenSpeaker ?: "")
            .apply()
    }

    fun resolvedQwenSpeaker(s: ReaderUiState): String =
        s.manualQwenSpeaker?.takeIf { it.isNotBlank() } ?: BookAudioEngine.qwenSpeakerForGenre(s.currentProfile)

    fun countDownloadedForCurrentChapter(context: Context, s: ReaderUiState): Int {
        val book = s.book ?: return 0
        val ch = book.chapters.getOrNull(s.chapterIndex) ?: return 0
        return when (s.engineMode) {
            EngineMode.QWEN_SERVER -> {
                val spk = resolvedQwenSpeaker(s)
                BookAudioEngine.countQwenDownloadedChunks(context, book.id, s.chapterIndex, ch.chunks.size, spk)
            }
            EngineMode.KOKORO -> {
                val pack = BookAudioEngine.voicePackById(s.activePackId)
                val sid = BookAudioEngine.resolveKokoroSpeakerId(pack, s.currentProfile, s.accentPreference, s.manualKokoroSid)
                ch.chunks.count { BookAudioEngine.isCachedChunk(context, it, s.currentProfile, pack.id, sid) }
            }
            EngineMode.INSTANT_SYSTEM -> ch.chunks.size
        }
    }

    fun refreshDownloadCount(context: Context) {
        _state.update { s ->
            s.copy(downloadedLinesInChapter = countDownloadedForCurrentChapter(context, s))
        }
    }

    fun setQwenServerUrl(context: Context, url: String) {
        val clean = BookAudioEngine.normalizeServerUrl(url)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("qwen_server_url", clean)
            .apply()
        _state.update { s ->
            s.copy(qwenServerUrl = clean)
        }
    }

    fun setManualQwenSpeaker(context: Context, speakerId: String) {
        val opt = BookAudioEngine.qwenVoiceOption(speakerId)
        _state.update { s ->
            val updated = s.copy(
                engineMode = EngineMode.QWEN_SERVER,
                manualQwenSpeaker = opt.speakerId,
                activeVoiceLabel = opt.shortLabel,
                statusText = "Selected: ${opt.shortLabel}"
            )
            updated.copy(downloadedLinesInChapter = countDownloadedForCurrentChapter(context, updated))
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("engine_mode", EngineMode.QWEN_SERVER.id)
            .apply()
        saveBookProgress(context)
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun resolveVoiceLabel(context: Context, s: ReaderUiState): String {
        return when (s.engineMode) {
            EngineMode.KOKORO -> {
                val pack = BookAudioEngine.voicePackById(s.activePackId)
                val sid = BookAudioEngine.resolveKokoroSpeakerId(pack, s.currentProfile, s.accentPreference, s.manualKokoroSid)
                BookAudioEngine.voiceLabelFor(pack, sid)
            }
            EngineMode.QWEN_SERVER -> {
                BookAudioEngine.qwenVoiceOption(resolvedQwenSpeaker(s)).shortLabel
            }
            EngineMode.INSTANT_SYSTEM -> {
                val picked = BookAudioEngine.pickSystemVoiceForProfile(
                    s.systemVoices,
                    s.currentProfile,
                    s.accentPreference,
                    s.manualSystemVoiceId
                )
                if (picked != null) {
                    picked.shortLabel
                } else {
                    val eff = if (s.accentPreference == AccentPreference.AUTO) s.currentProfile.defaultAccent else s.accentPreference
                    "${eff.label} English (System)"
                }
            }
        }
    }

    fun setEngineMode(context: Context, mode: EngineMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("engine_mode", mode.id)
            .apply()
        _state.update { s ->
            val updated = s.copy(
                engineMode = mode,
                statusText = "Switched to ${mode.label}"
            )
            updated.copy(
                activeVoiceLabel = resolveVoiceLabel(context, updated),
                downloadedLinesInChapter = countDownloadedForCurrentChapter(context, updated)
            )
        }
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun setAccentPreference(context: Context, accent: AccentPreference) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("accent_pref", accent.id)
            .apply()
        _state.update { s ->
            val updated = s.copy(
                accentPreference = accent,
                manualKokoroSid = null,
                manualSystemVoiceId = null,
                statusText = "Accent: ${accent.label}"
            )
            updated.copy(activeVoiceLabel = resolveVoiceLabel(context, updated))
        }
        saveBookProgress(context)
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun setGenre(context: Context, profile: VoiceProfile) {
        _state.update { s ->
            val updated = s.copy(
                currentProfile = profile,
                manualKokoroSid = null,
                manualSystemVoiceId = null,
                manualQwenSpeaker = null,
                statusText = "Genre: ${profile.genre}"
            )
            updated.copy(
                activeVoiceLabel = resolveVoiceLabel(context, updated),
                downloadedLinesInChapter = countDownloadedForCurrentChapter(context, updated)
            )
        }
        saveBookProgress(context)
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun setManualKokoroVoice(context: Context, sid: Int) {
        _state.update { s ->
            val pack = BookAudioEngine.voicePackById(s.activePackId)
            val label = BookAudioEngine.voiceLabelFor(pack, sid)
            s.copy(
                engineMode = EngineMode.KOKORO,
                manualKokoroSid = sid,
                activeVoiceLabel = label,
                statusText = "Selected: $label"
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("engine_mode", EngineMode.KOKORO.id)
            .apply()
        saveBookProgress(context)
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun setManualSystemVoice(context: Context, voiceOption: SystemVoiceOption) {
        _state.update { s ->
            s.copy(
                engineMode = EngineMode.INSTANT_SYSTEM,
                manualSystemVoiceId = voiceOption.voiceId,
                activeVoiceLabel = voiceOption.shortLabel,
                statusText = "Selected: ${voiceOption.shortLabel}"
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("engine_mode", EngineMode.INSTANT_SYSTEM.id)
            .apply()
        saveBookProgress(context)
        sendAction(context, ACTION_RELOAD_VOICE)
    }

    fun setActivePack(context: Context, packId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("active_pack_id", packId)
            .putString("engine_mode", EngineMode.KOKORO.id)
            .apply()
        _state.update { s ->
            val updated = s.copy(
                activePackId = packId,
                engineMode = EngineMode.KOKORO,
                manualKokoroSid = null,
                statusText = "Voice pack ready: ${BookAudioEngine.voicePackById(packId).name}"
            )
            updated.copy(activeVoiceLabel = resolveVoiceLabel(context, updated))
        }
        saveBookProgress(context)
        sendAction(context, ACTION_WARMUP)
    }

    fun setSpeed(context: Context, speed: Float) {
        val clamped = speed.coerceIn(0.6f, 2.0f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat("speed", clamped)
            .apply()
        _state.update { it.copy(speed = clamped) }
        sendAction(context, ACTION_SPEED_CHANGED)
    }

    fun seekToChunk(context: Context, chunkIndex: Int) {
        val intent = Intent(context, BookPlaybackService::class.java).apply {
            action = ACTION_SEEK_CHUNK
            putExtra(EXTRA_CHUNK_INDEX, chunkIndex)
        }
        startServiceSafe(context, intent, foreground = false)
    }

    fun seekToChapterMs(context: Context, positionMs: Long) {
        val intent = Intent(context, BookPlaybackService::class.java).apply {
            action = ACTION_SEEK_CHAPTER_MS
            putExtra(EXTRA_CHAPTER_POS_MS, positionMs.coerceAtLeast(0L))
        }
        startServiceSafe(context, intent, foreground = false)
    }

    fun jumpToChapter(context: Context, chapterIndex: Int) {
        val intent = Intent(context, BookPlaybackService::class.java).apply {
            action = ACTION_JUMP_CHAPTER
            putExtra(EXTRA_CHAPTER_INDEX, chapterIndex)
        }
        startServiceSafe(context, intent, foreground = false)
    }

    fun sendAction(context: Context, action: String) {
        val intent = Intent(context, BookPlaybackService::class.java).apply {
            this.action = action
        }
        val startingPlay = action == ACTION_PLAY || (action == ACTION_PLAY_PAUSE && !_state.value.isPlaying)
        startServiceSafe(context, intent, foreground = startingPlay)
    }

    private fun startServiceSafe(context: Context, intent: Intent, foreground: Boolean) {
        try {
            if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && _state.value.book != null) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Exception) {
            try {
                context.startService(intent)
            } catch (_: Exception) {}
        }
    }
}

class BookPlaybackService : Service() {

    companion object {
        private const val CHANNEL_ID = "lumina_playback_channel"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "LuminaReader:PlaybackWakeLock"
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var prefs: SharedPreferences
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var mediaSession: MediaSessionCompat
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null
    private var noisyReceiverRegistered = false

    // Kokoro audio playback (primary + pre-prepared next for smooth gapless handoff)
    private var currentPlayer: MediaPlayer? = null
    private var preparedNextPlayer: MediaPlayer? = null
    private var preparedNextKey: String? = null
    private var isPausedMidChunk = false
    private var activePlaybackJob: Job? = null
    private var prefetchJob: Job? = null
    private var warmupJob: Job? = null
    private var downloadChapterJob: Job? = null
    private var progressTickerJob: Job? = null
    private var playbackGeneration = 0L
    private var systemChunkStartRealtimeMs = 0L
    private var lastMetadataDurationMs = -1L

    // Built-in Android TextToSpeech (0 ms lag, crystal-clear Indian & American English)
    private var systemTts: TextToSpeech? = null
    private var rawSystemVoices: Map<String, Voice> = emptyMap()
    private var systemTtsInitialized = false
    private var pendingSystemSpeakAfterInit = false
    private var activeUtteranceId: String? = null

    private var resumeAfterFocusGain = false
    private var isForegroundActive = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (PlaybackController.state.value.isPlaying) {
                    pausePlayback("Paused (headphones disconnected)")
                }
            }
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeAfterFocusGain = false
                if (PlaybackController.state.value.isPlaying) {
                    pausePlayback("Paused")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (PlaybackController.state.value.isPlaying) {
                    resumeAfterFocusGain = true
                    pausePlayback("Paused (interrupted)")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                try { currentPlayer?.setVolume(0.25f, 0.25f) } catch (_: Exception) {}
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                try { currentPlayer?.setVolume(1.0f, 1.0f) } catch (_: Exception) {}
                if (resumeAfterFocusGain) {
                    resumeAfterFocusGain = false
                    resumeOrStartPlayback()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PlaybackController.PREFS_NAME, Context.MODE_PRIVATE)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }

        createNotificationChannel()
        setupMediaSession()
        initSystemTts()
        PlaybackController.loadPrefsIntoState(this)

        // Pre-warm Kokoro engine silently in background if already installed & selected
        val s = PlaybackController.state.value
        if (s.engineMode == EngineMode.KOKORO && BookAudioEngine.isPackInstalled(this, s.activePackId)) {
            triggerWarmup(s.activePackId)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            MediaButtonReceiver.handleIntent(mediaSession, intent)
        }

        when (intent?.action) {
            PlaybackController.ACTION_PLAY_PAUSE -> togglePlayPause()
            PlaybackController.ACTION_PLAY -> resumeOrStartPlayback()
            PlaybackController.ACTION_PAUSE -> pausePlayback("Paused")
            PlaybackController.ACTION_NEXT -> moveChunk(1)
            PlaybackController.ACTION_PREV -> moveChunk(-1)
            PlaybackController.ACTION_STOP -> stopCompletely()
            PlaybackController.ACTION_RELOAD_VOICE -> handleVoiceChanged()
            PlaybackController.ACTION_SPEED_CHANGED -> handleSpeedChanged()
            PlaybackController.ACTION_SYNC_STATE -> {
                updateMediaSessionAndNotification()
            }
            PlaybackController.ACTION_WARMUP -> {
                val packId = PlaybackController.state.value.activePackId
                triggerWarmup(packId)
                handleVoiceChanged()
            }
            PlaybackController.ACTION_SEEK_CHUNK -> {
                val idx = intent.getIntExtra(PlaybackController.EXTRA_CHUNK_INDEX, 0)
                seekToChunkInternal(idx)
            }
            PlaybackController.ACTION_SEEK_CHAPTER_MS -> {
                val posMs = intent.getLongExtra(PlaybackController.EXTRA_CHAPTER_POS_MS, 0L)
                seekToChapterMsInternal(posMs)
            }
            PlaybackController.ACTION_JUMP_CHAPTER -> {
                val ch = intent.getIntExtra(PlaybackController.EXTRA_CHAPTER_INDEX, 0)
                jumpToChapterInternal(ch)
            }
            PlaybackController.ACTION_DOWNLOAD_CHAPTER -> {
                startDownloadCurrentChapter()
            }
            PlaybackController.ACTION_CANCEL_DOWNLOAD -> {
                downloadChapterJob?.cancel()
                PlaybackController.updateState {
                    it.copy(isDownloadingChapter = false, statusText = "Chapter download cancelled")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterNoisyReceiver()
        releaseAudioFocus()
        releaseWakeLock()
        cancelJobs()
        releasePlayers()
        try {
            systemTts?.stop()
            systemTts?.shutdown()
        } catch (_: Exception) {}
        systemTts = null
        try {
            mediaSession.isActive = false
            mediaSession.release()
        } catch (_: Exception) {}
        serviceScope.cancel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audiobook Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Lock-screen and notification playback controls for Lumina Reader"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun setupMediaSession() {
        val sessionIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionPending = PendingIntent.getActivity(
            this,
            0,
            sessionIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSessionCompat(this, "LuminaReaderSession").apply {
            setSessionActivity(sessionPending)
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    resumeOrStartPlayback()
                }

                override fun onPause() {
                    pausePlayback("Paused")
                }

                override fun onSkipToNext() {
                    moveChunk(1)
                }

                override fun onSkipToPrevious() {
                    moveChunk(-1)
                }

                override fun onStop() {
                    stopCompletely()
                }

                override fun onSeekTo(pos: Long) {
                    seekToChapterMsInternal(pos)
                }
            })
            isActive = true
        }
    }

    private fun initSystemTts() {
        try {
            systemTts = TextToSpeech(applicationContext) { status ->
                serviceScope.launch(Dispatchers.Main) {
                    if (status == TextToSpeech.SUCCESS) {
                        systemTtsInitialized = true
                        val voices = try {
                            systemTts?.voices.orEmpty()
                        } catch (_: Exception) {
                            emptySet()
                        }
                        rawSystemVoices = voices.associateBy { it.name }
                        val options = BookAudioEngine.buildSystemVoiceOptions(voices)
                        PlaybackController.updateState { s ->
                            val updated = s.copy(
                                systemVoices = options,
                                systemTtsReady = true
                            )
                            updated.copy(activeVoiceLabel = PlaybackController.resolveVoiceLabel(this@BookPlaybackService, updated))
                        }

                        systemTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                serviceScope.launch(Dispatchers.Main) {
                                    if (utteranceId != activeUtteranceId) return@launch
                                    systemChunkStartRealtimeMs = SystemClock.elapsedRealtime()
                                    val s = PlaybackController.state.value
                                    PlaybackController.updateState {
                                        it.copy(
                                            isSynthesizing = false,
                                            statusText = "Playing · ${s.activeVoiceLabel}"
                                        )
                                    }
                                    startProgressTicker()
                                    refreshChapterTimeState(pushSession = true)
                                    updateMediaSessionAndNotification()
                                }
                            }

                            override fun onDone(utteranceId: String?) {
                                serviceScope.launch(Dispatchers.Main) {
                                    if (utteranceId != activeUtteranceId) return@launch
                                    if (!PlaybackController.state.value.isPlaying) return@launch
                                    onChunkFinished()
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                serviceScope.launch(Dispatchers.Main) {
                                    if (utteranceId != activeUtteranceId) return@launch
                                    pausePlayback("Voice playback interrupted")
                                }
                            }

                            override fun onError(utteranceId: String?, errorCode: Int) {
                                serviceScope.launch(Dispatchers.Main) {
                                    if (utteranceId != activeUtteranceId) return@launch
                                    pausePlayback("System voice error ($errorCode)")
                                }
                            }
                        })

                        if (pendingSystemSpeakAfterInit && PlaybackController.state.value.isPlaying) {
                            pendingSystemSpeakAfterInit = false
                            playCurrentChunk()
                        }
                    } else {
                        systemTtsInitialized = false
                        PlaybackController.updateState {
                            it.copy(
                                systemTtsReady = false,
                                statusText = "Phone TTS unavailable — download a Kokoro voice pack."
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {
            systemTtsInitialized = false
        }
    }

    private fun togglePlayPause() {
        if (PlaybackController.state.value.isPlaying) {
            pausePlayback("Paused")
        } else {
            resumeOrStartPlayback()
        }
    }

    private fun resumeOrStartPlayback() {
        val s = PlaybackController.state.value
        val book = s.book
        if (book == null) {
            if (!isForegroundActive) stopSelf()
            return
        }

        // Promote to foreground immediately so Android 8+ never throws a foreground timeout
        promoteToForeground()

        if (s.engineMode == EngineMode.KOKORO && !BookAudioEngine.isPackInstalled(this, s.activePackId)) {
            val fallback = BookAudioEngine.bestInstalledPackId(this, null)
            if (fallback != null) {
                PlaybackController.setActivePack(this, fallback)
            } else {
                PlaybackController.updateState {
                    it.copy(
                        isPlaying = false,
                        isSynthesizing = false,
                        statusText = "No Kokoro pack installed — switch to Instant Clear or download a pack."
                    )
                }
                updateMediaSessionAndNotification()
                return
            }
        }

        if (!requestAudioFocus()) {
            PlaybackController.updateState {
                it.copy(statusText = "Could not acquire audio focus")
            }
            updateMediaSessionAndNotification()
            return
        }

        registerNoisyReceiver()
        acquireWakeLock()

        // Resume paused file-based audio (Kokoro or Qwen3) mid-sentence instantly
        if ((s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER) && isPausedMidChunk && currentPlayer != null) {
            try {
                currentPlayer?.start()
                applyPlaybackSpeed(currentPlayer, s.speed, onlyIfPlaying = true)
                isPausedMidChunk = false
                PlaybackController.updateState {
                    it.copy(
                        isPlaying = true,
                        isSynthesizing = false,
                        statusText = "Playing offline · ${it.activeVoiceLabel}"
                    )
                }
                startProgressTicker()
                updateMediaSessionAndNotification()
                ensurePrefetchRunning(s.chapterIndex, s.chunkIndex)
                return
            } catch (_: Exception) {
                releasePlayers()
                isPausedMidChunk = false
            }
        }

        PlaybackController.updateState {
            it.copy(isPlaying = true)
        }
        playCurrentChunk()
    }

    private fun pausePlayback(message: String) {
        playbackGeneration++
        activePlaybackJob?.cancel()
        activeUtteranceId = null
        pendingSystemSpeakAfterInit = false

        val s = PlaybackController.state.value
        if (s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER) {
            currentPlayer?.let {
                try {
                    if (it.isPlaying) {
                        it.pause()
                        isPausedMidChunk = true
                    }
                } catch (_: Exception) {
                    releasePlayers()
                    isPausedMidChunk = false
                }
            }
        } else {
            try { systemTts?.stop() } catch (_: Exception) {}
        }

        unregisterNoisyReceiver()
        releaseWakeLock()
        stopProgressTicker()
        systemChunkStartRealtimeMs = 0L
        PlaybackController.updateState {
            it.copy(
                isPlaying = false,
                isSynthesizing = false,
                statusText = message
            )
        }
        refreshChapterTimeState(pushSession = false)
        updateMediaSessionAndNotification()
        if (isForegroundActive) {
            // Keep notification visible while paused so user can resume from lock screen!
            try {
                notificationManager.notify(NOTIFICATION_ID, buildNotification())
            } catch (_: Exception) {}
        }
    }

    private fun stopCompletely() {
        playbackGeneration++
        cancelJobs()
        activeUtteranceId = null
        pendingSystemSpeakAfterInit = false
        try { systemTts?.stop() } catch (_: Exception) {}
        releasePlayers()
        isPausedMidChunk = false
        unregisterNoisyReceiver()
        releaseAudioFocus()
        releaseWakeLock()

        PlaybackController.updateState {
            it.copy(
                isPlaying = false,
                isSynthesizing = false,
                statusText = "Stopped"
            )
        }
        updatePlaybackStateCompat()

        if (isForegroundActive) {
            isForegroundActive = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    private fun handleVoiceChanged() {
        val wasPlaying = PlaybackController.state.value.isPlaying
        playbackGeneration++
        activePlaybackJob?.cancel()
        prefetchJob?.cancel()
        activeUtteranceId = null
        pendingSystemSpeakAfterInit = false
        try { systemTts?.stop() } catch (_: Exception) {}
        releasePlayers()
        isPausedMidChunk = false

        val s = PlaybackController.state.value
        if (s.engineMode == EngineMode.KOKORO && BookAudioEngine.isPackInstalled(this, s.activePackId)) {
            triggerWarmup(s.activePackId)
        }

        updateMediaSessionAndNotification()
        if (wasPlaying) {
            playCurrentChunk()
        }
    }

    private fun handleSpeedChanged() {
        val s = PlaybackController.state.value
        if (s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER) {
            // NEVER call setPlaybackParams on a paused/prepared MediaPlayer — Android auto-starts it!
            applyPlaybackSpeed(currentPlayer, s.speed, onlyIfPlaying = true)
        } else if (s.isPlaying) {
            // Apply new speed immediately on current sentence
            playCurrentChunk()
        }
        updatePlaybackStateCompat()
    }

    private fun seekToChunkInternal(targetIdx: Int) {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val maxIdx = (book.chapters[s.chapterIndex].chunks.size - 1).coerceAtLeast(0)
        val clamped = targetIdx.coerceIn(0, maxIdx)
        val wasPlaying = s.isPlaying

        playbackGeneration++
        activePlaybackJob?.cancel()
        activeUtteranceId = null
        try { systemTts?.stop() } catch (_: Exception) {}
        releasePlayers()
        isPausedMidChunk = false

        PlaybackController.updateState { it.copy(chunkIndex = clamped) }
        PlaybackController.saveBookProgress(this)
        updateMediaSessionAndNotification()
        if (wasPlaying) playCurrentChunk()
    }

    private fun jumpToChapterInternal(targetChapter: Int) {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val clamped = targetChapter.coerceIn(0, book.chapters.lastIndex)
        val wasPlaying = s.isPlaying

        playbackGeneration++
        activePlaybackJob?.cancel()
        prefetchJob?.cancel()
        activeUtteranceId = null
        try { systemTts?.stop() } catch (_: Exception) {}
        releasePlayers()
        isPausedMidChunk = false

        PlaybackController.updateState {
            it.copy(chapterIndex = clamped, chunkIndex = 0)
        }
        PlaybackController.refreshDownloadCount(this)
        PlaybackController.saveBookProgress(this)
        updateMediaSessionAndNotification()
        if (wasPlaying) playCurrentChunk()
    }

    private fun moveChunk(delta: Int) {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        var ch = s.chapterIndex
        var ck = s.chunkIndex + delta
        while (ck < 0 && ch > 0) {
            ch--
            ck += book.chapters[ch].chunks.size
        }
        while (ck >= book.chapters[ch].chunks.size && ch < book.chapters.lastIndex) {
            ck -= book.chapters[ch].chunks.size
            ch++
        }
        ch = ch.coerceIn(0, book.chapters.lastIndex)
        ck = ck.coerceIn(0, book.chapters[ch].chunks.size - 1)

        val wasPlaying = s.isPlaying
        playbackGeneration++
        activePlaybackJob?.cancel()
        activeUtteranceId = null
        try { systemTts?.stop() } catch (_: Exception) {}
        releasePlayers()
        isPausedMidChunk = false

        PlaybackController.updateState {
            it.copy(chapterIndex = ch, chunkIndex = ck)
        }
        PlaybackController.saveBookProgress(this)
        updateMediaSessionAndNotification()
        if (wasPlaying) playCurrentChunk()
    }

    private fun playCurrentChunk() {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val chapter = book.chapters.getOrNull(s.chapterIndex) ?: return
        val text = chapter.chunks.getOrNull(s.chunkIndex) ?: return

        when (s.engineMode) {
            EngineMode.INSTANT_SYSTEM -> playWithSystemTts(text, s)
            EngineMode.KOKORO -> playWithKokoro(text, s)
            EngineMode.QWEN_SERVER -> playWithQwen(text, s)
        }
    }

    private fun playWithSystemTts(text: String, s: ReaderUiState) {
        releasePlayers()
        isPausedMidChunk = false

        val tts = systemTts
        if (tts == null || !systemTtsInitialized) {
            pendingSystemSpeakAfterInit = true
            PlaybackController.updateState {
                it.copy(isSynthesizing = true, statusText = "Starting clear voice engine…")
            }
            updateMediaSessionAndNotification()
            return
        }

        val picked = BookAudioEngine.pickSystemVoiceForProfile(
            s.systemVoices,
            s.currentProfile,
            s.accentPreference,
            s.manualSystemVoiceId
        )

        val targetLocale = if (picked != null) {
            Locale.forLanguageTag(picked.localeTag)
        } else {
            when (if (s.accentPreference == AccentPreference.AUTO) s.currentProfile.defaultAccent else s.accentPreference) {
                AccentPreference.INDIAN -> Locale("en", "IN")
                AccentPreference.BRITISH -> Locale.UK
                else -> Locale.US
            }
        }

        try {
            val nativeVoice = picked?.let { rawSystemVoices[it.voiceId] }
            if (nativeVoice != null) {
                tts.voice = nativeVoice
            } else {
                tts.language = targetLocale
            }

            tts.setPitch(s.currentProfile.systemPitch.coerceIn(0.75f, 1.3f))
            tts.setSpeechRate((s.currentProfile.pace * s.speed).coerceIn(0.6f, 2.2f))

            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            tts.setAudioAttributes(audioAttrs)

            val uttId = "lumina_${++playbackGeneration}_${s.chapterIndex}_${s.chunkIndex}"
            activeUtteranceId = uttId
            val label = picked?.shortLabel ?: "${targetLocale.displayCountry.ifBlank { "English" }} Clear Voice"

            PlaybackController.updateState {
                it.copy(
                    isSynthesizing = false,
                    activeVoiceLabel = label,
                    statusText = "Playing · $label"
                )
            }
            updateMediaSessionAndNotification()

            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
            if (result != TextToSpeech.SUCCESS) {
                pausePlayback("Could not start built-in voice. Check phone TTS settings.")
            }
        } catch (e: Exception) {
            pausePlayback("Voice error: ${e.message ?: "Failed"}")
        }
    }

    private fun playWithKokoro(text: String, s: ReaderUiState) {
        try { systemTts?.stop() } catch (_: Exception) {}
        activeUtteranceId = null

        val pack = BookAudioEngine.voicePackById(s.activePackId)
        val resolvedSid = BookAudioEngine.resolveKokoroSpeakerId(
            pack,
            s.currentProfile,
            s.accentPreference,
            s.manualKokoroSid
        )
        val voiceLabel = BookAudioEngine.voiceLabelFor(pack, resolvedSid)
        val expectedKey = "${pack.id}|$resolvedSid|${s.chapterIndex}|${s.chunkIndex}"

        // Instant gapless handoff if nextMediaPlayer was already prepared!
        val prepped = preparedNextPlayer
        if (prepped != null && preparedNextKey == expectedKey) {
            preparedNextPlayer = null
            preparedNextKey = null
            releaseCurrentPlayerOnly()
            currentPlayer = prepped
            val handoffGen = ++playbackGeneration
            attachCompletionListeners(prepped, handoffGen)
            try {
                prepped.start()
                applyPlaybackSpeed(prepped, s.speed, onlyIfPlaying = true)
                PlaybackController.updateState {
                    it.copy(
                        isSynthesizing = false,
                        activeVoiceLabel = voiceLabel,
                        statusText = "Playing offline · $voiceLabel"
                    )
                }
                startProgressTicker()
                refreshChapterTimeState(pushSession = true)
                updateMediaSessionAndNotification()
                ensurePrefetchRunning(s.chapterIndex, s.chunkIndex)
                return
            } catch (_: Exception) {
                releaseCurrentPlayerOnly()
            }
        }

        val myGen = ++playbackGeneration
        activePlaybackJob?.cancel()

        val alreadyCached = BookAudioEngine.isCachedChunk(this, text, s.currentProfile, pack.id, resolvedSid)
        PlaybackController.updateState {
            it.copy(
                isSynthesizing = !alreadyCached,
                activeVoiceLabel = voiceLabel,
                statusText = if (alreadyCached) "Playing offline · $voiceLabel" else "Preparing $voiceLabel…"
            )
        }
        updateMediaSessionAndNotification()

        activePlaybackJob = serviceScope.launch {
            try {
                val (audioFile, wasCached) = BookAudioEngine.synthesizeChunkOffline(
                    this@BookPlaybackService,
                    text,
                    s.currentProfile,
                    pack.id,
                    resolvedSid
                )
                if (myGen != playbackGeneration || !PlaybackController.state.value.isPlaying) return@launch
                startMediaPlayer(audioFile, wasCached, voiceLabel, PlaybackController.state.value.speed, myGen)
                ensurePrefetchRunning(s.chapterIndex, s.chunkIndex)
            } catch (e: Exception) {
                if (myGen != playbackGeneration) return@launch
                pausePlayback("Offline voice error: ${e.message ?: "Synthesis failed"}")
            }
        }
    }

    private fun playWithQwen(text: String, s: ReaderUiState) {
        try { systemTts?.stop() } catch (_: Exception) {}
        activeUtteranceId = null

        val book = s.book ?: return
        val speaker = PlaybackController.resolvedQwenSpeaker(s)
        val voiceLabel = BookAudioEngine.qwenVoiceOption(speaker).shortLabel
        val expectedKey = "qwen_$speaker|${book.id}|${s.chapterIndex}|${s.chunkIndex}"

        // Instant gapless handoff if nextMediaPlayer was already prepared silently!
        val prepped = preparedNextPlayer
        if (prepped != null && preparedNextKey == expectedKey) {
            preparedNextPlayer = null
            preparedNextKey = null
            releaseCurrentPlayerOnly()
            currentPlayer = prepped
            val handoffGen = ++playbackGeneration
            attachCompletionListeners(prepped, handoffGen)
            try {
                prepped.start()
                applyPlaybackSpeed(prepped, s.speed, onlyIfPlaying = true)
                PlaybackController.updateState {
                    it.copy(
                        isSynthesizing = false,
                        activeVoiceLabel = voiceLabel,
                        statusText = "Playing Qwen3 · $voiceLabel"
                    )
                }
                startProgressTicker()
                refreshChapterTimeState(pushSession = true)
                updateMediaSessionAndNotification()
                ensurePrefetchRunning(s.chapterIndex, s.chunkIndex)
                return
            } catch (_: Exception) {
                releaseCurrentPlayerOnly()
            }
        }

        val myGen = ++playbackGeneration
        activePlaybackJob?.cancel()

        val alreadyDownloaded = BookAudioEngine.isQwenChunkDownloaded(
            this, book.id, s.chapterIndex, s.chunkIndex, speaker
        )
        if (!alreadyDownloaded && s.qwenServerUrl.isBlank()) {
            pausePlayback("No Qwen3 server URL set — tap 'Qwen Server' to connect Colab.")
            return
        }

        PlaybackController.updateState {
            it.copy(
                isSynthesizing = !alreadyDownloaded,
                activeVoiceLabel = voiceLabel,
                statusText = if (alreadyDownloaded) "Playing offline · $voiceLabel" else "Generating with Qwen3…"
            )
        }
        updateMediaSessionAndNotification()

        activePlaybackJob = serviceScope.launch {
            try {
                val (audioFile, wasCached) = BookAudioEngine.synthesizeChunkQwen(
                    this@BookPlaybackService,
                    s.qwenServerUrl,
                    text,
                    s.currentProfile,
                    speaker,
                    book.id,
                    s.chapterIndex,
                    s.chunkIndex
                )
                if (myGen != playbackGeneration || !PlaybackController.state.value.isPlaying) return@launch
                PlaybackController.refreshDownloadCount(this@BookPlaybackService)
                startMediaPlayer(audioFile, wasCached, voiceLabel, PlaybackController.state.value.speed, myGen)
                ensurePrefetchRunning(s.chapterIndex, s.chunkIndex)
            } catch (e: Exception) {
                if (myGen != playbackGeneration) return@launch
                pausePlayback("Qwen3 error: ${e.message ?: "Check Colab link"}")
            }
        }
    }

    private fun startDownloadCurrentChapter() {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val chapter = book.chapters.getOrNull(s.chapterIndex) ?: return

        if (s.engineMode == EngineMode.INSTANT_SYSTEM) {
            PlaybackController.updateState {
                it.copy(statusText = "Instant Clear already works offline with zero download!")
            }
            return
        }
        if (s.engineMode == EngineMode.QWEN_SERVER && s.qwenServerUrl.isBlank()) {
            PlaybackController.updateState {
                it.copy(statusText = "Paste your Colab URL in 'Qwen Server' first to download chapters.")
            }
            return
        }
        if (s.engineMode == EngineMode.KOKORO && !BookAudioEngine.isPackInstalled(this, s.activePackId)) {
            PlaybackController.updateState {
                it.copy(statusText = "Download a Kokoro Voice Pack first.")
            }
            return
        }

        downloadChapterJob?.cancel()
        val chIdx = s.chapterIndex
        val total = chapter.chunks.size
        val mode = s.engineMode
        val profile = s.currentProfile
        val qwenSpeaker = PlaybackController.resolvedQwenSpeaker(s)
        val qwenUrl = s.qwenServerUrl
        val packId = s.activePackId
        val pack = BookAudioEngine.voicePackById(packId)
        val kokoroSid = BookAudioEngine.resolveKokoroSpeakerId(pack, profile, s.accentPreference, s.manualKokoroSid)

        PlaybackController.updateState {
            it.copy(
                isDownloadingChapter = true,
                statusText = "Downloading chapter offline (0/$total)…"
            )
        }

        downloadChapterJob = serviceScope.launch {
            var completed = 0
            try {
                for (i in 0 until total) {
                    val line = chapter.chunks[i]
                    if (mode == EngineMode.QWEN_SERVER) {
                        BookAudioEngine.synthesizeChunkQwen(
                            this@BookPlaybackService,
                            qwenUrl,
                            line,
                            profile,
                            qwenSpeaker,
                            book.id,
                            chIdx,
                            i
                        )
                    } else {
                        BookAudioEngine.synthesizeChunkOffline(
                            this@BookPlaybackService,
                            line,
                            profile,
                            pack.id,
                            kokoroSid
                        )
                    }
                    completed = i + 1
                    PlaybackController.updateState {
                        it.copy(
                            downloadedLinesInChapter = completed,
                            statusText = "Downloading chapter offline ($completed/$total)…"
                        )
                    }
                }
                PlaybackController.updateState {
                    it.copy(
                        isDownloadingChapter = false,
                        downloadedLinesInChapter = total,
                        statusText = "✓ Chapter ready offline! ($total/$total lines saved)"
                    )
                }
            } catch (e: Exception) {
                PlaybackController.updateState {
                    it.copy(
                        isDownloadingChapter = false,
                        downloadedLinesInChapter = completed,
                        statusText = "Download stopped at $completed/$total: ${e.message ?: "Error"}"
                    )
                }
            }
        }
    }

    private fun startMediaPlayer(
        file: File,
        wasCached: Boolean,
        voiceLabel: String,
        speed: Float,
        gen: Long
    ) {
        // Keep preparedNextPlayer intact if it targets a later chunk; only stop the old active player
        releaseCurrentPlayerOnly()
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(file.absolutePath)
            prepare()
            val curState = PlaybackController.state.value
            curState.book?.let { b ->
                val durKey = if (curState.engineMode == EngineMode.QWEN_SERVER) {
                    "qwen_${PlaybackController.resolvedQwenSpeaker(curState)}"
                } else {
                    curState.activePackId
                }
                ChapterTimeEstimator.recordMeasuredDuration(
                    b.id, curState.chapterIndex, curState.chunkIndex, durKey, duration.toLong()
                )
            }
            attachCompletionListeners(this, gen)
            start()
            // Apply speed strictly AFTER start() so Android never auto-starts an unstarted player
            applyPlaybackSpeed(this, speed, onlyIfPlaying = true)
        }
        currentPlayer = mp
        isPausedMidChunk = false
        PlaybackController.updateState {
            it.copy(
                isSynthesizing = false,
                statusText = if (wasCached) {
                    "Playing offline · Cached · $voiceLabel"
                } else {
                    "Playing offline · $voiceLabel"
                }
            )
        }
        startProgressTicker()
        refreshChapterTimeState(pushSession = true)
        updateMediaSessionAndNotification()
    }

    private fun attachCompletionListeners(player: MediaPlayer, gen: Long) {
        player.setOnCompletionListener {
            // Strict identity + generation check so a replaced player can NEVER overlap or skip twice
            if (currentPlayer !== player || gen != playbackGeneration) return@setOnCompletionListener
            if (!PlaybackController.state.value.isPlaying) return@setOnCompletionListener
            onChunkFinished()
        }
        player.setOnErrorListener { _, what, extra ->
            if (currentPlayer === player) {
                pausePlayback("Playback error ($what/$extra)")
            }
            true
        }
    }

    private fun onChunkFinished() {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        var ch = s.chapterIndex
        var ck = s.chunkIndex
        val hasNext = when {
            ck + 1 < book.chapters[ch].chunks.size -> {
                ck++
                true
            }
            ch + 1 < book.chapters.size -> {
                ch++
                ck = 0
                true
            }
            else -> false
        }

        if (hasNext) {
            PlaybackController.updateState {
                it.copy(chapterIndex = ch, chunkIndex = ck)
            }
            PlaybackController.saveBookProgress(this)
            playCurrentChunk()
        } else {
            pausePlayback("Finished reading book!")
        }
    }

    /**
     * Keeps a single non-cancelling lookahead worker synthesizing up to 4 chunks ahead.
     * NEVER calls setPlaybackParams() on preparedNextPlayer (which causes Android MediaPlayer
     * to auto-start and overlap audio with the currently playing sentence!).
     * Also NEVER cancels in-progress synthesis when advancing normally from chunk N to N+1.
     */
    private fun ensurePrefetchRunning(startCh: Int, startCk: Int) {
        val s = PlaybackController.state.value
        if (s.engineMode != EngineMode.KOKORO && s.engineMode != EngineMode.QWEN_SERVER) return
        if (prefetchJob?.isActive == true) return

        val startMode = s.engineMode
        val packId = s.activePackId
        val bookId = s.book?.id ?: return
        val qwenSpeaker = PlaybackController.resolvedQwenSpeaker(s)

        prefetchJob = serviceScope.launch {
            while (true) {
                val cur = PlaybackController.state.value
                if (!cur.isPlaying || cur.engineMode != startMode) break
                val book = cur.book ?: break
                if (book.id != bookId) break
                if (startMode == EngineMode.KOKORO && cur.activePackId != packId) break
                if (startMode == EngineMode.QWEN_SERVER && PlaybackController.resolvedQwenSpeaker(cur) != qwenSpeaker) break

                val pack = BookAudioEngine.voicePackById(cur.activePackId)
                val resolvedSid = BookAudioEngine.resolveKokoroSpeakerId(
                    pack,
                    cur.currentProfile,
                    cur.accentPreference,
                    cur.manualKokoroSid
                )
                val profile = cur.currentProfile

                var ch = cur.chapterIndex
                var ck = cur.chunkIndex
                var targetFound = false
                var targetCh = ch
                var targetCk = ck
                var targetText = ""
                var targetOffset = 0

                for (offset in 1..BookAudioEngine.PREFETCH_AHEAD_COUNT) {
                    ck++
                    if (ck >= book.chapters[ch].chunks.size) {
                        ch++
                        ck = 0
                    }
                    val candidate = book.chapters.getOrNull(ch)?.chunks?.getOrNull(ck) ?: break
                    val cached = if (startMode == EngineMode.QWEN_SERVER) {
                        BookAudioEngine.isQwenChunkDownloaded(this@BookPlaybackService, book.id, ch, ck, qwenSpeaker)
                    } else {
                        BookAudioEngine.isCachedChunk(this@BookPlaybackService, candidate, profile, pack.id, resolvedSid)
                    }
                    if (!cached) {
                        if (startMode == EngineMode.QWEN_SERVER && cur.qwenServerUrl.isBlank()) break
                        targetFound = true
                        targetCh = ch
                        targetCk = ck
                        targetText = candidate
                        targetOffset = offset
                        break
                    } else if (offset == 1) {
                        if (startMode == EngineMode.QWEN_SERVER) {
                            val file = BookAudioEngine.qwenChunkFile(this@BookPlaybackService, book.id, ch, ck, qwenSpeaker)
                            val key = "qwen_$qwenSpeaker|${book.id}|$ch|$ck"
                            if (preparedNextKey != key || preparedNextPlayer == null) {
                                buildSilentPreparedPlayer(file, key)
                            }
                        } else {
                            prepareNextSilent(candidate, profile, pack.id, resolvedSid, ch, ck)
                        }
                    }
                }

                if (!targetFound) break

                try {
                    val (file, _) = if (startMode == EngineMode.QWEN_SERVER) {
                        BookAudioEngine.synthesizeChunkQwen(
                            this@BookPlaybackService,
                            cur.qwenServerUrl,
                            targetText,
                            profile,
                            qwenSpeaker,
                            book.id,
                            targetCh,
                            targetCk
                        )
                    } else {
                        BookAudioEngine.synthesizeChunkOffline(
                            this@BookPlaybackService,
                            targetText,
                            profile,
                            pack.id,
                            resolvedSid
                        )
                    }
                    if (startMode == EngineMode.QWEN_SERVER) {
                        PlaybackController.refreshDownloadCount(this@BookPlaybackService)
                    }
                    val after = PlaybackController.state.value
                    val immediateNext = computeNextPosition(after.book, after.chapterIndex, after.chunkIndex)
                    if (targetOffset == 1 || (immediateNext != null && immediateNext.first == targetCh && immediateNext.second == targetCk)) {
                        val key = if (startMode == EngineMode.QWEN_SERVER) {
                            "qwen_$qwenSpeaker|${book.id}|$targetCh|$targetCk"
                        } else {
                            "${pack.id}|$resolvedSid|$targetCh|$targetCk"
                        }
                        if (preparedNextKey != key) {
                            buildSilentPreparedPlayer(file, key)
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    private fun computeNextPosition(book: ParsedBook?, ch: Int, ck: Int): Pair<Int, Int>? {
        if (book == null) return null
        return when {
            ck + 1 < book.chapters[ch].chunks.size -> ch to (ck + 1)
            ch + 1 < book.chapters.size -> (ch + 1) to 0
            else -> null
        }
    }

    private fun prepareNextSilent(
        text: String,
        profile: VoiceProfile,
        packId: String,
        resolvedSid: Int,
        tCh: Int,
        tCk: Int
    ) {
        val key = "$packId|$resolvedSid|$tCh|$tCk"
        if (preparedNextKey == key && preparedNextPlayer != null) return
        val file = BookAudioEngine.getCachedChunkFile(this, text, profile, packId, resolvedSid) ?: return
        buildSilentPreparedPlayer(file, key)
    }

    private fun buildSilentPreparedPlayer(file: File, key: String) {
        releasePreparedNextOnly()
        try {
            // Do NOT call applyPlaybackSpeed here — setting PlaybackParams on a prepared
            // MediaPlayer automatically triggers start() on Android and overlaps voices!
            val nextMp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                prepare()
            }
            val parts = key.split('|')
            if (parts.size == 4) {
                val pPack = parts[0]
                val pCh = parts[2].toIntOrNull()
                val pCk = parts[3].toIntOrNull()
                val bId = PlaybackController.state.value.book?.id
                if (bId != null && pCh != null && pCk != null) {
                    ChapterTimeEstimator.recordMeasuredDuration(bId, pCh, pCk, pPack, nextMp.duration.toLong())
                }
            }
            preparedNextPlayer = nextMp
            preparedNextKey = key
        } catch (_: Exception) {
            releasePreparedNextOnly()
        }
    }

    private fun triggerWarmup(packId: String) {
        if (!BookAudioEngine.isPackInstalled(this, packId)) return
        warmupJob?.cancel()
        warmupJob = serviceScope.launch {
            try {
                BookAudioEngine.warmUpEngine(this@BookPlaybackService, packId)
            } catch (_: Exception) {}
        }
    }

    private fun applyPlaybackSpeed(player: MediaPlayer?, speed: Float, onlyIfPlaying: Boolean = true) {
        if (player == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                if (onlyIfPlaying && !player.isPlaying) return
                player.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
            } catch (_: Exception) {}
        }
    }

    private fun promoteToForeground() {
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            isForegroundActive = true
        } catch (_: Exception) {
            try {
                notificationManager.notify(NOTIFICATION_ID, notif)
            } catch (_: Exception) {}
        }
    }

    private fun updateMediaSessionAndNotification() {
        refreshChapterTimeState(pushSession = false)
        updateMetadataCompat()
        updatePlaybackStateCompat()
        if (isForegroundActive || PlaybackController.state.value.isPlaying) {
            try {
                notificationManager.notify(NOTIFICATION_ID, buildNotification())
            } catch (_: Exception) {}
        }
    }

    private fun startProgressTicker() {
        if (progressTickerJob?.isActive == true) return
        progressTickerJob = serviceScope.launch {
            while (PlaybackController.state.value.isPlaying) {
                refreshChapterTimeState(pushSession = true)
                delay(250L)
            }
        }
    }

    private fun stopProgressTicker() {
        progressTickerJob?.cancel()
        progressTickerJob = null
    }

    private fun computeCurrentChunkPosMs(s: ReaderUiState): Long {
        if (s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER) {
            val mp = currentPlayer
            return if (mp != null) {
                try {
                    (mp.currentPosition.toLong() / s.speed.coerceIn(0.55f, 2.2f)).toLong().coerceAtLeast(0L)
                } catch (_: Exception) { 0L }
            } else 0L
        }
        if (!s.isPlaying || systemChunkStartRealtimeMs <= 0L) return 0L
        val elapsed = (SystemClock.elapsedRealtime() - systemChunkStartRealtimeMs).coerceAtLeast(0L)
        val chunkEst = s.book?.chapters?.getOrNull(s.chapterIndex)?.chunks?.getOrNull(s.chunkIndex)
            ?.let { ChapterTimeEstimator.estimateChunkDurationMs(it, s.currentProfile.pace * s.speed) }
            ?: elapsed
        return elapsed.coerceAtMost(chunkEst)
    }

    private fun refreshChapterTimeState(pushSession: Boolean = false) {
        val s = PlaybackController.state.value
        val total = ChapterTimeEstimator.chapterTotalMs(s)
        val before = ChapterTimeEstimator.chapterOffsetBeforeChunk(s, s.chunkIndex)
        val inChunk = computeCurrentChunkPosMs(s)
        val elapsed = (before + inChunk).coerceIn(0L, total)

        if (elapsed != s.chapterElapsedMs || total != s.chapterTotalMs) {
            PlaybackController.updateState {
                it.copy(chapterElapsedMs = elapsed, chapterTotalMs = total)
            }
        }
        if (pushSession) {
            if (total != lastMetadataDurationMs) {
                updateMetadataCompat()
            }
            updatePlaybackStateCompat()
        }
    }

    private fun seekToChapterMsInternal(targetMs: Long) {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val (targetChunk, intraChunkMs) = ChapterTimeEstimator.chapterPositionToChunk(s, targetMs)
        val wasPlaying = s.isPlaying

        if ((s.engineMode == EngineMode.KOKORO || s.engineMode == EngineMode.QWEN_SERVER) && targetChunk == s.chunkIndex && currentPlayer != null) {
            try {
                val rawPos = (intraChunkMs * s.speed.coerceIn(0.55f, 2.2f)).toInt()
                    .coerceIn(0, currentPlayer!!.duration)
                currentPlayer!!.seekTo(rawPos)
                refreshChapterTimeState(pushSession = true)
                return
            } catch (_: Exception) {}
        }

        seekToChunkInternal(targetChunk)
        if (!wasPlaying) {
            refreshChapterTimeState(pushSession = true)
        }
    }

    private fun updateMetadataCompat() {
        val s = PlaybackController.state.value
        val book = s.book
        val chapter = book?.chapters?.getOrNull(s.chapterIndex)
        val chapterTotalMs = ChapterTimeEstimator.chapterTotalMs(s)
        lastMetadataDurationMs = chapterTotalMs

        val subtitle = if (book != null && chapter != null) {
            "${chapter.title} · ${s.activeVoiceLabel}"
        } else {
            s.activeVoiceLabel
        }

        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, book?.title ?: "Lumina Reader")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, "Genre: ${s.currentProfile.genre}")
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, chapterTotalMs)
            .build()
        mediaSession.setMetadata(meta)
    }

    private fun updatePlaybackStateCompat() {
        val s = PlaybackController.state.value
        val state = when {
            s.isSynthesizing && s.isPlaying -> PlaybackStateCompat.STATE_BUFFERING
            s.isPlaying -> PlaybackStateCompat.STATE_PLAYING
            s.book != null -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_STOPPED
        }
        val posMs = s.chapterElapsedMs.coerceIn(0L, s.chapterTotalMs.coerceAtLeast(0L))
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO

        mediaSession.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(state, posMs, if (s.isPlaying) 1.0f else 0f)
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val s = PlaybackController.state.value
        val book = s.book
        val chapter = book?.chapters?.getOrNull(s.chapterIndex)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openAppPending = PendingIntent.getActivity(
            this,
            10,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val prevPending = actionPendingIntent(PlaybackController.ACTION_PREV, 11)
        val playPausePending = actionPendingIntent(PlaybackController.ACTION_PLAY_PAUSE, 12)
        val nextPending = actionPendingIntent(PlaybackController.ACTION_NEXT, 13)
        val stopPending = actionPendingIntent(PlaybackController.ACTION_STOP, 14)

        val title = book?.title ?: "Lumina Reader"
        val lineInfo = if (chapter != null) {
            "${chapter.title} (${s.chunkIndex + 1}/${chapter.chunks.size})"
        } else {
            "Ready to read"
        }
        val subText = if (s.isSynthesizing && s.isPlaying) {
            "Preparing · ${s.activeVoiceLabel}"
        } else {
            s.activeVoiceLabel
        }

        val playPauseIcon = if (s.isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseLabel = if (s.isPlaying) "Pause" else "Play"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(lineInfo)
            .setSubText(subText)
            .setContentIntent(openAppPending)
            .setDeleteIntent(stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setOngoing(s.isPlaying)
            .addAction(android.R.drawable.ic_media_previous, "Previous", prevPending)
            .addAction(playPauseIcon, playPauseLabel, playPausePending)
            .addAction(android.R.drawable.ic_media_next, "Next", nextPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPending)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
                    .setShowCancelButton(true)
                    .setCancelButtonIntent(stopPending)
            )
            .build()
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, BookPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .setAcceptsDelayedFocusGain(false)
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun releaseAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(focusListener)
            }
        } catch (_: Exception) {}
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisyReceiver, filter)
            }
            noisyReceiverRegistered = true
        } catch (_: Exception) {}
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        try {
            unregisterReceiver(noisyReceiver)
        } catch (_: Exception) {}
        noisyReceiverRegistered = false
    }

    private fun acquireWakeLock() {
        try {
            wakeLock?.let {
                if (!it.isHeld) it.acquire(4 * 60 * 60 * 1000L) // safety timeout 4h
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {}
    }

    private fun cancelJobs() {
        stopProgressTicker()
        activePlaybackJob?.cancel()
        prefetchJob?.cancel()
        warmupJob?.cancel()
        downloadChapterJob?.cancel()
    }

    private fun releaseCurrentPlayerOnly() {
        currentPlayer?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        currentPlayer = null
    }

    private fun releasePreparedNextOnly() {
        preparedNextPlayer?.let {
            try { it.release() } catch (_: Exception) {}
        }
        preparedNextPlayer = null
        preparedNextKey = null
    }

    private fun releasePlayers() {
        releaseCurrentPlayerOnly()
        releasePreparedNextOnly()
    }
}
