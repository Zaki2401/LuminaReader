package com.aibookreader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val bgColor = Color.parseColor("#121217")
    private val cardColor = Color.parseColor("#1D1D26")
    private val cardElevated = Color.parseColor("#262633")
    private val cardBorderColor = Color.parseColor("#2E2E3D")
    private val accentColor = Color.parseColor("#F5A623")
    private val accentDarkColor = Color.parseColor("#1A1308")
    private val okColor = Color.parseColor("#4CAF7D")
    private val textPrimary = Color.parseColor("#F5F5FA")
    private val textSecondary = Color.parseColor("#A4A4BA")

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var isDownloadingPack = false
    private var userIsSeeking = false
    private var lastRenderedBookId: String? = null
    private var lastRenderedChapter = -1
    private var lastRenderedChunk = -1

    // UI references
    private lateinit var tvBookTitle: TextView
    private lateinit var tvPackStatus: TextView
    private lateinit var tvGenreBadge: TextView
    private lateinit var tvVoiceBadge: TextView
    private lateinit var tvVoiceDesc: TextView
    private lateinit var btnChapter: TextView
    private lateinit var btnDownloadChapter: TextView
    private lateinit var tvExcerpt: TextView
    private lateinit var tvChunkCounter: TextView
    private lateinit var tvElapsedTime: TextView
    private lateinit var tvTotalTime: TextView
    private lateinit var tvStatus: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlayPause: Button
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var btnSpeed: TextView
    private lateinit var btnEngineInstant: TextView
    private lateinit var btnEngineKokoro: TextView
    private lateinit var btnEngineQwen: TextView
    private val accentChips = mutableMapOf<AccentPreference, TextView>()

    private val speedSteps = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.25f, 1.5f)

    private val openBookLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) loadBookFromUri(uri)
    }

    private val notificationPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Enable notifications to show lock-screen player controls.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PlaybackController.loadPrefsIntoState(this)
        setContentView(buildUi())
        requestNotificationPermissionIfNeeded()

        // Ensure service starts so built-in Indian/American TTS voice list loads immediately
        PlaybackController.sendAction(this, PlaybackController.ACTION_SYNC_STATE)

        // Observe live service state so UI, notification shade & lock screen stay 100% in sync
        uiScope.launch {
            PlaybackController.state.collectLatest { state ->
                renderState(state)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Do NOT stop BookPlaybackService here — keeps audio & lock-screen controls alive!
        uiScope.cancel()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(16) + bars.left, dp(10) + bars.top, dp(16) + bars.right, dp(14) + bars.bottom)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "Offline AI & Clear Indian / US Voices"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        header.addView(titleCol)

        val btnQwenSetup = TextView(this).apply {
            text = "Qwen Server"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect(cardColor, dp(14), cardBorderColor)
            setOnClickListener { showQwenServerDialog() }
        }
        header.addView(btnQwenSetup)
        header.addView(hSpacer(6))

        val btnPacks = TextView(this).apply {
            text = "Packs"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect(cardColor, dp(14), cardBorderColor)
            setOnClickListener { showVoicePacksDialog() }
        }
        header.addView(btnPacks)
        root.addView(header)
        root.addView(spacer(8))

        // ---- Status Banner ----
        tvPackStatus = TextView(this).apply {
            text = "Checking voice engines…"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedRect(cardColor, dp(10), cardBorderColor)
            setOnClickListener { showVoicePacksDialog() }
        }
        root.addView(tvPackStatus)
        root.addView(spacer(10))

        // ---- Book & Voice Control Card ----
        val bookCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedRect(cardColor, dp(16), cardBorderColor)
        }

        val topBookRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvBookTitle = TextView(this).apply {
            text = "No book loaded yet"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBookRow.addView(tvBookTitle)
        topBookRow.addView(hSpacer(8))

        val uploadBtn = TextView(this).apply {
            text = "Open Book"
            setTextColor(accentDarkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedRect(accentColor, dp(12), Color.TRANSPARENT)
            setOnClickListener {
                openBookLauncher.launch(arrayOf("application/epub+zip", "application/pdf", "*/*"))
            }
        }
        topBookRow.addView(uploadBtn)
        bookCard.addView(topBookRow)
        bookCard.addView(spacer(10))

        // ---- Engine Mode Switcher ----
        val engineRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnEngineInstant = TextView(this).apply {
            text = "Instant Clear"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setOnClickListener { PlaybackController.setEngineMode(this@MainActivity, EngineMode.INSTANT_SYSTEM) }
        }
        btnEngineKokoro = TextView(this).apply {
            text = "Kokoro AI"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setOnClickListener {
                if (BookAudioEngine.installedPackIds(this@MainActivity).isEmpty()) {
                    showVoicePacksDialog()
                    Toast.makeText(
                        this@MainActivity,
                        "Download a fast INT8 Kokoro pack once to use Kokoro AI.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    PlaybackController.setEngineMode(this@MainActivity, EngineMode.KOKORO)
                }
            }
        }
        btnEngineQwen = TextView(this).apply {
            text = "Qwen3 AI"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(8), dp(7), dp(8), dp(7))
            setOnClickListener {
                val url = PlaybackController.state.value.qwenServerUrl
                PlaybackController.setEngineMode(this@MainActivity, EngineMode.QWEN_SERVER)
                if (url.isBlank()) {
                    showQwenServerDialog()
                }
            }
        }
        engineRow.addView(btnEngineInstant, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        engineRow.addView(hSpacer(6))
        engineRow.addView(btnEngineKokoro, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        engineRow.addView(hSpacer(6))
        engineRow.addView(btnEngineQwen, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bookCard.addView(engineRow)
        bookCard.addView(spacer(8))

        // ---- Accent Quick Selector (Indian / American / British / Auto) ----
        val accentScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val accentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        accentRow.addView(TextView(this).apply {
            text = "Accent: "
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        for (pref in listOf(
            AccentPreference.INDIAN,
            AccentPreference.AMERICAN,
            AccentPreference.BRITISH,
            AccentPreference.AUTO
        )) {
            val chip = TextView(this).apply {
                text = pref.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(11), dp(5), dp(11), dp(5))
                setOnClickListener {
                    PlaybackController.setAccentPreference(this@MainActivity, pref)
                }
            }
            accentChips[pref] = chip
            accentRow.addView(chip)
            accentRow.addView(hSpacer(6))
        }
        accentScroll.addView(accentRow)
        bookCard.addView(accentScroll)
        bookCard.addView(spacer(9))

        // ---- Genre & Voice Badges ----
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvGenreBadge = TextView(this).apply {
            text = "Genre: Auto"
            setTextColor(accentDarkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedRect(accentColor, dp(12), Color.TRANSPARENT)
            setOnClickListener { showGenreDialog() }
        }
        badgeRow.addView(tvGenreBadge)
        badgeRow.addView(hSpacer(8))

        tvVoiceBadge = TextView(this).apply {
            text = "Voice: Auto  ▾"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedRect(cardElevated, dp(12), cardBorderColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showManualVoiceDialog() }
        }
        badgeRow.addView(tvVoiceBadge)
        bookCard.addView(badgeRow)
        bookCard.addView(spacer(5))

        tvVoiceDesc = TextView(this).apply {
            text = "Tap Genre to auto-match narrator, or Voice to pick a speaker instantly."
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        bookCard.addView(tvVoiceDesc)

        root.addView(bookCard)
        root.addView(spacer(10))

        // ---- Chapter Row + Offline Download Button ----
        val chapterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnChapter = TextView(this).apply {
            text = "Chapter: —"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedRect(cardColor, dp(12), cardBorderColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showChapterDialog() }
        }
        chapterRow.addView(btnChapter)
        chapterRow.addView(hSpacer(8))

        btnDownloadChapter = TextView(this).apply {
            text = "↓ Offline"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect(cardElevated, dp(12), cardBorderColor)
            setOnClickListener { onDownloadChapterClicked() }
        }
        chapterRow.addView(btnDownloadChapter)
        root.addView(chapterRow)
        root.addView(spacer(10))

        // ---- Live Excerpt Reader Card ----
        val readerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(cardColor, dp(16), cardBorderColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        tvExcerpt = TextView(this).apply {
            text = "Welcome to Lumina Reader!\n\n• Instant Clear (0-lag): Crystal-clear Indian English & American English voices that play immediately with zero waiting and zero downloads.\n\n• Kokoro AI (Offline): Fast INT8 neural voices with 3-sentence background prefetching & smooth gapless transitions.\n\n• Lock Screen & Notification Player: Control Play/Pause, Previous, and Next directly from your notification shade or lock screen.\n\nTap 'Open Book' above to load an EPUB or PDF."
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(dp(4).toFloat(), 1.25f)
        }
        scroll.addView(tvExcerpt)
        readerCard.addView(scroll)
        root.addView(readerCard)
        root.addView(spacer(10))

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
            text = "Line 0/0"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(8), 0, 0, 0)
        }
        metaRow.addView(tvChunkCounter)
        root.addView(metaRow)

        seekBar = SeekBar(this).apply {
            isEnabled = false
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val totalMs = PlaybackController.state.value.chapterTotalMs
                        if (totalMs > 0L) {
                            val targetMs = ((progress.toLong() * totalMs) / 1000L).coerceIn(0L, totalMs)
                            tvElapsedTime.text = ChapterTimeEstimator.formatMs(targetMs)
                            tvTotalTime.text = ChapterTimeEstimator.formatMs(totalMs)
                        }
                    }
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    userIsSeeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    userIsSeeking = false
                    val s = PlaybackController.state.value
                    val totalMs = s.chapterTotalMs
                    if (totalMs > 0L) {
                        val targetMs = (((bar?.progress ?: 0).toLong() * totalMs) / 1000L).coerceIn(0L, totalMs)
                        PlaybackController.seekToChapterMs(this@MainActivity, targetMs)
                    }
                }
            })
        }
        root.addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---- Music/Audiobook-style Chapter Time Frame Row (Elapsed | Total) ----
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), 0)
        }
        tvElapsedTime = TextView(this).apply {
            text = "00:00"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
        val timeSpacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        tvTotalTime = TextView(this).apply {
            text = "00:00"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
        timeRow.addView(tvElapsedTime)
        timeRow.addView(timeSpacer)
        timeRow.addView(tvTotalTime)
        root.addView(timeRow)
        root.addView(spacer(6))

        // ---- Transport Controls ----
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnSpeed = TextView(this).apply {
            text = "1x"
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
            setOnClickListener { PlaybackController.sendAction(this@MainActivity, PlaybackController.ACTION_PREV) }
        }
        controls.addView(btnPrev, LinearLayout.LayoutParams(dp(56), dp(56)))
        controls.addView(hSpacer(14))

        btnPlayPause = Button(this).apply {
            text = "▶"
            setTextColor(accentDarkColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            background = roundedRect(accentColor, dp(34), Color.TRANSPARENT)
            setOnClickListener {
                if (PlaybackController.state.value.book == null) {
                    Toast.makeText(this@MainActivity, "Tap 'Open Book' to choose an EPUB or PDF first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val s = PlaybackController.state.value
                if (s.engineMode == EngineMode.KOKORO && BookAudioEngine.installedPackIds(this@MainActivity).isEmpty()) {
                    PlaybackController.setEngineMode(this@MainActivity, EngineMode.INSTANT_SYSTEM)
                    Toast.makeText(
                        this@MainActivity,
                        "Using Instant Clear voice — download Kokoro anytime from Voice Packs.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                PlaybackController.sendAction(this@MainActivity, PlaybackController.ACTION_PLAY_PAUSE)
            }
        }
        controls.addView(btnPlayPause, LinearLayout.LayoutParams(dp(72), dp(72)))
        controls.addView(hSpacer(14))

        btnNext = Button(this).apply {
            text = "⏭"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = roundedRect(cardColor, dp(26), cardBorderColor)
            setOnClickListener { PlaybackController.sendAction(this@MainActivity, PlaybackController.ACTION_NEXT) }
        }
        controls.addView(btnNext, LinearLayout.LayoutParams(dp(56), dp(56)))
        controls.addView(hSpacer(58))

        root.addView(controls)
        return root
    }

    private fun renderState(s: ReaderUiState) {
        val installed = BookAudioEngine.installedPackIds(this)
        val activePack = BookAudioEngine.voicePackById(s.activePackId)

        // Banner
        if (s.engineMode == EngineMode.QWEN_SERVER) {
            if (s.qwenServerUrl.isBlank()) {
                tvPackStatus.text = "⚠ Qwen3 AI: tap 'Qwen Server' to paste your free Google Colab link"
                tvPackStatus.setTextColor(accentColor)
            } else {
                tvPackStatus.text = "✓ Qwen3 AI ready · Tap '↓ Offline' to save chapters for Airplane Mode"
                tvPackStatus.setTextColor(okColor)
            }
            tvPackStatus.setOnClickListener { showQwenServerDialog() }
        } else if (s.engineMode == EngineMode.INSTANT_SYSTEM) {
            val inCount = s.systemVoices.count { it.accent == "Indian" }
            val usCount = s.systemVoices.count { it.accent == "American" }
            tvPackStatus.text = "✓ Instant Clear active · $inCount Indian & $usCount American voices ready (0-lag)"
            tvPackStatus.setTextColor(okColor)
            tvPackStatus.setOnClickListener { showManualVoiceDialog() }
        } else if (installed.isEmpty()) {
            tvPackStatus.text = "⚠ No Kokoro pack downloaded — tap to download fast INT8 pack"
            tvPackStatus.setTextColor(accentColor)
            tvPackStatus.setOnClickListener { showVoicePacksDialog() }
        } else if (activePack.isLegacy) {
            tvPackStatus.text = "⚡ Slow FP32 pack active — tap here to get Fast INT8 (2–3x faster)"
            tvPackStatus.setTextColor(accentColor)
            tvPackStatus.setOnClickListener { showVoicePacksDialog() }
        } else {
            tvPackStatus.text = "✓ Kokoro FAST INT8 ready: ${activePack.name} (tap to manage)"
            tvPackStatus.setTextColor(okColor)
            tvPackStatus.setOnClickListener { showVoicePacksDialog() }
        }

        // Engine pills
        val instantActive = s.engineMode == EngineMode.INSTANT_SYSTEM
        val kokoroActive = s.engineMode == EngineMode.KOKORO
        val qwenActive = s.engineMode == EngineMode.QWEN_SERVER

        btnEngineInstant.background = roundedRect(
            if (instantActive) accentColor else cardElevated,
            dp(10),
            if (instantActive) Color.TRANSPARENT else cardBorderColor
        )
        btnEngineInstant.setTextColor(if (instantActive) accentDarkColor else textPrimary)

        btnEngineKokoro.background = roundedRect(
            if (kokoroActive) accentColor else cardElevated,
            dp(10),
            if (kokoroActive) Color.TRANSPARENT else cardBorderColor
        )
        btnEngineKokoro.setTextColor(if (kokoroActive) accentDarkColor else textPrimary)

        btnEngineQwen.background = roundedRect(
            if (qwenActive) accentColor else cardElevated,
            dp(10),
            if (qwenActive) Color.TRANSPARENT else cardBorderColor
        )
        btnEngineQwen.setTextColor(if (qwenActive) accentDarkColor else textPrimary)

        // Accent pills
        for ((pref, chip) in accentChips) {
            val active = s.accentPreference == pref
            chip.background = roundedRect(
                if (active) okColor else cardElevated,
                dp(10),
                if (active) Color.TRANSPARENT else cardBorderColor
            )
            chip.setTextColor(if (active) accentDarkColor else textPrimary)
        }

        tvGenreBadge.text = "Genre: ${s.currentProfile.genre}  ▾"
        tvVoiceBadge.text = "Voice: ${s.activeVoiceLabel}  ▾"
        tvVoiceDesc.text = "Style: ${s.currentProfile.toneDescription}"
        tvStatus.text = s.statusText
        btnPlayPause.text = if (s.isPlaying) "⏸" else "▶"
        btnSpeed.text = formatSpeed(s.speed)

        val book = s.book
        if (book == null) {
            tvBookTitle.text = "No book loaded yet"
            btnChapter.text = "Chapter: —"
            tvChunkCounter.text = "Line 0/0"
            tvElapsedTime.text = "00:00"
            tvTotalTime.text = "00:00"
            seekBar.isEnabled = false
            seekBar.max = 1000
            seekBar.progress = 0
            return
        }

        val chapter = book.chapters.getOrNull(s.chapterIndex) ?: return
        tvBookTitle.text = book.title
        btnChapter.text = "Chapter ${s.chapterIndex + 1}/${book.chapters.size}: ${chapter.title}  ▾"

        // Offline chapter download button state
        val totalLines = chapter.chunks.size
        when {
            s.engineMode == EngineMode.INSTANT_SYSTEM -> {
                btnDownloadChapter.text = "✓ Offline"
                btnDownloadChapter.setTextColor(okColor)
                btnDownloadChapter.background = roundedRect(cardElevated, dp(12), cardBorderColor)
            }
            s.isDownloadingChapter -> {
                btnDownloadChapter.text = "Stop (${s.downloadedLinesInChapter}/$totalLines)"
                btnDownloadChapter.setTextColor(accentDarkColor)
                btnDownloadChapter.background = roundedRect(accentColor, dp(12), Color.TRANSPARENT)
            }
            s.downloadedLinesInChapter >= totalLines && totalLines > 0 -> {
                btnDownloadChapter.text = "✓ Saved"
                btnDownloadChapter.setTextColor(okColor)
                btnDownloadChapter.background = roundedRect(cardElevated, dp(12), okColor)
            }
            else -> {
                val label = if (s.downloadedLinesInChapter > 0) {
                    "↓ ${s.downloadedLinesInChapter}/$totalLines"
                } else {
                    "↓ Offline"
                }
                btnDownloadChapter.text = label
                btnDownloadChapter.setTextColor(textPrimary)
                btnDownloadChapter.background = roundedRect(cardElevated, dp(12), cardBorderColor)
            }
        }

        if (book.id != lastRenderedBookId || s.chapterIndex != lastRenderedChapter || s.chunkIndex != lastRenderedChunk) {
            lastRenderedBookId = book.id
            lastRenderedChapter = s.chapterIndex
            lastRenderedChunk = s.chunkIndex
            tvExcerpt.text = chapter.chunks.getOrNull(s.chunkIndex).orEmpty()
        }

        tvChunkCounter.text = "Line ${s.chunkIndex + 1}/${chapter.chunks.size}"
        if (!userIsSeeking) {
            val totalMs = s.chapterTotalMs.coerceAtLeast(1L)
            val elapsedMs = s.chapterElapsedMs.coerceIn(0L, totalMs)
            tvElapsedTime.text = ChapterTimeEstimator.formatMs(elapsedMs)
            tvTotalTime.text = ChapterTimeEstimator.formatMs(s.chapterTotalMs)
            seekBar.isEnabled = true
            seekBar.max = 1000
            seekBar.progress = ((elapsedMs * 1000L) / totalMs).toInt().coerceIn(0, 1000)
        }
    }

    private fun loadBookFromUri(uri: Uri) {
        PlaybackController.sendAction(this, PlaybackController.ACTION_PAUSE)
        tvStatus.text = "Reading book file offline…"
        tvExcerpt.text = "Extracting clean chapters and sentences…"

        uiScope.launch {
            try {
                val parsed = BookAudioEngine.parseBook(this@MainActivity, uri)
                PlaybackController.setBook(this@MainActivity, parsed)
                Toast.makeText(
                    this@MainActivity,
                    "Loaded '${parsed.title}' (${parsed.chapters.size} chapters)",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                tvStatus.text = "Error: ${e.message ?: "Could not load book"}"
                tvExcerpt.text = "Please choose a text-based EPUB or PDF file."
            }
        }
    }

    private fun cycleSpeed() {
        val current = PlaybackController.state.value.speed
        val idx = speedSteps.indexOfFirst { kotlin.math.abs(it - current) < 0.02f }
        val next = speedSteps[(idx + 1) % speedSteps.size]
        PlaybackController.setSpeed(this, next)
    }

    private fun showChapterDialog() {
        val s = PlaybackController.state.value
        val book = s.book ?: return
        val titles = book.chapters.mapIndexed { i, ch -> "${i + 1}. ${ch.title} (${ch.chunks.size})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Jump to Chapter")
            .setSingleChoiceItems(titles, s.chapterIndex) { dialog, which ->
                PlaybackController.jumpToChapter(this, which)
                dialog.dismiss()
            }
            .show()
    }

    private fun showGenreDialog() {
        val s = PlaybackController.state.value
        val profiles = BookAudioEngine.genreProfiles
        val labels = profiles.map { "${it.genre} — ${it.toneDescription}" }.toTypedArray()
        val selected = profiles.indexOfFirst { it.genre == s.currentProfile.genre }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Select Genre (Auto Narrator)")
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                // Selects instantaneously without waiting!
                PlaybackController.setGenre(this, profiles[which])
                dialog.dismiss()
            }
            .show()
    }

    private fun onDownloadChapterClicked() {
        val s = PlaybackController.state.value
        val book = s.book ?: run {
            Toast.makeText(this, "Open a book first.", Toast.LENGTH_SHORT).show()
            return
        }
        val ch = book.chapters.getOrNull(s.chapterIndex) ?: return

        if (s.engineMode == EngineMode.INSTANT_SYSTEM) {
            Toast.makeText(this, "Instant Clear already works 100% offline!", Toast.LENGTH_SHORT).show()
            return
        }
        if (s.isDownloadingChapter) {
            PlaybackController.sendAction(this, PlaybackController.ACTION_CANCEL_DOWNLOAD)
            return
        }
        if (s.engineMode == EngineMode.QWEN_SERVER && s.downloadedLinesInChapter >= ch.chunks.size) {
            val speaker = PlaybackController.resolvedQwenSpeaker(s)
            AlertDialog.Builder(this)
                .setTitle("Chapter Saved Offline")
                .setMessage("'${ch.title}' (${ch.chunks.size} lines) is already saved on your phone for 0-lag offline listening!")
                .setPositiveButton("Keep") { d, _ -> d.dismiss() }
                .setNegativeButton("Delete Offline Audio") { _, _ ->
                    val removed = BookAudioEngine.deleteQwenChapterDownloads(this, book.id, s.chapterIndex, speaker)
                    PlaybackController.refreshDownloadCount(this)
                    Toast.makeText(this, "Deleted $removed offline audio files.", Toast.LENGTH_SHORT).show()
                }
                .show()
            return
        }
        if (s.engineMode == EngineMode.QWEN_SERVER && s.qwenServerUrl.isBlank()) {
            showQwenServerDialog()
            Toast.makeText(this, "Paste your free Google Colab URL first.", Toast.LENGTH_LONG).show()
            return
        }
        PlaybackController.sendAction(this, PlaybackController.ACTION_DOWNLOAD_CHAPTER)
    }

    private fun showQwenServerDialog() {
        val s = PlaybackController.state.value
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        container.addView(TextView(this).apply {
            text = "Run Qwen3-TTS 1.7B for FREE on Google Colab (T4 GPU):\n\n1. Open colab.research.google.com → Runtime → T4 GPU\n2. Paste lumina_qwen_colab.py and press Play\n3. Paste the https://xxxx.trycloudflare.com link below:"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(2).toFloat(), 1.15f)
        })
        container.addView(spacer(10))

        val input = EditText(this).apply {
            hint = "https://xxxx.trycloudflare.com"
            setText(s.qwenServerUrl)
            setTextColor(textPrimary)
            setHintTextColor(textSecondary)
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(cardElevated, dp(10), cardBorderColor)
        }
        container.addView(input)
        container.addView(spacer(8))

        val statusTv = TextView(this).apply {
            text = "After connecting, tap '↓ Offline' next to any chapter to save it permanently for Airplane Mode listening!"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        container.addView(statusTv)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Qwen3-TTS Free GPU Server")
            .setView(container)
            .setPositiveButton("Save & Use Qwen3") { _, _ ->
                val url = input.text.toString().trim()
                PlaybackController.setQwenServerUrl(this, url)
                PlaybackController.setEngineMode(this, EngineMode.QWEN_SERVER)
                Toast.makeText(this, "Qwen3 server saved!", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Test Connection", null)
            .setNegativeButton("Close", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val url = input.text.toString().trim()
                statusTv.text = "Testing connection…"
                statusTv.setTextColor(accentColor)
                uiScope.launch {
                    try {
                        val msg = BookAudioEngine.testQwenServer(url)
                        PlaybackController.setQwenServerUrl(this@MainActivity, url)
                        statusTv.text = "✓ $msg"
                        statusTv.setTextColor(okColor)
                    } catch (e: Exception) {
                        statusTv.text = "Error: ${e.message ?: "Could not connect"}"
                        statusTv.setTextColor(Color.parseColor("#FF6B6B"))
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * Instant, named voice picker with accent filter tabs (All / Indian / American / British / Other).
     * Never shows "Speaker #1", and selecting a voice updates in real time with zero blocking wait.
     */
    private fun showManualVoiceDialog() {
        val s = PlaybackController.state.value
        if (s.engineMode == EngineMode.QWEN_SERVER) {
            showQwenVoiceDialog(s)
            return
        }
        val isKokoro = s.engineMode == EngineMode.KOKORO
        val activePack = BookAudioEngine.voicePackById(s.activePackId)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }

        val subtitle = TextView(this).apply {
            text = if (isKokoro) {
                "Tap any voice to select instantly (${activePack.name})."
            } else {
                "Tap any voice to select instantly (0-lag built-in clear voices)."
            }
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        root.addView(subtitle)
        root.addView(spacer(8))

        val filterScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val filterRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        filterScroll.addView(filterRow)
        root.addView(filterScroll)
        root.addView(spacer(6))

        val hintText = TextView(this).apply {
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(6))
        }
        root.addView(hintText)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
        }
        root.addView(listScroll)

        var dialog: AlertDialog? = null
        val filters = if (isKokoro && activePack.isMultilingual) {
            listOf("All", "Indian", "American", "British", "Other")
        } else {
            listOf("All", "Indian", "American", "British")
        }

        val filterChips = mutableMapOf<String, TextView>()
        val defaultFilter = when (s.accentPreference) {
            AccentPreference.INDIAN -> "Indian"
            AccentPreference.AMERICAN -> "American"
            AccentPreference.BRITISH -> "British"
            AccentPreference.AUTO -> "All"
        }

        val currentKokoroSid = if (isKokoro) {
            BookAudioEngine.resolveKokoroSpeakerId(activePack, s.currentProfile, s.accentPreference, s.manualKokoroSid)
        } else -1
        val currentSysId = if (!isKokoro) {
            BookAudioEngine.pickSystemVoiceForProfile(
                s.systemVoices, s.currentProfile, s.accentPreference, s.manualSystemVoiceId
            )?.voiceId
        } else null

        fun renderList(filter: String) {
            for ((name, tv) in filterChips) {
                val active = name == filter
                tv.background = roundedRect(
                    if (active) accentColor else cardElevated,
                    dp(12),
                    if (active) Color.TRANSPARENT else cardBorderColor
                )
                tv.setTextColor(if (active) accentDarkColor else textPrimary)
            }

            listContainer.removeAllViews()
            hintText.visibility = View.GONE

            if (isKokoro) {
                if (filter == "Indian" && activePack.isMultilingual) {
                    hintText.text = "Tip: Kokoro's 4 Indian voices are trained for Hindi/Hinglish. For crystal-clear Indian English on English books, switch to 'Instant Clear'!"
                    hintText.visibility = View.VISIBLE
                } else if (filter == "Indian" && !activePack.isMultilingual) {
                    hintText.text = "The English-only Kokoro pack has American & British voices. Switch to 'Instant Clear' or download the Multilingual pack for Indian voices."
                    hintText.visibility = View.VISIBLE
                }

                val voices = BookAudioEngine.kokoroVoicesForPack(activePack).filter {
                    filter == "All" || it.accentGroup.equals(filter, ignoreCase = true)
                }

                if (voices.isEmpty()) {
                    listContainer.addView(emptyVoiceHint("No voices in this filter for the current pack."))
                    return
                }

                for (voice in voices) {
                    val isSelected = voice.sid == currentKokoroSid
                    listContainer.addView(
                        buildVoiceRow(
                            title = voice.displayName,
                            meta = "${voice.accent} · ${voice.gender}  (${voice.rawId})",
                            desc = voice.styleHint,
                            isSelected = isSelected
                        ) {
                            // Instant selection — zero wait, closes dialog right away!
                            PlaybackController.setManualKokoroVoice(this, voice.sid)
                            Toast.makeText(this, "Selected ${voice.shortLabel}", Toast.LENGTH_SHORT).show()
                            dialog?.dismiss()
                        }
                    )
                    listContainer.addView(spacer(6))
                }
            } else {
                val voices = s.systemVoices.filter {
                    when (filter) {
                        "All" -> true
                        "Indian" -> it.accent.startsWith("Indian")
                        else -> it.accent.equals(filter, ignoreCase = true)
                    }
                }

                if (voices.isEmpty()) {
                    listContainer.addView(
                        emptyVoiceHint("No $filter voice installed yet on this phone. Tap 'Phone Voice Settings' below to download free offline Indian/US HD voices.")
                    )
                    return
                }

                for (voice in voices) {
                    val isSelected = voice.voiceId == currentSysId
                    val netTag = if (voice.isNetworkRequired) "Online" else "Offline"
                    listContainer.addView(
                        buildVoiceRow(
                            title = voice.displayName,
                            meta = "${voice.accent} · ${voice.gender} · ${voice.qualityLabel} · $netTag",
                            desc = "Instant 0-lag playback (${voice.localeTag})",
                            isSelected = isSelected
                        ) {
                            PlaybackController.setManualSystemVoice(this, voice)
                            Toast.makeText(this, "Selected ${voice.shortLabel}", Toast.LENGTH_SHORT).show()
                            dialog?.dismiss()
                        }
                    )
                    listContainer.addView(spacer(6))
                }
            }
        }

        for (f in filters) {
            val chip = TextView(this).apply {
                text = f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener { renderList(f) }
            }
            filterChips[f] = chip
            filterRow.addView(chip)
            filterRow.addView(hSpacer(6))
        }

        renderList(if (defaultFilter in filters) defaultFilter else "All")

        val builder = AlertDialog.Builder(this)
            .setTitle(if (isKokoro) "Pick Kokoro AI Voice" else "Pick Clear Voice (0-lag)")
            .setView(root)
            .setNegativeButton("Close", null)

        if (!isKokoro) {
            builder.setNeutralButton("Phone Voice Settings") { _, _ ->
                openSystemTtsSettings()
            }
        } else {
            builder.setNeutralButton("Switch to Instant Clear") { _, _ ->
                PlaybackController.setEngineMode(this, EngineMode.INSTANT_SYSTEM)
            }
        }

        dialog = builder.create()
        dialog?.show()
    }

    private fun showQwenVoiceDialog(s: ReaderUiState) {
        val currentSpeaker = PlaybackController.resolvedQwenSpeaker(s)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }
        root.addView(TextView(this).apply {
            text = "All 9 Qwen3-TTS voices automatically use emotion prompts matched to your book's genre (${s.currentProfile.genre})!"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        root.addView(spacer(8))

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val listScroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
        }
        root.addView(listScroll)

        var dialog: AlertDialog? = null
        for (voice in BookAudioEngine.qwenVoices) {
            val isSelected = voice.speakerId.equals(currentSpeaker, ignoreCase = true)
            listContainer.addView(
                buildVoiceRow(
                    title = voice.displayName,
                    meta = "${voice.accent} · ${voice.gender}  (${voice.speakerId})",
                    desc = voice.styleHint,
                    isSelected = isSelected
                ) {
                    PlaybackController.setManualQwenSpeaker(this, voice.speakerId)
                    Toast.makeText(this, "Selected ${voice.shortLabel}", Toast.LENGTH_SHORT).show()
                    dialog?.dismiss()
                }
            )
            listContainer.addView(spacer(6))
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("Pick Qwen3-TTS Voice")
            .setView(root)
            .setNeutralButton("Qwen Server") { _, _ -> showQwenServerDialog() }
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
    }

    private fun buildVoiceRow(
        title: String,
        meta: String,
        desc: String,
        isSelected: Boolean,
        onClick: () -> Unit
    ): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(
                if (isSelected) Color.parseColor("#2B261B") else cardElevated,
                dp(12),
                if (isSelected) accentColor else cardBorderColor
            )
            setOnClickListener { onClick() }

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(context).apply {
                text = if (isSelected) "✓  $title" else title
                setTextColor(if (isSelected) accentColor else textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            col.addView(TextView(context).apply {
                text = meta
                setTextColor(okColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            col.addView(TextView(context).apply {
                text = desc
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
            addView(col)

            addView(TextView(context).apply {
                text = if (isSelected) "Active" else "Select"
                setTextColor(if (isSelected) accentDarkColor else textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedRect(
                    if (isSelected) accentColor else cardColor,
                    dp(10),
                    if (isSelected) Color.TRANSPARENT else cardBorderColor
                )
            })
        }
    }

    private fun emptyVoiceHint(message: String): TextView = TextView(this).apply {
        text = message
        setTextColor(textSecondary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(10), dp(18), dp(10), dp(18))
    }

    private fun openSystemTtsSettings() {
        try {
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Open Android Settings → System → Languages → Text-to-speech to add HD voices.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun showVoicePacksDialog() {
        if (isDownloadingPack) {
            Toast.makeText(this, "A voice pack download is already running.", Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        container.addView(TextView(this).apply {
            text = "FAST INT8 packs are ~2–3x smaller and much faster on phones! Internet is only used once during download."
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

        val currentActivePackId = PlaybackController.state.value.activePackId
        val packsToShow = BookAudioEngine.voicePacks.filter { pack ->
            !pack.isLegacy || BookAudioEngine.isPackInstalled(this, pack.id)
        }

        for (pack in packsToShow) {
            val installed = BookAudioEngine.isPackInstalled(this, pack.id)
            val isActive = installed && currentActivePackId == pack.id &&
                PlaybackController.state.value.engineMode == EngineMode.KOKORO

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedRect(cardColor, dp(12), if (isActive) accentColor else cardBorderColor)
            }
            card.addView(TextView(this).apply {
                text = "${pack.name} (${pack.approxSizeLabel})"
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            })
            card.addView(TextView(this).apply {
                text = pack.description
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, dp(8))
            })

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

            if (installed) {
                val useBtn = Button(this).apply {
                    text = if (isActive) "Active ✓" else "Use Pack"
                    isAllCaps = false
                    isEnabled = !isActive
                    setOnClickListener {
                        PlaybackController.setActivePack(this@MainActivity, pack.id)
                        Toast.makeText(this@MainActivity, "Using ${pack.name}", Toast.LENGTH_SHORT).show()
                        dialog?.dismiss()
                    }
                }
                val delBtn = Button(this).apply {
                    text = "Delete"
                    isAllCaps = false
                    setOnClickListener {
                        uiScope.launch {
                            PlaybackController.sendAction(this@MainActivity, PlaybackController.ACTION_PAUSE)
                            BookAudioEngine.deletePack(this@MainActivity, pack.id)
                            val fallback = BookAudioEngine.bestInstalledPackId(this@MainActivity, null)
                            if (fallback != null) {
                                PlaybackController.setActivePack(this@MainActivity, fallback)
                            } else {
                                PlaybackController.setEngineMode(this@MainActivity, EngineMode.INSTANT_SYSTEM)
                            }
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
                                PlaybackController.setActivePack(this@MainActivity, pack.id)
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
            .setNeutralButton("Clear Cache") { _, _ ->
                val count = BookAudioEngine.clearCache(this)
                Toast.makeText(this, "Cleared $count cached WAV clips", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .create()
        dialog?.show()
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
