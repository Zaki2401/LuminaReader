package com.aibookreader

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val bgColor = Color.parseColor("#121217")
    private val cardColor = Color.parseColor("#1D1D26")
    private val cardBorderColor = Color.parseColor("#2E2E3D")
    private val accentColor = Color.parseColor("#F5A623")
    private val accentDarkColor = Color.parseColor("#1A1308")
    private val okColor = Color.parseColor("#4CAF7D")
    private val textPrimary = Color.parseColor("#F5F5FA")
    private val textSecondary = Color.parseColor("#A4A4BA")

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var prefs: SharedPreferences

    private var currentBook: ParsedBook? = null
    private var currentProfile: VoiceProfile = BookAudioEngine.profileForGenre("General Fiction")
    private var manualSpeakerId: Int? = null
    private var chapterIndex = 0
    private var chunkIndex = 0
    private var isPlaying = false
    private var isPausedMidChunk = false

    private var mediaPlayer: MediaPlayer? = null
    private var activePlaybackJob: Job? = null
    private var prefetchJob: Job? = null
    private var isDownloadingPack = false

    // UI references
    private lateinit var tvBookTitle: TextView
    private lateinit var tvPackStatus: TextView
    private lateinit var tvGenreBadge: TextView
    private lateinit var tvVoiceDesc: TextView
    private lateinit var btnChapter: TextView
    private lateinit var tvExcerpt: TextView
    private lateinit var tvChunkCounter: TextView
    private lateinit var tvStatus: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var btnSpeed: TextView

    private val speedSteps = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.25f, 1.5f)

    private val openBookLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) loadBookFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("lumina_offline", Context.MODE_PRIVATE)
        setContentView(buildUi())
        refreshControls()

        if (BookAudioEngine.installedPackIds(this).isEmpty()) {
            tvStatus.text = "Tap 'Voice Packs' once to download an offline Kokoro voice pack."
        } else {
            tvStatus.text = "100% offline mode ready — no internet needed to read."
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAndResetAudio(resetPausedFlag = true)
        BookAudioEngine.releaseTts()
        uiScope.cancel()
    }

    private fun activePackId(): String {
        val saved = prefs.getString("active_pack_id", BookAudioEngine.voicePacks.first().id)
            ?: BookAudioEngine.voicePacks.first().id
        return if (BookAudioEngine.isPackInstalled(this, saved)) {
            saved
        } else {
            BookAudioEngine.installedPackIds(this).firstOrNull() ?: saved
        }
    }

    private fun playbackSpeed(): Float = prefs.getFloat("speed", 1.0f)

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(18) + bars.left, dp(12) + bars.top, dp(18) + bars.right, dp(16) + bars.bottom)
            insets
        }

        // ---- Header ----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Lumina Reader"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "100% Offline Kokoro AI Voices"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        header.addView(titleCol)

        val btnPacks = TextView(this).apply {
            text = "Voice Packs"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedRect(cardColor, dp(14), cardBorderColor)
            setOnClickListener { showVoicePacksDialog() }
        }
        header.addView(btnPacks)
        root.addView(header)
        root.addView(spacer(10))

        // ---- Offline Voice Pack Banner ----
        tvPackStatus = TextView(this).apply {
            text = "Offline voice pack: Checking…"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedRect(cardColor, dp(10), cardBorderColor)
            setOnClickListener { showVoicePacksDialog() }
        }
        root.addView(tvPackStatus)
        root.addView(spacer(12))

        // ---- Book Info Card ----
        val bookCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(cardColor, dp(16), cardBorderColor)
        }

        tvBookTitle = TextView(this).apply {
            text = "No book loaded yet"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        bookCard.addView(tvBookTitle)
        bookCard.addView(spacer(8))

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvGenreBadge = TextView(this).apply {
            text = "Genre: Auto"
            setTextColor(accentDarkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedRect(accentColor, dp(12), Color.TRANSPARENT)
            setOnClickListener { showGenreOrVoiceDialog() }
        }
        badgeRow.addView(tvGenreBadge)

        badgeRow.addView(TextView(this).apply {
            text = "  Tap to change genre / voice"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener { showGenreOrVoiceDialog() }
        })
        bookCard.addView(badgeRow)
        bookCard.addView(spacer(6))

        tvVoiceDesc = TextView(this).apply {
            text = "Upload an EPUB or PDF — genre detection and AI narration run completely offline."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(2).toFloat(), 1.1f)
        }
        bookCard.addView(tvVoiceDesc)
        bookCard.addView(spacer(12))

        val uploadBtn = Button(this).apply {
            text = "Upload EPUB or PDF"
            isAllCaps = false
            setTextColor(accentDarkColor)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = roundedRect(accentColor, dp(12), Color.TRANSPARENT)
            setOnClickListener {
                openBookLauncher.launch(arrayOf("application/epub+zip", "application/pdf", "*/*"))
            }
        }
        bookCard.addView(uploadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)))
        root.addView(bookCard)
        root.addView(spacer(12))

        // ---- Chapter Row ----
        btnChapter = TextView(this).apply {
            text = "Chapter: —"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedRect(cardColor, dp(12), cardBorderColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { showChapterDialog() }
        }
        root.addView(btnChapter)
        root.addView(spacer(12))

        // ---- Live Excerpt Reader Card ----
        val readerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRect(cardColor, dp(16), cardBorderColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        tvExcerpt = TextView(this).apply {
            text = "How this offline reader works:\n\n1. Tap 'Voice Packs' once on Wi-Fi to download the human-like Kokoro-82M voice pack.\n\n2. Turn off internet anytime — EPUB/PDF reading, genre detection, and voice synthesis all run 100% locally on your phone.\n\n3. Generated paragraphs are cached locally and the next paragraph pre-generates while you listen."
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(dp(4).toFloat(), 1.25f)
        }
        scroll.addView(tvExcerpt)
        readerCard.addView(scroll)
        root.addView(readerCard)
        root.addView(spacer(12))

        // ---- Progress + Status ----
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvStatus = TextView(this).apply {
            text = "Ready"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        metaRow.addView(tvStatus)

        tvChunkCounter = TextView(this).apply {
            text = "0 / 0"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(8), 0, 0, 0)
        }
        metaRow.addView(tvChunkCounter)
        root.addView(metaRow)

        seekBar = SeekBar(this).apply {
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val book = currentBook ?: return
                    val maxIdx = (book.chapters[chapterIndex].chunks.size - 1).coerceAtLeast(0)
                    chunkIndex = (bar?.progress ?: 0).coerceIn(0, maxIdx)
                    saveBookProgress()
                    val resume = isPlaying
                    stopAndResetAudio(resetPausedFlag = true)
                    refreshControls()
                    if (resume) playCurrentChunk()
                }
            })
        }
        root.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(spacer(8))

        // ---- Transport Controls ----
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnSpeed = TextView(this).apply {
            text = formatSpeed(playbackSpeed())
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            background = roundedRect(cardColor, dp(20), cardBorderColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { cycleSpeed() }
        }
        controls.addView(btnSpeed)
        controls.addView(hSpacer(14))

        btnPrev = Button(this).apply {
            text = "⏮"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = roundedRect(cardColor, dp(26), cardBorderColor)
            setOnClickListener { moveChunk(-1) }
        }
        controls.addView(btnPrev, LinearLayout.LayoutParams(dp(56), dp(56)))
        controls.addView(hSpacer(14))

        btnPlayPause = Button(this).apply {
            text = "▶"
            setTextColor(accentDarkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            background = roundedRect(accentColor, dp(34), Color.TRANSPARENT)
            setOnClickListener { togglePlayPause() }
        }
        controls.addView(btnPlayPause, LinearLayout.LayoutParams(dp(72), dp(72)))
        controls.addView(hSpacer(14))

        btnNext = Button(this).apply {
            text = "⏭"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = roundedRect(cardColor, dp(26), cardBorderColor)
            setOnClickListener { moveChunk(1) }
        }
        controls.addView(btnNext, LinearLayout.LayoutParams(dp(56), dp(56)))
        controls.addView(hSpacer(58))

        root.addView(controls)
        return root
    }

    private fun loadBookFromUri(uri: Uri) {
        stopAndResetAudio(resetPausedFlag = true)
        tvStatus.text = "Reading book file offline…"
        tvExcerpt.text = "Extracting clean chapters and paragraphs…"

        uiScope.launch {
            try {
                val parsed = BookAudioEngine.parseBook(this@MainActivity, uri)
                currentBook = parsed

                val savedGenre = prefs.getString("book_${parsed.id}_genre", null)
                val savedSid = prefs.getInt("book_${parsed.id}_sid", -1)
                chapterIndex = prefs.getInt("book_${parsed.id}_chapter", 0).coerceIn(0, parsed.chapters.lastIndex)
                chunkIndex = prefs.getInt("book_${parsed.id}_chunk", 0)
                    .coerceIn(0, parsed.chapters[chapterIndex].chunks.lastIndex)
                manualSpeakerId = if (savedSid >= 0) savedSid else null

                if (!savedGenre.isNullOrBlank()) {
                    currentProfile = BookAudioEngine.profileForGenre(savedGenre)
                    tvStatus.text = "Resumed '${parsed.title}' (${parsed.totalChunks} paragraphs)."
                } else {
                    currentProfile = BookAudioEngine.detectGenreOffline(parsed)
                    saveBookProgress()
                    tvStatus.text = "Detected genre: ${currentProfile.genre} (offline)!"
                }
                refreshControls()
            } catch (e: Exception) {
                tvStatus.text = "Error: ${e.message ?: "Could not load book"}"
                tvExcerpt.text = "Please choose a text-based EPUB or PDF file."
            }
        }
    }

    private fun togglePlayPause() {
        if (currentBook == null) {
            Toast.makeText(this, "Upload an EPUB or PDF first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (BookAudioEngine.installedPackIds(this).isEmpty()) {
            showVoicePacksDialog()
            Toast.makeText(this, "Download an offline voice pack first.", Toast.LENGTH_LONG).show()
            return
        }

        if (isPlaying) {
            activePlaybackJob?.cancel()
            mediaPlayer?.let {
                try {
                    if (it.isPlaying) {
                        it.pause()
                        isPausedMidChunk = true
                    }
                } catch (_: Exception) {
                    stopAndResetAudio(resetPausedFlag = true)
                }
            }
            isPlaying = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            tvStatus.text = "Paused"
            refreshControls()
            return
        }

        if (isPausedMidChunk && mediaPlayer != null) {
            try {
                applyPlaybackSpeed(mediaPlayer, playbackSpeed())
                mediaPlayer?.start()
                isPlaying = true
                isPausedMidChunk = false
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                tvStatus.text = "Playing offline (${currentProfile.genre})"
                refreshControls()
                return
            } catch (_: Exception) {
                stopAndResetAudio(resetPausedFlag = true)
            }
        }

        playCurrentChunk()
    }

    private fun playCurrentChunk() {
        val book = currentBook ?: return
        val chapter = book.chapters.getOrNull(chapterIndex) ?: return
        val text = chapter.chunks.getOrNull(chunkIndex) ?: return
        val packId = activePackId()

        activePlaybackJob?.cancel()
        isPlaying = true
        isPausedMidChunk = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refreshControls()
        tvStatus.text = "Generating human voice offline…"

        activePlaybackJob = uiScope.launch {
            try {
                val (audioFile, wasCached) = BookAudioEngine.synthesizeChunkOffline(
                    this@MainActivity,
                    text,
                    currentProfile,
                    packId,
                    manualSpeakerId
                )
                if (!isPlaying) return@launch
                startMediaPlayer(audioFile, wasCached, playbackSpeed())
                prefetchNextChunk(packId)
            } catch (e: Exception) {
                isPlaying = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                tvStatus.text = "Offline voice error: ${e.message ?: "Synthesis failed"}"
                refreshControls()
            }
        }
    }

    private fun startMediaPlayer(file: File, wasCached: Boolean, speed: Float) {
        releasePlayer()
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setDataSource(file.absolutePath)
            prepare()
            applyPlaybackSpeed(this, speed)
            setOnCompletionListener {
                if (advanceIndex()) {
                    saveBookProgress()
                    playCurrentChunk()
                } else {
                    stopAndResetAudio(resetPausedFlag = true)
                    tvStatus.text = "Finished reading book!"
                    refreshControls()
                }
            }
            setOnErrorListener { _, what, extra ->
                stopAndResetAudio(resetPausedFlag = true)
                tvStatus.text = "Playback error ($what/$extra)"
                refreshControls()
                true
            }
            start()
        }
        mediaPlayer = mp
        tvStatus.text = if (wasCached) {
            "Playing offline · Cached"
        } else {
            "Playing offline · ${currentProfile.genre}"
        }
    }

    private fun prefetchNextChunk(packId: String) {
        val book = currentBook ?: return
        var nextCh = chapterIndex
        var nextCk = chunkIndex + 1
        if (nextCk >= book.chapters[nextCh].chunks.size) {
            nextCh++
            nextCk = 0
        }
        val nextText = book.chapters.getOrNull(nextCh)?.chunks?.getOrNull(nextCk) ?: return
        prefetchJob?.cancel()
        prefetchJob = uiScope.launch {
            try {
                BookAudioEngine.synthesizeChunkOffline(
                    this@MainActivity,
                    nextText,
                    currentProfile,
                    packId,
                    manualSpeakerId
                )
            } catch (_: Exception) {
                // Non-fatal prefetch miss
            }
        }
    }

    private fun advanceIndex(): Boolean {
        val book = currentBook ?: return false
        return if (chunkIndex + 1 < book.chapters[chapterIndex].chunks.size) {
            chunkIndex++
            true
        } else if (chapterIndex + 1 < book.chapters.size) {
            chapterIndex++
            chunkIndex = 0
            true
        } else {
            false
        }
    }

    private fun moveChunk(delta: Int) {
        val book = currentBook ?: return
        var ch = chapterIndex
        var ck = chunkIndex + delta
        while (ck < 0 && ch > 0) {
            ch--
            ck += book.chapters[ch].chunks.size
        }
        while (ck >= book.chapters[ch].chunks.size && ch < book.chapters.lastIndex) {
            ck -= book.chapters[ch].chunks.size
            ch++
        }
        chapterIndex = ch.coerceIn(0, book.chapters.lastIndex)
        chunkIndex = ck.coerceIn(0, book.chapters[chapterIndex].chunks.lastIndex)
        saveBookProgress()
        val resume = isPlaying
        stopAndResetAudio(resetPausedFlag = true)
        refreshControls()
        if (resume) playCurrentChunk()
    }

    private fun cycleSpeed() {
        val current = playbackSpeed()
        val idx = speedSteps.indexOfFirst { kotlin.math.abs(it - current) < 0.02f }
        val next = speedSteps[(idx + 1) % speedSteps.size]
        prefs.edit().putFloat("speed", next).apply()
        btnSpeed.text = formatSpeed(next)
        applyPlaybackSpeed(mediaPlayer, next)
    }

    private fun applyPlaybackSpeed(player: MediaPlayer?, speed: Float) {
        if (player == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                player.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2.0f))
            } catch (_: Exception) {}
        }
    }

    private fun stopAndResetAudio(resetPausedFlag: Boolean) {
        activePlaybackJob?.cancel()
        prefetchJob?.cancel()
        isPlaying = false
        if (resetPausedFlag) isPausedMidChunk = false
        releasePlayer()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun releasePlayer() {
        mediaPlayer?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        mediaPlayer = null
    }

    private fun refreshControls() {
        val installed = BookAudioEngine.installedPackIds(this)
        val activePack = BookAudioEngine.voicePackById(activePackId())

        if (installed.isEmpty()) {
            tvPackStatus.text = "⚠ No offline voice pack downloaded yet — tap to download once"
            tvPackStatus.setTextColor(accentColor)
        } else {
            tvPackStatus.text = "✓ Offline pack ready: ${activePack.name} (tap to manage)"
            tvPackStatus.setTextColor(okColor)
        }

        val effectiveSid = manualSpeakerId ?: if (activePack.isMultilingual) {
            currentProfile.multiSpeakerId
        } else {
            currentProfile.enSpeakerId
        }
        val voiceLabel = BookAudioEngine.voiceLabelFor(activePack, effectiveSid)

        btnPlayPause.text = if (isPlaying) "⏸" else "▶"
        tvGenreBadge.text = "Genre: ${currentProfile.genre}"
        tvVoiceDesc.text = "Voice: $voiceLabel\nStyle: ${currentProfile.toneDescription}"

        val book = currentBook
        if (book == null) {
            tvBookTitle.text = "No book loaded yet"
            btnChapter.text = "Chapter: —"
            tvChunkCounter.text = "0 / 0"
            seekBar.isEnabled = false
            seekBar.max = 0
            seekBar.progress = 0
            return
        }

        val chapter = book.chapters[chapterIndex]
        tvBookTitle.text = book.title
        btnChapter.text = "Chapter ${chapterIndex + 1}/${book.chapters.size}: ${chapter.title}  ▾"
        tvExcerpt.text = chapter.chunks.getOrNull(chunkIndex).orEmpty()
        tvChunkCounter.text = "${chunkIndex + 1} / ${chapter.chunks.size}"
        seekBar.isEnabled = true
        seekBar.max = (chapter.chunks.size - 1).coerceAtLeast(0)
        seekBar.progress = chunkIndex
    }

    private fun showChapterDialog() {
        val book = currentBook ?: return
        val titles = book.chapters.mapIndexed { i, ch -> "${i + 1}. ${ch.title} (${ch.chunks.size})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Jump to Chapter")
            .setSingleChoiceItems(titles, chapterIndex) { dialog, which ->
                chapterIndex = which
                chunkIndex = 0
                saveBookProgress()
                val resume = isPlaying
                stopAndResetAudio(resetPausedFlag = true)
                refreshControls()
                if (resume) playCurrentChunk()
                dialog.dismiss()
            }
            .show()
    }

    private fun showGenreOrVoiceDialog() {
        val options = arrayOf(
            "Pick Genre (auto-matches narrator voice)",
            "Pick Specific Voice Manually"
        )
        AlertDialog.Builder(this)
            .setTitle("Voice Selection")
            .setItems(options) { _, which ->
                if (which == 0) showGenreDialog() else showManualVoiceDialog()
            }
            .show()
    }

    private fun showGenreDialog() {
        val profiles = BookAudioEngine.genreProfiles
        val labels = profiles.map { "${it.genre} — ${it.toneDescription}" }.toTypedArray()
        val selected = profiles.indexOfFirst { it.genre == currentProfile.genre }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Select Genre (Auto Voice)")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                currentProfile = profiles[which]
                manualSpeakerId = null
                saveBookProgress()
                val resume = isPlaying
                stopAndResetAudio(resetPausedFlag = true)
                refreshControls()
                if (resume) playCurrentChunk()
                dialog.dismiss()
            }
            .show()
    }

    private fun showManualVoiceDialog() {
        val activePack = BookAudioEngine.voicePackById(activePackId())
        val labels: Array<String>
        val sids: List<Int>
        if (!activePack.isMultilingual) {
            labels = BookAudioEngine.englishVoices.map { "${it.name} — ${it.styleHint}" }.toTypedArray()
            sids = BookAudioEngine.englishVoices.map { it.sid }
        } else {
            sids = (0..52).toList()
            labels = sids.map { "Speaker #$it" }.toTypedArray()
        }
        val currentSid = manualSpeakerId ?: if (activePack.isMultilingual) currentProfile.multiSpeakerId else currentProfile.enSpeakerId
        val selectedIdx = sids.indexOf(currentSid).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Pick Kokoro Voice")
            .setSingleChoiceItems(labels, selectedIdx) { dialog, which ->
                manualSpeakerId = sids[which]
                saveBookProgress()
                val resume = isPlaying
                stopAndResetAudio(resetPausedFlag = true)
                refreshControls()
                if (resume) playCurrentChunk()
                dialog.dismiss()
            }
            .show()
    }

    private fun showVoicePacksDialog() {
        if (isDownloadingPack) {
            Toast.makeText(this, "A voice pack download is already running.", Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        container.addView(TextView(this).apply {
            text = "Internet is only used here to download a voice pack once. After downloading, Lumina works 100% offline."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        })
        container.addView(spacer(10))

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        val progressLabel = TextView(this).apply {
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
        }
        val dialogButtons = mutableListOf<Button>()

        var dialog: AlertDialog? = null

        for (pack in BookAudioEngine.voicePacks) {
            val installed = BookAudioEngine.isPackInstalled(this, pack.id)
            val isActive = installed && activePackId() == pack.id

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedRect(cardColor, dp(12), if (isActive) accentColor else cardBorderColor)
            }
            card.addView(TextView(this).apply {
                text = "${pack.name} (${pack.approxSizeLabel})"
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = pack.description
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, dp(8))
            })

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            if (installed) {
                val useBtn = Button(this).apply {
                    text = if (isActive) "Active ✓" else "Use Pack"
                    isAllCaps = false
                    isEnabled = !isActive
                    setOnClickListener {
                        prefs.edit().putString("active_pack_id", pack.id).apply()
                        manualSpeakerId = null
                        refreshControls()
                        dialog?.dismiss()
                    }
                }
                val delBtn = Button(this).apply {
                    text = "Delete"
                    isAllCaps = false
                    setOnClickListener {
                        uiScope.launch {
                            stopAndResetAudio(resetPausedFlag = true)
                            BookAudioEngine.deletePack(this@MainActivity, pack.id)
                            refreshControls()
                            dialog?.dismiss()
                            Toast.makeText(this@MainActivity, "Deleted ${pack.name}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                dialogButtons.add(useBtn)
                dialogButtons.add(delBtn)
                row.addView(useBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(hSpacer(8))
                row.addView(delBtn)
            } else {
                val dlBtn = Button(this).apply {
                    text = "Download (${pack.approxSizeLabel})"
                    isAllCaps = false
                    setTextColor(accentDarkColor)
                    background = roundedRect(accentColor, dp(10), Color.TRANSPARENT)
                    setOnClickListener {
                        isDownloadingPack = true
                        dialog?.setCancelable(false)
                        dialogButtons.forEach { it.isEnabled = false }
                        progressBar.visibility = View.VISIBLE
                        progressLabel.visibility = View.VISIBLE

                        uiScope.launch {
                            try {
                                BookAudioEngine.downloadAndInstallPack(this@MainActivity, pack) { msg, pct ->
                                    uiScope.launch(Dispatchers.Main) {
                                        progressLabel.text = "$msg ($pct%)"
                                        progressBar.progress = pct
                                    }
                                }
                                prefs.edit().putString("active_pack_id", pack.id).apply()
                                manualSpeakerId = null
                                tvStatus.text = "Installed ${pack.name}! Ready for offline reading."
                                refreshControls()
                                Toast.makeText(this@MainActivity, "${pack.name} installed!", Toast.LENGTH_LONG).show()
                                dialog?.dismiss()
                            } catch (e: Exception) {
                                dialog?.setCancelable(true)
                                dialogButtons.forEach { it.isEnabled = true }
                                progressLabel.text = "Error: ${e.message ?: "Download failed"}"
                            } finally {
                                isDownloadingPack = false
                            }
                        }
                    }
                }
                dialogButtons.add(dlBtn)
                row.addView(dlBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))
            }

            card.addView(row)
            container.addView(card)
            container.addView(spacer(10))
        }

        container.addView(progressLabel)
        container.addView(progressBar)

        val scroll = ScrollView(this).apply { addView(container) }
        dialog = AlertDialog.Builder(this)
            .setTitle("Offline Voice Packs")
            .setView(scroll)
            .setNeutralButton("Clear Audio Cache") { _, _ ->
                val count = BookAudioEngine.clearCache(this)
                Toast.makeText(this, "Cleared $count cached WAV clips", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .create()
        dialog?.show()
    }

    private fun saveBookProgress() {
        val book = currentBook ?: return
        prefs.edit()
            .putInt("book_${book.id}_chapter", chapterIndex)
            .putInt("book_${book.id}_chunk", chunkIndex)
            .putString("book_${book.id}_genre", currentProfile.genre)
            .putInt("book_${book.id}_sid", manualSpeakerId ?: -1)
            .apply()
    }

    private fun formatSpeed(speed: Float): String {
        val trimmed = String.format(Locale.US, "%.2f", speed).trimEnd('0').trimEnd('.')
        return "${trimmed}x"
    }

    private fun roundedRect(fill: Int, radiusPx: Int, stroke: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }
    }

    private fun spacer(heightDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun hSpacer(widthDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
