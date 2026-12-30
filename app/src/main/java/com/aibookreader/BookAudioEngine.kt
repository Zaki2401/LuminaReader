package com.aibookreader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.tts.Voice
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

enum class EngineMode(val id: String, val label: String) {
    KOKORO("kokoro", "Kokoro AI"),
    INSTANT_SYSTEM("system", "Instant Clear"),
    QWEN_SERVER("qwen", "Qwen3 AI");

    companion object {
        fun fromId(id: String?): EngineMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: INSTANT_SYSTEM
    }
}

data class QwenVoiceOption(
    val speakerId: String,
    val displayName: String,
    val accent: String,
    val gender: String,
    val styleHint: String
) {
    val shortLabel: String get() = "$displayName ($accent $gender)"
}

enum class AccentPreference(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    INDIAN("indian", "Indian"),
    AMERICAN("american", "American"),
    BRITISH("british", "British");

    companion object {
        fun fromId(id: String?): AccentPreference =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

data class BookChapter(
    val title: String,
    val chunks: List<String>
)

data class ParsedBook(
    val id: String,
    val title: String,
    val sampleText: String,
    val chapters: List<BookChapter>
) {
    val totalChunks: Int get() = chapters.sumOf { it.chunks.size }
}

data class VoicePack(
    val id: String,
    val name: String,
    val description: String,
    val approxSizeLabel: String,
    val url: String,
    val isMultilingual: Boolean,
    val isFastInt8: Boolean = false,
    val isLegacy: Boolean = false
)

data class KokoroVoiceOption(
    val sid: Int,
    val displayName: String,
    val rawId: String,
    val accent: String,   // "Indian", "American", "British", "Spanish", "French", "Italian", "Japanese", "Portuguese", "Chinese"
    val gender: String,   // "Female", "Male"
    val styleHint: String
) {
    val accentGroup: String
        get() = when (accent) {
            "Indian", "American", "British" -> accent
            else -> "Other"
        }

    val badgeLine: String get() = "$accent · $gender"
    val shortLabel: String get() = "$displayName ($accent $gender)"
    val detailLabel: String get() = "$displayName — $accent $gender · $styleHint"
}

data class SystemVoiceOption(
    val voiceId: String,
    val displayName: String,
    val accent: String,   // "Indian", "American", "British", "Other"
    val gender: String,   // "Female", "Male", "Neutral"
    val localeTag: String,
    val qualityLabel: String,
    val isNetworkRequired: Boolean
) {
    val shortLabel: String get() = "$displayName ($accent $gender)"
    val detailLabel: String get() {
        val net = if (isNetworkRequired) " · Online" else " · Offline"
        return "$displayName — $accent $gender · $qualityLabel$net"
    }
}

data class VoiceProfile(
    val genre: String,
    val toneDescription: String,
    val pace: Float,
    val systemPitch: Float,
    val prefersFemale: Boolean,
    val defaultAccent: AccentPreference,
    // Kokoro English (kokoro-en-v0_19 / kokoro-int8-en-v0_19)
    val enAmericanSid: Int,
    val enBritishSid: Int,
    // Kokoro Multilingual v1.0 (53 voices)
    val multiIndianSid: Int,
    val multiAmericanSid: Int,
    val multiBritishSid: Int
)

object BookAudioEngine {

    // Smaller chunks (~1 sentence) reduce first-audio latency on mobile CPUs.
    // Combined with a non-cancelling 4-chunk lookahead worker, narration stays smooth without overlap.
    private const val MAX_CHUNK_CHARS = 155
    private const val FIRST_CHUNK_SOFT_CAP = 110
    private const val PDF_PAGES_PER_CHAPTER = 12
    const val PREFETCH_AHEAD_COUNT = 4

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Volatile
    private var pdfBoxInitialized = false

    // Serializes native ONNX inference so live playback & background prefetch never collide
    private val ttsMutex = Mutex()

    @Volatile
    private var activeTts: OfflineTts? = null

    @Volatile
    private var activePackId: String? = null

    /**
     * Built-in Qwen3-TTS CustomVoice speakers (used via your free Google Colab / PC GPU server).
     * Downloaded chapters are stored permanently on your phone so you can listen 100% offline anytime!
     */
    val qwenVoices: List<QwenVoiceOption> = listOf(
        QwenVoiceOption("Ryan", "Ryan", "English", "Male", "Dynamic storyteller with strong rhythm"),
        QwenVoiceOption("Aiden", "Aiden", "American", "Male", "Warm, sunny American narrator"),
        QwenVoiceOption("Serena", "Serena", "Multilingual", "Female", "Warm, gentle & soothing narrator"),
        QwenVoiceOption("Vivian", "Vivian", "Multilingual", "Female", "Bright, confident & expressive"),
        QwenVoiceOption("Eric", "Eric", "Multilingual", "Male", "Lively, clear & engaging"),
        QwenVoiceOption("Dylan", "Dylan", "Multilingual", "Male", "Clear, natural & youthful"),
        QwenVoiceOption("Uncle_Fu", "Uncle Fu", "Multilingual", "Male", "Deep, mellow, seasoned storyteller"),
        QwenVoiceOption("Ono_Anna", "Anna", "Multilingual", "Female", "Light, playful & warm"),
        QwenVoiceOption("Sohee", "Sohee", "Multilingual", "Female", "Rich, warm emotional delivery")
    )

    fun qwenSpeakerForGenre(profile: VoiceProfile): String = when (profile.genre) {
        "Fantasy" -> "Ryan"
        "Sci-Fi" -> "Aiden"
        "Thriller / Mystery" -> "Uncle_Fu"
        "Horror" -> "Uncle_Fu"
        "Romance" -> "Serena"
        "Non-Fiction / Self-Help" -> "Aiden"
        "Biography / History" -> "Ryan"
        "Children's" -> "Vivian"
        else -> "Serena"
    }

    fun qwenInstructForGenre(profile: VoiceProfile): String = when (profile.genre) {
        "Fantasy" -> "Narrate like a rich, vivid audiobook storyteller with dramatic warmth and immersive pacing."
        "Sci-Fi" -> "Speak calmly, clearly, and crisply with subtle awe and steady futuristic poise."
        "Thriller / Mystery" -> "Speak in a low, tense, measured voice with quiet suspense and crisp pauses."
        "Horror" -> "Speak slowly and softly with eerie tension and haunting atmosphere."
        "Romance" -> "Speak warmly, softly, and expressively with tender, intimate emotion."
        "Non-Fiction / Self-Help" -> "Speak clearly, warmly, and encouragingly like a friendly mentor."
        "Biography / History" -> "Speak with grounded, thoughtful authority like a documentary narrator."
        "Children's" -> "Speak brightly, warmly, and playfully with joyful storytelling energy."
        else -> "Speak naturally and expressively like a polished audiobook narrator."
    }

    fun qwenVoiceOption(speakerId: String): QwenVoiceOption =
        qwenVoices.firstOrNull { it.speakerId.equals(speakerId, ignoreCase = true) } ?: qwenVoices.first()

    // ---- Free Qwen3-TTS GPU Server Client + Persistent Offline Chapter Downloads ----

    private val qwenClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun normalizeServerUrl(raw: String): String =
        raw.trim().trimEnd('/')

    private fun qwenChapterDir(context: Context, bookId: String, chapterIndex: Int, speaker: String): File {
        val safeSpeaker = speaker.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return File(context.filesDir, "downloaded_chapters/$bookId/ch_${chapterIndex}_$safeSpeaker")
    }

    fun qwenChunkFile(context: Context, bookId: String, chapterIndex: Int, chunkIndex: Int, speaker: String): File =
        File(qwenChapterDir(context, bookId, chapterIndex, speaker), "line_${chunkIndex}.wav")

    fun isQwenChunkDownloaded(context: Context, bookId: String, chapterIndex: Int, chunkIndex: Int, speaker: String): Boolean {
        val f = qwenChunkFile(context, bookId, chapterIndex, chunkIndex, speaker)
        return f.exists() && f.length() > 128
    }

    fun countQwenDownloadedChunks(context: Context, bookId: String, chapterIndex: Int, totalChunks: Int, speaker: String): Int {
        val dir = qwenChapterDir(context, bookId, chapterIndex, speaker)
        if (!dir.exists()) return 0
        var count = 0
        for (i in 0 until totalChunks) {
            val f = File(dir, "line_${i}.wav")
            if (f.exists() && f.length() > 128) count++
        }
        return count
    }

    fun deleteQwenChapterDownloads(context: Context, bookId: String, chapterIndex: Int, speaker: String): Int {
        val dir = qwenChapterDir(context, bookId, chapterIndex, speaker)
        if (!dir.exists()) return 0
        var count = 0
        dir.listFiles()?.forEach { if (it.delete()) count++ }
        dir.delete()
        return count
    }

    suspend fun testQwenServer(serverUrl: String): String = withContext(Dispatchers.IO) {
        val base = normalizeServerUrl(serverUrl)
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            error("Enter a valid URL starting with https:// or http://")
        }
        val t0 = System.currentTimeMillis()
        val req = Request.Builder().url("$base/health").get().build()
        qwenClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Server returned HTTP ${resp.code}. Make sure your Colab cell is running.")
            }
            val ms = System.currentTimeMillis() - t0
            val json = try { JSONObject(body) } catch (_: Exception) { null }
            val model = json?.optString("model", "Qwen3-TTS") ?: "Qwen3-TTS"
            val gpu = json?.optString("gpu", "GPU") ?: "GPU"
            "Connected! $model on $gpu (${ms} ms)"
        }
    }

    suspend fun synthesizeChunkQwen(
        context: Context,
        serverUrl: String,
        text: String,
        profile: VoiceProfile,
        speaker: String,
        bookId: String,
        chapterIndex: Int,
        chunkIndex: Int
    ): Pair<File, Boolean> = withContext(Dispatchers.IO) {
        val outFile = qwenChunkFile(context, bookId, chapterIndex, chunkIndex, speaker)
        if (outFile.exists() && outFile.length() > 128) {
            return@withContext outFile to true
        }

        val base = normalizeServerUrl(serverUrl)
        if (base.isBlank()) {
            error("No Qwen3 server URL set. Tap 'Qwen Server' and paste your Colab link.")
        }

        val payload = JSONObject().apply {
            put("text", text)
            put("speaker", speaker)
            put("language", "English")
            put("instruct", qwenInstructForGenre(profile))
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url("$base/tts")
            .post(payload.toRequestBody(mediaType))
            .build()

        outFile.parentFile?.mkdirs()
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")

        try {
            qwenClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string()?.take(180).orEmpty()
                    error("Qwen server HTTP ${resp.code}${if (err.isNotBlank()) ": $err" else ""}")
                }
                val bytes = resp.body?.bytes() ?: error("Empty audio response from Qwen server.")
                if (bytes.size <= 128) error("Invalid WAV returned from Qwen server.")
                tmpFile.writeBytes(bytes)
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            outFile to false
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }

    /**
     * Downloadable offline Kokoro-82M voice packs.
     * INT8 quantized packs are ~2-3x smaller & noticeably faster on Android CPUs.
     * Legacy FP32 packs remain listed if already downloaded so users never lose them.
     */
    val voicePacks: List<VoicePack> = listOf(
        VoicePack(
            id = "kokoro-int8-en-v0_19",
            name = "Kokoro English Fast (INT8 · 11 Voices)",
            description = "Recommended! ~2-3x faster on phones. Warm American & British narrators.",
            approxSizeLabel = "~103 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2",
            isMultilingual = false,
            isFastInt8 = true
        ),
        VoicePack(
            id = "kokoro-int8-multi-lang-v1_0",
            name = "Kokoro Multilingual Fast (INT8 · 53 Voices)",
            description = "Recommended! Named American, British, Indian/Hindi & world voices. Smaller & faster.",
            approxSizeLabel = "~132 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2",
            isMultilingual = true,
            isFastInt8 = true
        ),
        VoicePack(
            id = "kokoro-en-v0_19",
            name = "Kokoro English Studio (FP32 · 11 Voices)",
            description = "Full-size model (slower on budget phones). Kept for compatibility if already downloaded.",
            approxSizeLabel = "~305 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-en-v0_19.tar.bz2",
            isMultilingual = false,
            isLegacy = true
        ),
        VoicePack(
            id = "kokoro-multi-lang-v1_0",
            name = "Kokoro Multilingual Studio (FP32 · 53 Voices)",
            description = "Full-size model (slower on phones). Kept for compatibility if already downloaded.",
            approxSizeLabel = "~330 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2",
            isMultilingual = true,
            isLegacy = true
        )
    )

    /**
     * Exact speaker IDs bundled inside kokoro-en-v0_19 / kokoro-int8-en-v0_19 (0..10).
     */
    val englishVoices: List<KokoroVoiceOption> = listOf(
        KokoroVoiceOption(0, "Clara", "af", "American", "Female", "Smooth, balanced blend"),
        KokoroVoiceOption(1, "Bella", "af_bella", "American", "Female", "Warm, expressive storyteller"),
        KokoroVoiceOption(2, "Nicole", "af_nicole", "American", "Female", "Soft, intimate & gentle"),
        KokoroVoiceOption(3, "Sarah", "af_sarah", "American", "Female", "Clear, friendly & bright"),
        KokoroVoiceOption(4, "Sky", "af_sky", "American", "Female", "Lively, cheerful & youthful"),
        KokoroVoiceOption(5, "Adam", "am_adam", "American", "Male", "Steady, classic audiobook"),
        KokoroVoiceOption(6, "Michael", "am_michael", "American", "Male", "Calm, crisp & articulate"),
        KokoroVoiceOption(7, "Emma", "bf_emma", "British", "Female", "Polished, natural narrator"),
        KokoroVoiceOption(8, "Isabella", "bf_isabella", "British", "Female", "Gentle, literary elegance"),
        KokoroVoiceOption(9, "George", "bm_george", "British", "Male", "Rich, deep storyteller"),
        KokoroVoiceOption(10, "Lewis", "bm_lewis", "British", "Male", "Measured, suspenseful tone")
    )

    /**
     * Complete official speaker ID mapping (0..52) for kokoro-multi-lang-v1_0 / kokoro-int8-multi-lang-v1_0.
     * Note: Hindi voices (31-34) carry an Indian accent; they shine on Hindi/Hinglish.
     * For crystal-clear Indian English on English books, Instant Clear (en-IN) is even sharper & 0-lag!
     */
    val multilingualVoices: List<KokoroVoiceOption> = listOf(
        // American English Female (0..10)
        KokoroVoiceOption(0, "Alloy", "af_alloy", "American", "Female", "Clear, neutral & crisp"),
        KokoroVoiceOption(1, "Aoede", "af_aoede", "American", "Female", "Warm, melodic storyteller"),
        KokoroVoiceOption(2, "Bella", "af_bella", "American", "Female", "Warm, expressive & rich"),
        KokoroVoiceOption(3, "Heart", "af_heart", "American", "Female", "Signature natural narrator"),
        KokoroVoiceOption(4, "Jessica", "af_jessica", "American", "Female", "Friendly, conversational"),
        KokoroVoiceOption(5, "Kore", "af_kore", "American", "Female", "Balanced, calm & smooth"),
        KokoroVoiceOption(6, "Nicole", "af_nicole", "American", "Female", "Soft, intimate & whispered"),
        KokoroVoiceOption(7, "Nova", "af_nova", "American", "Female", "Bright, engaging clarity"),
        KokoroVoiceOption(8, "River", "af_river", "American", "Female", "Relaxed, flowing tone"),
        KokoroVoiceOption(9, "Sarah", "af_sarah", "American", "Female", "Clear, friendly guide"),
        KokoroVoiceOption(10, "Sky", "af_sky", "American", "Female", "Lively, playful warmth"),
        // American English Male (11..19)
        KokoroVoiceOption(11, "Adam", "am_adam", "American", "Male", "Steady, classic audiobook"),
        KokoroVoiceOption(12, "Echo", "am_echo", "American", "Male", "Smooth, resonant voice"),
        KokoroVoiceOption(13, "Eric", "am_eric", "American", "Male", "Clear, articulate narrator"),
        KokoroVoiceOption(14, "Fenrir", "am_fenrir", "American", "Male", "Bold, dramatic & deep"),
        KokoroVoiceOption(15, "Liam", "am_liam", "American", "Male", "Natural, warm & friendly"),
        KokoroVoiceOption(16, "Michael", "am_michael", "American", "Male", "Calm, crisp & steady"),
        KokoroVoiceOption(17, "Onyx", "am_onyx", "American", "Male", "Deep, authoritative tone"),
        KokoroVoiceOption(18, "Puck", "am_puck", "American", "Male", "Bright, energetic & lively"),
        KokoroVoiceOption(19, "Santa", "am_santa", "American", "Male", "Warm, jolly storyteller"),
        // British English Female (20..23)
        KokoroVoiceOption(20, "Alice", "bf_alice", "British", "Female", "Clear, refined diction"),
        KokoroVoiceOption(21, "Emma", "bf_emma", "British", "Female", "Polished, natural narrator"),
        KokoroVoiceOption(22, "Isabella", "bf_isabella", "British", "Female", "Gentle, literary warmth"),
        KokoroVoiceOption(23, "Lily", "bf_lily", "British", "Female", "Crisp, expressive voice"),
        // British English Male (24..27)
        KokoroVoiceOption(24, "Daniel", "bm_daniel", "British", "Male", "Calm, documentary style"),
        KokoroVoiceOption(25, "Fable", "bm_fable", "British", "Male", "Expressive storyteller"),
        KokoroVoiceOption(26, "George", "bm_george", "British", "Male", "Rich, deep classic voice"),
        KokoroVoiceOption(27, "Lewis", "bm_lewis", "British", "Male", "Measured, suspenseful tone"),
        // Spanish (28..29)
        KokoroVoiceOption(28, "Dora", "ef_dora", "Spanish", "Female", "Warm, natural Spanish"),
        KokoroVoiceOption(29, "Alex", "em_alex", "Spanish", "Male", "Clear, steady Spanish"),
        // French (30)
        KokoroVoiceOption(30, "Siwis", "ff_siwis", "French", "Female", "Smooth, elegant French"),
        // Indian / Hindi (31..34)
        KokoroVoiceOption(31, "Ananya (Alpha)", "hf_alpha", "Indian", "Female", "Hindi / Indian accent · Clear & gentle"),
        KokoroVoiceOption(32, "Kavya (Beta)", "hf_beta", "Indian", "Female", "Hindi / Indian accent · Warm & expressive"),
        KokoroVoiceOption(33, "Aarav (Omega)", "hm_omega", "Indian", "Male", "Hindi / Indian accent · Deep & steady"),
        KokoroVoiceOption(34, "Rohan (Psi)", "hm_psi", "Indian", "Male", "Hindi / Indian accent · Crisp & clear"),
        // Italian (35..36)
        KokoroVoiceOption(35, "Sara", "if_sara", "Italian", "Female", "Bright, melodic Italian"),
        KokoroVoiceOption(36, "Nicola", "im_nicola", "Italian", "Male", "Warm, classic Italian"),
        // Japanese (37..41)
        KokoroVoiceOption(37, "Sakura (Alpha)", "jf_alpha", "Japanese", "Female", "Clear, smooth Japanese"),
        KokoroVoiceOption(38, "Gongitsune", "jf_gongitsune", "Japanese", "Female", "Gentle storyteller Japanese"),
        KokoroVoiceOption(39, "Nezumi", "jf_nezumi", "Japanese", "Female", "Soft, light Japanese"),
        KokoroVoiceOption(40, "Tebukuro", "jf_tebukuro", "Japanese", "Female", "Warm, cozy Japanese"),
        KokoroVoiceOption(41, "Kumo", "jm_kumo", "Japanese", "Male", "Calm, steady Japanese"),
        // Portuguese (42..44)
        KokoroVoiceOption(42, "Dora", "pf_dora", "Portuguese", "Female", "Warm Brazilian Portuguese"),
        KokoroVoiceOption(43, "Alex", "pm_alex", "Portuguese", "Male", "Clear Brazilian Portuguese"),
        KokoroVoiceOption(44, "Santa", "pm_santa", "Portuguese", "Male", "Friendly Brazilian Portuguese"),
        // Chinese (45..52)
        KokoroVoiceOption(45, "Xiaobei", "zf_xiaobei", "Chinese", "Female", "Bright Mandarin Chinese"),
        KokoroVoiceOption(46, "Xiaoni", "zf_xiaoni", "Chinese", "Female", "Gentle Mandarin Chinese"),
        KokoroVoiceOption(47, "Xiaoxiao", "zf_xiaoxiao", "Chinese", "Female", "Natural Mandarin Chinese"),
        KokoroVoiceOption(48, "Xiaoyi", "zf_xiaoyi", "Chinese", "Female", "Warm Mandarin Chinese"),
        KokoroVoiceOption(49, "Yunjian", "zm_yunjian", "Chinese", "Male", "Dynamic Mandarin Chinese"),
        KokoroVoiceOption(50, "Yunxi", "zm_yunxi", "Chinese", "Male", "Clear Mandarin Chinese"),
        KokoroVoiceOption(51, "Yunxia", "zm_yunxia", "Chinese", "Male", "Youthful Mandarin Chinese"),
        KokoroVoiceOption(52, "Yunyang", "zm_yunyang", "Chinese", "Male", "News-style Mandarin Chinese")
    )

    /**
     * Automatic genre-to-voice mapping with dedicated Indian, American & British presets.
     */
    val genreProfiles: List<VoiceProfile> = listOf(
        VoiceProfile(
            genre = "Fantasy",
            toneDescription = "Rich storyteller with vivid pacing",
            pace = 0.96f,
            systemPitch = 0.95f,
            prefersFemale = false,
            defaultAccent = AccentPreference.BRITISH,
            enAmericanSid = 5,   // Adam
            enBritishSid = 9,    // George
            multiIndianSid = 33, // Aarav (Omega)
            multiAmericanSid = 14, // Fenrir
            multiBritishSid = 26 // George
        ),
        VoiceProfile(
            genre = "Sci-Fi",
            toneDescription = "Calm, crisp narrator with steady clarity",
            pace = 0.99f,
            systemPitch = 1.0f,
            prefersFemale = false,
            defaultAccent = AccentPreference.AMERICAN,
            enAmericanSid = 6,   // Michael
            enBritishSid = 10,   // Lewis
            multiIndianSid = 34, // Rohan (Psi)
            multiAmericanSid = 17, // Onyx
            multiBritishSid = 24 // Daniel
        ),
        VoiceProfile(
            genre = "Thriller / Mystery",
            toneDescription = "Deep, tense, measured narrator",
            pace = 0.93f,
            systemPitch = 0.91f,
            prefersFemale = false,
            defaultAccent = AccentPreference.BRITISH,
            enAmericanSid = 5,   // Adam
            enBritishSid = 10,   // Lewis
            multiIndianSid = 33, // Aarav (Omega)
            multiAmericanSid = 17, // Onyx
            multiBritishSid = 27 // Lewis
        ),
        VoiceProfile(
            genre = "Horror",
            toneDescription = "Slow, eerie, atmospheric storyteller",
            pace = 0.89f,
            systemPitch = 0.87f,
            prefersFemale = false,
            defaultAccent = AccentPreference.BRITISH,
            enAmericanSid = 5,   // Adam
            enBritishSid = 10,   // Lewis
            multiIndianSid = 33, // Aarav (Omega)
            multiAmericanSid = 14, // Fenrir
            multiBritishSid = 27 // Lewis
        ),
        VoiceProfile(
            genre = "Romance",
            toneDescription = "Warm, expressive, intimate cadence",
            pace = 0.95f,
            systemPitch = 1.04f,
            prefersFemale = true,
            defaultAccent = AccentPreference.AMERICAN,
            enAmericanSid = 1,   // Bella
            enBritishSid = 8,    // Isabella
            multiIndianSid = 32, // Kavya (Beta)
            multiAmericanSid = 3, // Heart
            multiBritishSid = 22 // Isabella
        ),
        VoiceProfile(
            genre = "Non-Fiction / Self-Help",
            toneDescription = "Clear, friendly conversational guide",
            pace = 1.02f,
            systemPitch = 1.01f,
            prefersFemale = true,
            defaultAccent = AccentPreference.AMERICAN,
            enAmericanSid = 3,   // Sarah
            enBritishSid = 7,    // Emma
            multiIndianSid = 31, // Ananya (Alpha)
            multiAmericanSid = 9, // Sarah
            multiBritishSid = 21 // Emma
        ),
        VoiceProfile(
            genre = "Biography / History",
            toneDescription = "Grounded documentary storyteller",
            pace = 0.96f,
            systemPitch = 0.94f,
            prefersFemale = false,
            defaultAccent = AccentPreference.BRITISH,
            enAmericanSid = 6,   // Michael
            enBritishSid = 9,    // George
            multiIndianSid = 33, // Aarav (Omega)
            multiAmericanSid = 11, // Adam
            multiBritishSid = 26 // George
        ),
        VoiceProfile(
            genre = "Children's",
            toneDescription = "Bright, playful, lively warmth",
            pace = 0.97f,
            systemPitch = 1.08f,
            prefersFemale = true,
            defaultAccent = AccentPreference.AMERICAN,
            enAmericanSid = 4,   // Sky
            enBritishSid = 7,    // Emma
            multiIndianSid = 32, // Kavya (Beta)
            multiAmericanSid = 10, // Sky
            multiBritishSid = 23 // Lily
        ),
        VoiceProfile(
            genre = "General Fiction",
            toneDescription = "Polished, natural audiobook narrator",
            pace = 0.98f,
            systemPitch = 1.0f,
            prefersFemale = true,
            defaultAccent = AccentPreference.AMERICAN,
            enAmericanSid = 1,   // Bella
            enBritishSid = 7,    // Emma
            multiIndianSid = 31, // Ananya (Alpha)
            multiAmericanSid = 1, // Aoede
            multiBritishSid = 21 // Emma
        )
    )

    fun profileForGenre(genre: String): VoiceProfile {
        return genreProfiles.firstOrNull { it.genre.equals(genre, ignoreCase = true) }
            ?: genreProfiles.first { it.genre == "General Fiction" }
    }

    fun voicePackById(packId: String): VoicePack {
        return voicePacks.firstOrNull { it.id == packId } ?: voicePacks.first()
    }

    fun kokoroVoicesForPack(pack: VoicePack): List<KokoroVoiceOption> =
        if (pack.isMultilingual) multilingualVoices else englishVoices

    fun resolveKokoroSpeakerId(
        pack: VoicePack,
        profile: VoiceProfile,
        accent: AccentPreference,
        manualSid: Int?
    ): Int {
        val validVoices = kokoroVoicesForPack(pack)
        if (manualSid != null && validVoices.any { it.sid == manualSid }) {
            return manualSid
        }
        val effectiveAccent = if (accent == AccentPreference.AUTO) profile.defaultAccent else accent
        return if (pack.isMultilingual) {
            when (effectiveAccent) {
                AccentPreference.INDIAN -> profile.multiIndianSid
                AccentPreference.AMERICAN -> profile.multiAmericanSid
                AccentPreference.BRITISH -> profile.multiBritishSid
                AccentPreference.AUTO -> profile.multiAmericanSid
            }
        } else {
            // English-only Kokoro v0.19 has American & British voices
            when (effectiveAccent) {
                AccentPreference.BRITISH -> profile.enBritishSid
                else -> profile.enAmericanSid
            }
        }
    }

    fun kokoroVoiceOption(pack: VoicePack, sid: Int): KokoroVoiceOption? =
        kokoroVoicesForPack(pack).firstOrNull { it.sid == sid }

    fun voiceLabelFor(pack: VoicePack, sid: Int): String =
        kokoroVoiceOption(pack, sid)?.shortLabel ?: "Voice $sid"

    // ---- Friendly Naming & Ranking for Built-in Instant Clear Android TTS Voices ----

    private val indianFemaleNames = listOf("Meera", "Ananya", "Priya", "Kavya", "Diya", "Nisha", "Sana", "Riya")
    private val indianMaleNames = listOf("Arjun", "Aarav", "Vikram", "Rohan", "Kabir", "Dev", "Nikhil", "Siddharth")
    private val americanFemaleNames = listOf("Aria", "Maya", "Grace", "Chloe", "Hannah", "Claire", "Elena", "Zoe")
    private val americanMaleNames = listOf("Noah", "Lucas", "Ethan", "Mason", "Logan", "Owen", "Caleb", "Ryan")
    private val britishFemaleNames = listOf("Charlotte", "Olivia", "Amelia", "Sophie", "Emily", "Eleanor")
    private val britishMaleNames = listOf("Arthur", "Oliver", "James", "Henry", "Edward", "William")

    fun buildSystemVoiceOptions(rawVoices: Collection<Voice>): List<SystemVoiceOption> {
        val counters = mutableMapOf<String, Int>()

        val relevant = rawVoices.filter { v ->
            val lang = v.locale?.language?.lowercase(Locale.US).orEmpty()
            val country = v.locale?.country?.uppercase(Locale.US).orEmpty()
            lang == "en" || (lang == "hi" && country == "IN")
        }.sortedWith(
            compareBy<Voice>(
                {
                    val l = it.locale?.language?.lowercase(Locale.US).orEmpty()
                    val c = it.locale?.country?.uppercase(Locale.US).orEmpty()
                    when {
                        l == "en" && c == "IN" -> 0
                        l == "en" && c == "US" -> 1
                        l == "en" && c == "GB" -> 2
                        l == "en" -> 3
                        else -> 4
                    }
                },
                { it.isNetworkConnectionRequired },
                { -it.quality },
                { it.name }
            )
        )

        return relevant.map { voice ->
            val lang = voice.locale?.language?.lowercase(Locale.US).orEmpty()
            val country = voice.locale?.country?.uppercase(Locale.US).orEmpty()
            val accent = when {
                country == "IN" -> if (lang == "hi") "Indian (Hindi)" else "Indian"
                country == "US" -> "American"
                country == "GB" -> "British"
                else -> voice.locale?.displayCountry?.ifBlank { "English" } ?: "English"
            }

            val lowerName = voice.name.lowercase(Locale.US)
            val gender = inferGender(voice)
            val bucketKey = "$accent|$gender"
            val idx = counters.getOrDefault(bucketKey, 0)
            counters[bucketKey] = idx + 1

            val friendlyBase = when {
                country == "IN" && gender == "Female" -> indianFemaleNames.getOrElse(idx) { "Indian Voice ${idx + 1}" }
                country == "IN" && gender == "Male" -> indianMaleNames.getOrElse(idx) { "Indian Voice ${idx + 1}" }
                country == "US" && gender == "Female" -> americanFemaleNames.getOrElse(idx) { "US Voice ${idx + 1}" }
                country == "US" && gender == "Male" -> americanMaleNames.getOrElse(idx) { "US Voice ${idx + 1}" }
                country == "GB" && gender == "Female" -> britishFemaleNames.getOrElse(idx) { "UK Voice ${idx + 1}" }
                country == "GB" && gender == "Male" -> britishMaleNames.getOrElse(idx) { "UK Voice ${idx + 1}" }
                else -> "Narrator ${idx + 1}"
            }

            val styleSuffix = when {
                lowerName.contains("local") -> "Offline HD"
                voice.quality >= Voice.QUALITY_VERY_HIGH -> "Studio HD"
                voice.quality >= Voice.QUALITY_HIGH -> "Clear HD"
                else -> "Standard"
            }

            SystemVoiceOption(
                voiceId = voice.name,
                displayName = friendlyBase,
                accent = accent,
                gender = gender,
                localeTag = voice.locale?.toLanguageTag() ?: "en-US",
                qualityLabel = styleSuffix,
                isNetworkRequired = voice.isNetworkConnectionRequired
            )
        }
    }

    private fun inferGender(voice: Voice): String {
        val features = try { voice.features?.map { it.lowercase(Locale.US) } ?: emptyList() } catch (_: Exception) { emptyList() }
        val name = voice.name.lowercase(Locale.US)
        if (features.any { it.contains("female") } || name.contains("female")) return "Female"
        if (features.any { it.contains("male") } || name.contains("male")) return "Male"

        // Common Google TTS voice code hints (e.g., en-in-x-enc, end, ene, ahp, ahd, en-us-x-sfg, tpd)
        val femaleHints = listOf("-enc-", "-ene-", "-ahp-", "-sfg-", "-tpf-", "-iom-", "-fis-", "-gba-", "-gbc-", "-rjs-")
        val maleHints = listOf("-end-", "-ahd-", "-enc-network", "-tpd-", "-tpc-", "-iol-", "-gbb-", "-gbd-", "-sfb-")
        val padded = "$name-"
        return when {
            femaleHints.any { padded.contains(it) } -> "Female"
            maleHints.any { padded.contains(it) } -> "Male"
            else -> if (kotlin.math.abs(name.hashCode()) % 2 == 0) "Female" else "Male"
        }
    }

    fun pickSystemVoiceForProfile(
        options: List<SystemVoiceOption>,
        profile: VoiceProfile,
        accent: AccentPreference,
        manualVoiceId: String?
    ): SystemVoiceOption? {
        if (options.isEmpty()) return null
        if (!manualVoiceId.isNullOrBlank()) {
            options.firstOrNull { it.voiceId == manualVoiceId }?.let { return it }
        }
        val effectiveAccent = if (accent == AccentPreference.AUTO) profile.defaultAccent else accent
        val targetAccent = when (effectiveAccent) {
            AccentPreference.INDIAN -> "Indian"
            AccentPreference.AMERICAN -> "American"
            AccentPreference.BRITISH -> "British"
            AccentPreference.AUTO -> "American"
        }
        val targetGender = if (profile.prefersFemale) "Female" else "Male"

        return options.firstOrNull { it.accent == targetAccent && it.gender == targetGender && !it.isNetworkRequired }
            ?: options.firstOrNull { it.accent == targetAccent && !it.isNetworkRequired }
            ?: options.firstOrNull { it.accent == targetAccent && it.gender == targetGender }
            ?: options.firstOrNull { it.accent == targetAccent }
            ?: options.firstOrNull { !it.isNetworkRequired && it.gender == targetGender }
            ?: options.firstOrNull { !it.isNetworkRequired }
            ?: options.first()
    }

    // ---- Voice Pack Storage, Download & Extraction (only network code in the app) ----

    private fun packsRootDir(context: Context): File =
        File(context.filesDir, "voice_packs").apply { mkdirs() }

    fun packDir(context: Context, packId: String): File =
        File(packsRootDir(context), packId)

    fun isPackInstalled(context: Context, packId: String): Boolean {
        val dir = packDir(context, packId)
        if (!dir.exists() || !dir.isDirectory) return false
        val hasModel = findFile(dir, "model.int8.onnx") != null || findFile(dir, "model.onnx") != null
        val hasVoices = findFile(dir, "voices.bin") != null
        val hasTokens = findFile(dir, "tokens.txt") != null
        return hasModel && hasVoices && hasTokens
    }

    fun installedPackIds(context: Context): List<String> =
        voicePacks.filter { isPackInstalled(context, it.id) }.map { it.id }

    fun bestInstalledPackId(context: Context, preferredPackId: String?): String? {
        if (!preferredPackId.isNullOrBlank() && isPackInstalled(context, preferredPackId)) {
            return preferredPackId
        }
        val installed = installedPackIds(context)
        // Prefer fast INT8 multilingual, then INT8 English, then anything installed
        return installed.firstOrNull { it == "kokoro-int8-multi-lang-v1_0" }
            ?: installed.firstOrNull { it == "kokoro-int8-en-v0_19" }
            ?: installed.firstOrNull()
    }

    suspend fun downloadAndInstallPack(
        context: Context,
        pack: VoicePack,
        onProgress: (status: String, percent: Int) -> Unit
    ): Unit = withContext(Dispatchers.IO) {
        val root = packsRootDir(context)
        val tempArchive = File(root, "${pack.id}.tar.bz2.part")
        val stagingDir = File(root, "${pack.id}.staging")
        val finalDir = packDir(context, pack.id)

        try {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            onProgress("Connecting to voice pack server…", 0)
            val request = Request.Builder().url(pack.url).build()
            downloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("Download failed (HTTP ${response.code}). Check internet and try again.")
                }
                val body = response.body ?: error("Empty download response.")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(tempArchive).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read

                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
                            } else {
                                0
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                val mb = downloaded / (1024.0 * 1024.0)
                                val label = if (totalBytes > 0) {
                                    val totalMb = totalBytes / (1024.0 * 1024.0)
                                    String.format(Locale.US, "Downloading… %.1f / %.1f MB", mb, totalMb)
                                } else {
                                    String.format(Locale.US, "Downloading… %.1f MB", mb)
                                }
                                onProgress(label, pct)
                            }
                        }
                    }
                }
            }

            onProgress("Extracting voice pack offline…", 99)
            extractTarBz2(tempArchive, stagingDir)
            tempArchive.delete()

            val ok = (findFile(stagingDir, "model.int8.onnx") != null || findFile(stagingDir, "model.onnx") != null) &&
                findFile(stagingDir, "voices.bin") != null &&
                findFile(stagingDir, "tokens.txt") != null
            if (!ok) {
                error("Voice pack archive is missing required model files.")
            }

            ttsMutex.withLock {
                if (activePackId == pack.id) {
                    activeTts?.release()
                    activeTts = null
                    activePackId = null
                }
            }

            if (finalDir.exists()) finalDir.deleteRecursively()
            if (!stagingDir.renameTo(finalDir)) {
                stagingDir.copyRecursively(finalDir, overwrite = true)
                stagingDir.deleteRecursively()
            }

            onProgress("Voice pack ready for 100% offline use!", 100)
        } catch (e: Exception) {
            tempArchive.delete()
            stagingDir.deleteRecursively()
            throw e
        }
    }

    suspend fun deletePack(context: Context, packId: String) = withContext(Dispatchers.IO) {
        ttsMutex.withLock {
            if (activePackId == packId) {
                activeTts?.release()
                activeTts = null
                activePackId = null
            }
        }
        val dir = packDir(context, packId)
        if (dir.exists()) dir.deleteRecursively()
        clearCache(context)
    }

    private fun extractTarBz2(archiveFile: File, targetDir: File) {
        val targetCanonical = targetDir.canonicalPath + File.separator
        BufferedInputStream(FileInputStream(archiveFile), 32 * 1024).use { buffered ->
            BZip2CompressorInputStream(buffered, true).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    var entry = tarIn.nextEntry
                    while (entry != null) {
                        val rawName = entry.name.replace('\\', '/').removePrefix("./").trimStart('/')
                        val stripped = rawName.substringAfter('/', rawName)
                        if (stripped.isNotBlank() && !stripped.endsWith("/")) {
                            val outFile = File(targetDir, stripped)
                            if (!outFile.canonicalPath.startsWith(targetCanonical)) {
                                error("Unsafe archive entry path detected: $rawName")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { out ->
                                    tarIn.copyTo(out, bufferSize = 32 * 1024)
                                }
                            }
                        } else if (entry.isDirectory && stripped.isNotBlank()) {
                            val dir = File(targetDir, stripped)
                            if (dir.canonicalPath.startsWith(targetCanonical)) dir.mkdirs()
                        }
                        entry = tarIn.nextEntry
                    }
                }
            }
        }
    }

    // ---- 100% Offline Kokoro-82M Neural Speech Synthesis ----

    private fun ensureEngineLoadedLocked(context: Context, pack: VoicePack): OfflineTts {
        val existing = activeTts
        if (existing != null && activePackId == pack.id) return existing

        activeTts?.release()
        activeTts = null
        activePackId = null

        val dir = packDir(context, pack.id)
        if (!isPackInstalled(context, pack.id)) {
            error("Voice pack '${pack.name}' is not downloaded yet. Tap Voice Packs to download it once.")
        }

        val modelFile = findFile(dir, "model.int8.onnx")
            ?: findFile(dir, "model.onnx")
            ?: error("Missing model.onnx in ${pack.id}")
        val voicesFile = findFile(dir, "voices.bin") ?: error("Missing voices.bin in ${pack.id}")
        val tokensFile = findFile(dir, "tokens.txt") ?: error("Missing tokens.txt in ${pack.id}")
        val espeakDir = findDir(dir, "espeak-ng-data")?.absolutePath.orEmpty()
        val dictDir = findDir(dir, "dict")?.absolutePath.orEmpty()

        val lexicons = dir.walkTopDown()
            .filter { it.isFile && it.name.startsWith("lexicon") && it.name.endsWith(".txt") }
            .map { it.absolutePath }
            .sorted()
            .joinToString(",")

        val kokoroConfig = OfflineTtsKokoroModelConfig(
            model = modelFile.absolutePath,
            voices = voicesFile.absolutePath,
            tokens = tokensFile.absolutePath,
            dataDir = espeakDir,
            lexicon = lexicons,
            lang = if (pack.isMultilingual) "" else "en-us",
            dictDir = dictDir,
            lengthScale = 1.0f
        )

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val ttsConfig = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = kokoroConfig,
                numThreads = threads,
                debug = false,
                provider = "cpu"
            ),
            maxNumSentences = 1
        )

        val engine = OfflineTts(assetManager = null, config = ttsConfig)
        activeTts = engine
        activePackId = pack.id
        return engine
    }

    /**
     * Pre-warms the Kokoro ONNX model in the background so tapping Play starts fast.
     */
    suspend fun warmUpEngine(context: Context, packId: String) = withContext(Dispatchers.IO) {
        if (!isPackInstalled(context, packId)) return@withContext
        val pack = voicePackById(packId)
        ttsMutex.withLock {
            ensureEngineLoadedLocked(context, pack)
        }
    }

    fun isCachedChunk(
        context: Context,
        text: String,
        profile: VoiceProfile,
        packId: String,
        resolvedSid: Int
    ): Boolean {
        val cacheFile = chunkCacheFile(context, text, profile, packId, resolvedSid)
        return cacheFile.exists() && cacheFile.length() > 128
    }

    fun getCachedChunkFile(
        context: Context,
        text: String,
        profile: VoiceProfile,
        packId: String,
        resolvedSid: Int
    ): File? {
        val cacheFile = chunkCacheFile(context, text, profile, packId, resolvedSid)
        return if (cacheFile.exists() && cacheFile.length() > 128) cacheFile else null
    }

    private fun chunkCacheFile(
        context: Context,
        text: String,
        profile: VoiceProfile,
        packId: String,
        resolvedSid: Int
    ): File {
        val cacheDir = File(context.cacheDir, "tts_cache").apply { mkdirs() }
        val cacheKey = sha256("kokoro2|$packId|$resolvedSid|${profile.pace}|$text")
        return File(cacheDir, "$cacheKey.wav")
    }

    /**
     * Generates a natural offline WAV clip using the installed Kokoro-82M model.
     * Uses atomic temp-file writes so interrupted synthesis never leaves corrupt audio.
     * Returns Pair(audioFile, wasFromCache).
     */
    suspend fun synthesizeChunkOffline(
        context: Context,
        text: String,
        profile: VoiceProfile,
        packId: String,
        resolvedSid: Int
    ): Pair<File, Boolean> = withContext(Dispatchers.IO) {
        val pack = voicePackById(packId)
        val outFile = chunkCacheFile(context, text, profile, pack.id, resolvedSid)

        if (outFile.exists() && outFile.length() > 128) {
            return@withContext outFile to true
        }

        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")

        ttsMutex.withLock {
            // Re-check cache in case prefetch finished while waiting for mutex
            if (outFile.exists() && outFile.length() > 128) {
                return@withLock outFile to true
            }

            val engine = ensureEngineLoadedLocked(context, pack)
            val audio = engine.generate(
                text = text,
                sid = resolvedSid,
                speed = profile.pace.coerceIn(0.75f, 1.25f)
            )
            if (audio.samples.isEmpty()) {
                error("Offline voice engine produced empty audio for this sentence.")
            }

            try {
                if (tmpFile.exists()) tmpFile.delete()
                val saved = try {
                    audio.save(tmpFile.absolutePath)
                } catch (_: Exception) {
                    false
                }
                if (!saved || !tmpFile.exists() || tmpFile.length() <= 44) {
                    tmpFile.writeBytes(floatsToWav(audio.samples, audio.sampleRate))
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
            outFile to false
        }
    }

    fun releaseTts() {
        try {
            activeTts?.release()
        } catch (_: Exception) {}
        activeTts = null
        activePackId = null
    }

    fun clearCache(context: Context): Int {
        val dir = File(context.cacheDir, "tts_cache")
        if (!dir.exists()) return 0
        var count = 0
        dir.listFiles()?.forEach {
            if (it.delete()) count++
        }
        return count
    }

    // ---- 100% Offline EPUB / PDF Parsing & Genre Detection ----

    fun getDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "book"
    }

    suspend fun parseBook(context: Context, uri: Uri): ParsedBook = withContext(Dispatchers.IO) {
        val fileName = getDisplayName(context, uri)
        val mime = context.contentResolver.getType(uri)?.lowercase(Locale.US).orEmpty()
        val lowerName = fileName.lowercase(Locale.US)

        when {
            lowerName.endsWith(".epub") || mime.contains("epub") -> parseEpub(context, uri, fileName)
            lowerName.endsWith(".pdf") || mime.contains("pdf") -> parsePdf(context, uri, fileName)
            else -> error("Unsupported file type ($fileName). Please select an EPUB or PDF file.")
        }
    }

    private fun parseEpub(context: Context, uri: Uri, fileName: String): ParsedBook {
        val textExtensions = setOf("xml", "opf", "ncx", "xhtml", "html", "htm")
        val entries = LinkedHashMap<String, ByteArray>()

        context.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val normPath = entry.name.replace('\\', '/').trimStart('/')
                        val ext = normPath.substringAfterLast('.', "").lowercase(Locale.US)
                        if (ext in textExtensions) {
                            entries[normPath] = readAllBytes(zis)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: error("Could not open EPUB file.")

        if (entries.isEmpty()) error("EPUB archive contains no readable text files.")

        var opfPath: String? = null
        val containerBytes = entries.entries.firstOrNull {
            it.key.equals("META-INF/container.xml", ignoreCase = true)
        }?.value
        if (containerBytes != null) {
            opfPath = parseContainerOpfPath(String(containerBytes, Charsets.UTF_8))
        }
        if (opfPath == null || !entries.containsKey(opfPath)) {
            opfPath = entries.keys.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
        }

        var bookTitle = fileName.substringBeforeLast('.')
        val orderedChapterPaths = mutableListOf<String>()
        val tocTitlesByPath = LinkedHashMap<String, String>()
        var navPathToSkip: String? = null

        if (opfPath != null && entries.containsKey(opfPath)) {
            val opfDir = opfPath.substringBeforeLast('/', "")
            val opfXml = String(entries[opfPath]!!, Charsets.UTF_8)
            val parsedOpf = parseOpf(opfXml)
            if (!parsedOpf.title.isNullOrBlank()) bookTitle = parsedOpf.title.trim()

            // 1) Parse EPUB 3 nav.xhtml Table of Contents (highest priority official chapter names)
            if (!parsedOpf.navHref.isNullOrBlank()) {
                val navDecoded = safeUrlDecode(parsedOpf.navHref.substringBefore('#'))
                val navResolved = resolvePath(opfDir, navDecoded)
                val navKey = findEntryKey(entries.keys, navResolved, navDecoded)
                if (navKey != null) {
                    navPathToSkip = navKey
                    val navDir = navKey.substringBeforeLast('/', "")
                    val navXml = String(entries[navKey]!!, Charsets.UTF_8)
                    val navMap = parseEpub3NavTitles(navXml, navDir, entries.keys)
                    for ((k, v) in navMap) {
                        tocTitlesByPath.putIfAbsent(k, v)
                    }
                }
            }

            // 2) Parse EPUB 2 toc.ncx Table of Contents
            val ncxHref = parsedOpf.ncxHref
            val ncxKey = if (!ncxHref.isNullOrBlank()) {
                val dec = safeUrlDecode(ncxHref.substringBefore('#'))
                findEntryKey(entries.keys, resolvePath(opfDir, dec), dec)
            } else {
                entries.keys.firstOrNull { it.endsWith(".ncx", ignoreCase = true) }
            }
            if (ncxKey != null) {
                val ncxDir = ncxKey.substringBeforeLast('/', "")
                val ncxXml = String(entries[ncxKey]!!, Charsets.UTF_8)
                val ncxMap = parseNcxTitles(ncxXml, ncxDir, entries.keys)
                for ((k, v) in ncxMap) {
                    tocTitlesByPath.putIfAbsent(k, v)
                }
            }

            for (idRef in parsedOpf.spineIds) {
                val href = parsedOpf.manifest[idRef] ?: continue
                val cleanHref = safeUrlDecode(href.substringBefore('#'))
                val resolved = resolvePath(opfDir, cleanHref)
                val matchKey = findEntryKey(entries.keys, resolved, cleanHref)
                if (matchKey != null && matchKey !in orderedChapterPaths) {
                    orderedChapterPaths.add(matchKey)
                }
            }
        } else {
            // Fallback: still read any toc.ncx inside the archive even if OPF is missing
            val ncxKey = entries.keys.firstOrNull { it.endsWith(".ncx", ignoreCase = true) }
            if (ncxKey != null) {
                val ncxDir = ncxKey.substringBeforeLast('/', "")
                val ncxXml = String(entries[ncxKey]!!, Charsets.UTF_8)
                tocTitlesByPath.putAll(parseNcxTitles(ncxXml, ncxDir, entries.keys))
            }
        }

        if (orderedChapterPaths.isEmpty()) {
            orderedChapterPaths.addAll(
                entries.keys
                    .filter {
                        val l = it.lowercase(Locale.US)
                        (l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")) &&
                            !l.contains("toc.") && !l.contains("nav.")
                    }
                    .sorted()
            )
        }

        val chapters = mutableListOf<BookChapter>()
        val sampleBuilder = StringBuilder()

        for (path in orderedChapterPaths) {
            // Skip pure navigation document if other chapters exist
            if (path == navPathToSkip && orderedChapterPaths.size > 1) continue

            val rawHtml = String(entries[path] ?: continue, Charsets.UTF_8)
            val cleanText = cleanText(htmlToText(rawHtml))
            if (cleanText.length < 40) continue

            if (sampleBuilder.length < 10000) {
                sampleBuilder.append(cleanText.take(10000 - sampleBuilder.length)).append('\n')
            }

            val chunks = chunkBySentences(cleanText)
            if (chunks.isNotEmpty()) {
                val tocTitle = tocTitlesByPath[path]?.let { cleanChapterTitle(it) }
                val headingTitle = extractBestChapterHeading(rawHtml, bookTitle)?.let { cleanChapterTitle(it) }
                val title = when {
                    !tocTitle.isNullOrBlank() -> tocTitle
                    !headingTitle.isNullOrBlank() -> headingTitle
                    else -> "Chapter ${chapters.size + 1}"
                }
                chapters.add(BookChapter(title = title, chunks = chunks))
            }
        }

        if (chapters.isEmpty()) error("No readable chapters were found inside this EPUB.")

        val id = sha256("epub2|$bookTitle|${chapters.size}|${chapters.first().chunks.firstOrNull().orEmpty()}").take(16)
        return ParsedBook(
            id = id,
            title = bookTitle,
            sampleText = sampleBuilder.toString(),
            chapters = chapters
        )
    }

    private fun parsePdf(context: Context, uri: Uri, fileName: String): ParsedBook {
        if (!pdfBoxInitialized) {
            PDFBoxResourceLoader.init(context.applicationContext)
            pdfBoxInitialized = true
        }

        val chapters = mutableListOf<BookChapter>()
        val sampleBuilder = StringBuilder()
        var bookTitle = fileName.substringBeforeLast('.')

        context.contentResolver.openInputStream(uri)?.use { stream ->
            PDDocument.load(stream).use { doc ->
                val pageCount = doc.numberOfPages
                if (pageCount <= 0) error("This PDF has no pages.")

                val metaTitle = try { doc.documentInformation?.title?.trim() } catch (_: Exception) { null }
                if (!metaTitle.isNullOrBlank() && metaTitle.length in 2..120 && !metaTitle.equals("untitled", true)) {
                    bookTitle = metaTitle
                }

                val stripper = PDFTextStripper()

                // 1) Prefer real embedded PDF Bookmarks / Table of Contents
                val outlineEntries = extractPdfOutlineChapters(doc, pageCount)
                if (outlineEntries.size >= 2) {
                    val firstStart = outlineEntries.first().first
                    if (firstStart > 1) {
                        val openingText = extractPdfPageRange(doc, stripper, 1, firstStart - 1)
                        if (openingText.length >= 25) {
                            if (sampleBuilder.length < 10000) {
                                sampleBuilder.append(openingText.take(10000 - sampleBuilder.length)).append('\n')
                            }
                            val chunks = chunkBySentences(openingText)
                            if (chunks.isNotEmpty()) {
                                chapters.add(BookChapter(title = "Opening (Pages 1–${firstStart - 1})", chunks = chunks))
                            }
                        }
                    }

                    for (i in outlineEntries.indices) {
                        val (startPage, rawTitle) = outlineEntries[i]
                        val endPage = if (i + 1 < outlineEntries.size) {
                            (outlineEntries[i + 1].first - 1).coerceAtLeast(startPage)
                        } else {
                            pageCount
                        }
                        val cleaned = extractPdfPageRange(doc, stripper, startPage, endPage)
                        if (cleaned.length >= 25) {
                            if (sampleBuilder.length < 10000) {
                                sampleBuilder.append(cleaned.take(10000 - sampleBuilder.length)).append('\n')
                            }
                            val chunks = chunkBySentences(cleaned)
                            if (chunks.isNotEmpty()) {
                                val title = cleanChapterTitle(rawTitle) ?: "Chapter ${chapters.size + 1}"
                                chapters.add(BookChapter(title = title, chunks = chunks))
                            }
                        }
                    }
                }

                // 2) If no PDF bookmarks exist, detect printed chapter headings across pages
                if (chapters.isEmpty()) {
                    val detected = extractPdfHeadingChapters(doc, stripper, pageCount, sampleBuilder)
                    if (detected.size >= 2) {
                        chapters.addAll(detected)
                    }
                }

                // 3) Final fallback: clean 12-page sections only if the PDF has neither bookmarks nor headings
                if (chapters.isEmpty()) {
                    var startPage = 1
                    var sectionIdx = 1
                    while (startPage <= pageCount) {
                        val endPage = minOf(startPage + PDF_PAGES_PER_CHAPTER - 1, pageCount)
                        val cleaned = extractPdfPageRange(doc, stripper, startPage, endPage)
                        if (cleaned.length >= 25) {
                            if (sampleBuilder.length < 10000) {
                                sampleBuilder.append(cleaned.take(10000 - sampleBuilder.length)).append('\n')
                            }
                            val chunks = chunkBySentences(cleaned)
                            if (chunks.isNotEmpty()) {
                                chapters.add(
                                    BookChapter(
                                        title = "Part $sectionIdx (Pages $startPage–$endPage)",
                                        chunks = chunks
                                    )
                                )
                                sectionIdx++
                            }
                        }
                        startPage = endPage + 1
                    }
                }
            }
        } ?: error("Could not open PDF file.")

        if (chapters.isEmpty()) {
            error("No readable text found. This PDF may be scanned images (OCR is required).")
        }

        val id = sha256("pdf2|$bookTitle|${chapters.size}|${chapters.first().chunks.firstOrNull().orEmpty()}").take(16)
        return ParsedBook(
            id = id,
            title = bookTitle,
            sampleText = sampleBuilder.toString(),
            chapters = chapters
        )
    }

    private fun extractPdfPageRange(
        doc: PDDocument,
        stripper: PDFTextStripper,
        startPage: Int,
        endPage: Int
    ): String {
        return try {
            stripper.startPage = startPage
            stripper.endPage = endPage
            cleanText(stripper.getText(doc).orEmpty())
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractPdfOutlineChapters(doc: PDDocument, pageCount: Int): List<Pair<Int, String>> {
        return try {
            val outline = doc.documentCatalog?.documentOutline ?: return emptyList()
            val topLevel = mutableListOf<PDOutlineItem>()
            var node = outline.firstChild
            while (node != null) {
                topLevel.add(node)
                node = node.nextSibling
            }
            if (topLevel.isEmpty()) return emptyList()

            // If there is a single wrapper root (e.g. "Book Title") holding all chapters as children, unwrap it
            val items = if (topLevel.size <= 2 && topLevel.any { it.firstChild != null }) {
                val unwrapped = mutableListOf<PDOutlineItem>()
                for (item in topLevel) {
                    if (item.firstChild != null) {
                        var child = item.firstChild
                        while (child != null) {
                            unwrapped.add(child)
                            child = child.nextSibling
                        }
                    } else {
                        unwrapped.add(item)
                    }
                }
                unwrapped
            } else {
                topLevel
            }

            val result = mutableListOf<Pair<Int, String>>()
            val seenPages = mutableSetOf<Int>()
            for (item in items) {
                val title = item.title?.trim().orEmpty()
                if (title.isBlank()) continue
                val page = try { item.findDestinationPage(doc) } catch (_: Exception) { null } ?: continue
                val zeroBased = doc.pages.indexOf(page)
                if (zeroBased !in 0 until pageCount) continue
                val oneBased = zeroBased + 1
                if (seenPages.add(oneBased)) {
                    result.add(oneBased to title)
                }
            }
            result.sortedBy { it.first }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractPdfHeadingChapters(
        doc: PDDocument,
        stripper: PDFTextStripper,
        pageCount: Int,
        sampleBuilder: StringBuilder
    ): List<BookChapter> {
        val headingRegex = Regex(
            "^\\s*((?:chapter|part|book|section)\\s+(?:\\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty)(?:\\s*[:\\-–—.]\\s*.*)?|prologue|epilogue|introduction|preface|foreword|afterword|conclusion|acknowledgements?)\\s*$",
            RegexOption.IGNORE_CASE
        )

        val chapterBuffers = mutableListOf<Pair<String, StringBuilder>>()
        var currentTitle = "Opening"
        var currentBuf = StringBuilder()

        for (pageNum in 1..pageCount) {
            val rawPage = try {
                stripper.startPage = pageNum
                stripper.endPage = pageNum
                stripper.getText(doc).orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (sampleBuilder.length < 10000 && rawPage.isNotBlank()) {
                sampleBuilder.append(rawPage.take(10000 - sampleBuilder.length)).append('\n')
            }

            val lines = rawPage.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            // Check only top 6 non-empty lines of each page so inline dialogue like "Chapter 2" isn't treated as a new chapter
            var nonEmptyChecked = 0
            var foundHeading: String? = null
            var headingLineIdx = -1
            for (i in lines.indices) {
                val trimmed = lines[i].trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.matches(Regex("^[-–—]?\\s*\\d{1,4}\\s*[-–—]?$"))) continue
                nonEmptyChecked++
                if (nonEmptyChecked > 6) break
                if (trimmed.length in 3..95 && headingRegex.matches(trimmed)) {
                    foundHeading = trimmed
                    headingLineIdx = i
                    // Append the next line if it's a short subtitle (e.g. "CHAPTER 1" followed by "The Boy Who Lived")
                    val nextLine = lines.drop(i + 1).firstOrNull { it.trim().isNotEmpty() }?.trim()
                    if (nextLine != null &&
                        nextLine.length in 2..65 &&
                        !nextLine.endsWith('.') &&
                        !nextLine.endsWith(',') &&
                        foundHeading.length < 30 &&
                        foundHeading.split(Regex("\\s+")).size <= 3
                    ) {
                        foundHeading = "$foundHeading: $nextLine"
                    }
                    break
                }
            }

            if (foundHeading != null) {
                val cleanedPrev = cleanText(currentBuf.toString())
                if (cleanedPrev.length >= 40) {
                    chapterBuffers.add(currentTitle to StringBuilder(cleanedPrev))
                }
                currentTitle = cleanChapterTitle(foundHeading) ?: foundHeading
                currentBuf = StringBuilder()
                val restOfPage = lines.drop((headingLineIdx).coerceAtLeast(0)).joinToString("\n")
                currentBuf.append(restOfPage).append("\n\n")
            } else {
                currentBuf.append(rawPage).append("\n\n")
            }
        }

        val lastCleaned = cleanText(currentBuf.toString())
        if (lastCleaned.length >= 40) {
            chapterBuffers.add(currentTitle to StringBuilder(lastCleaned))
        }

        return chapterBuffers.mapNotNull { (title, buf) ->
            val chunks = chunkBySentences(buf.toString())
            if (chunks.isNotEmpty()) BookChapter(title = title, chunks = chunks) else null
        }
    }

    /**
     * 100% offline weighted genre detector — matches the right narrator profile automatically.
     */
    fun detectGenreOffline(book: ParsedBook): VoiceProfile {
        val text = (book.title + " " + book.sampleText).lowercase(Locale.US)
        val keywordMap = mapOf(
            "Fantasy" to listOf("dragon", "kingdom", "magic", "sword", "wizard", "spell", "throne", "elf", "realm", "prophecy", "castle", "sorcery", "mage", "crown"),
            "Sci-Fi" to listOf("spaceship", "galaxy", "planet", "android", "quantum", "orbit", "station", "alien", "cyber", "starship", "future", "mars", "laser", "robot"),
            "Thriller / Mystery" to listOf("murder", "detective", "clue", "suspect", "police", "investigation", "witness", "blood", "alibi", "killer", "crime", "secret", "conspiracy"),
            "Horror" to listOf("terror", "haunted", "shadow", "scream", "nightmare", "grave", "demon", "curse", "ghost", "corpse", "dread", "darkness", "monster", "flesh"),
            "Romance" to listOf("kiss", "heart", "love", "whisper", "darling", "embrace", "blush", "wedding", "desire", "passion", "smile", "tender", "gaze"),
            "Non-Fiction / Self-Help" to listOf("habit", "research", "strategy", "mindset", "productivity", "lesson", "psychology", "success", "framework", "principle", "study", "focus", "practice"),
            "Biography / History" to listOf("century", "empire", "war", "president", "born", "memoir", "army", "treaty", "historical", "revolution", "general", "archive", "decade"),
            "Children's" to listOf("little", "bunny", "adventure", "giggle", "fairy", "puppy", "bedtime", "friends", "toys", "kitten", "forest", "treasure")
        )

        var bestGenre = "General Fiction"
        var bestScore = 0
        for ((genre, words) in keywordMap) {
            var score = 0
            for (word in words) {
                val regex = Regex("\\b${Regex.escape(word)}\\b")
                score += regex.findAll(text).count().coerceAtMost(8)
            }
            if (score > bestScore) {
                bestScore = score
                bestGenre = genre
            }
        }
        return profileForGenre(bestGenre)
    }

    // ---- Internal Helpers ----

    private fun findFile(root: File, name: String): File? =
        root.walkTopDown().firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }

    private fun findDir(root: File, name: String): File? =
        root.walkTopDown().firstOrNull { it.isDirectory && it.name.equals(name, ignoreCase = true) }

    private fun floatsToWav(samples: FloatArray, sampleRate: Int): ByteArray {
        val dataSize = samples.size * 2
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2) // block align
        buf.putShort(16) // bits per sample
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        for (s in samples) {
            val clamped = s.coerceIn(-1.0f, 1.0f)
            buf.putShort((clamped * 32767f).toInt().toShort())
        }
        return buf.array()
    }

    private fun cleanText(raw: String): String {
        return raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("(\\p{L})-\\s*\\n\\s*(\\p{L})"), "$1$2")
            .replace(Regex("(?m)^\\s*[-–—]?\\s*\\d{1,4}\\s*[-–—]?\\s*$"), "")
            .replace(Regex("[ \\t\\u00A0]+"), " ")
            .replace(Regex("(?<!\\n)\\n(?!\\n)"), " ")
            .replace(Regex("\\n{2,}"), "\n\n")
            .replace(Regex(" {2,}"), " ")
            .trim()
    }

    /**
     * Splits text into snappy, natural 1-2 sentence chunks so voice synthesis starts fast
     * and stays seamlessly prefetched ahead of playback.
     */
    private fun chunkBySentences(text: String): List<String> {
        val paragraphs = text.split(Regex("\\n\\n+"))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun capForCurrentChunk(): Int = if (chunks.isEmpty()) FIRST_CHUNK_SOFT_CAP else MAX_CHUNK_CHARS

        fun flush() {
            val s = current.toString().trim()
            if (s.isNotEmpty()) chunks.add(s)
            current.setLength(0)
        }

        for (para in paragraphs) {
            val sentences = para.trim().split(Regex("(?<=[.!?।])\\s+"))
            for (rawSentence in sentences) {
                val sentence = rawSentence.trim()
                if (sentence.isEmpty()) continue
                val maxLen = capForCurrentChunk()

                if (sentence.length > maxLen) {
                    // Prefer splitting long sentences on commas/semicolons for natural phrasing
                    var start = 0
                    while (start < sentence.length) {
                        val remainingCap = capForCurrentChunk()
                        var end = minOf(start + remainingCap, sentence.length)
                        if (end < sentence.length) {
                            val clauseBreak = sentence.lastIndexOfAny(charArrayOf(';', ',', '—', ':'), end)
                            if (clauseBreak > start + 45) {
                                end = clauseBreak + 1
                            } else {
                                val space = sentence.lastIndexOf(' ', end)
                                if (space > start) end = space
                            }
                        }
                        val part = sentence.substring(start, end).trim()
                        if (part.isNotEmpty()) {
                            if (current.isNotEmpty() && current.length + part.length + 1 > capForCurrentChunk()) flush()
                            if (current.isNotEmpty()) current.append(' ')
                            current.append(part)
                            flush()
                        }
                        start = end
                        while (start < sentence.length && sentence[start].isWhitespace()) start++
                    }
                } else {
                    if (current.isNotEmpty() && current.length + sentence.length + 1 > maxLen) {
                        flush()
                    }
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(sentence)
                    if (current.length >= (maxLen * 0.72).toInt()) flush()
                }
            }
            if (current.isNotEmpty()) flush()
        }
        flush()
        return chunks
    }

    private data class OpfInfo(
        val title: String?,
        val manifest: Map<String, String>,
        val spineIds: List<String>,
        val navHref: String?,
        val ncxHref: String?
    )

    private fun parseContainerOpfPath(xml: String): String? {
        return try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.equals("rootfile", ignoreCase = true)) {
                    val path = parser.getAttributeValue(null, "full-path")
                    if (!path.isNullOrBlank()) return path.replace('\\', '/').trimStart('/')
                }
                event = parser.next()
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseOpf(xml: String): OpfInfo {
        var title: String? = null
        var navHref: String? = null
        var ncxHref: String? = null
        val manifest = LinkedHashMap<String, String>()
        val spineIds = mutableListOf<String>()

        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val tag = parser.name.substringAfterLast(':').lowercase(Locale.US)
                    when (tag) {
                        "title" -> if (title.isNullOrBlank()) title = parser.nextText().trim()
                        "item" -> {
                            val id = parser.getAttributeValue(null, "id")
                            val href = parser.getAttributeValue(null, "href")
                            val props = parser.getAttributeValue(null, "properties").orEmpty()
                            val mediaType = parser.getAttributeValue(null, "media-type").orEmpty()
                            if (!id.isNullOrBlank() && !href.isNullOrBlank()) {
                                manifest[id] = href
                                if (props.split(Regex("\\s+")).any { it.equals("nav", ignoreCase = true) }) {
                                    navHref = href
                                }
                                if (mediaType.contains("dtbncx", ignoreCase = true) || href.endsWith(".ncx", ignoreCase = true)) {
                                    ncxHref = href
                                }
                            }
                        }
                        "itemref" -> {
                            val idref = parser.getAttributeValue(null, "idref")
                            if (!idref.isNullOrBlank()) spineIds.add(idref)
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {}
        return OpfInfo(
            title = title,
            manifest = manifest,
            spineIds = spineIds,
            navHref = navHref,
            ncxHref = ncxHref
        )
    }

    private fun parseNcxTitles(xml: String, ncxDir: String, allKeys: Set<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))
            var event = parser.eventType
            var insideNavLabel = false
            var currentLabel: String? = null
            var inNavPoint = false

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.substringAfterLast(':').lowercase(Locale.US)
                        when (tag) {
                            "navpoint" -> {
                                inNavPoint = true
                                currentLabel = null
                            }
                            "navlabel" -> insideNavLabel = true
                            "text" -> if (inNavPoint && insideNavLabel && currentLabel.isNullOrBlank()) {
                                currentLabel = parser.nextText().trim()
                            }
                            "content" -> if (inNavPoint) {
                                val src = parser.getAttributeValue(null, "src")
                                val label = currentLabel?.trim()
                                if (!src.isNullOrBlank() && !label.isNullOrBlank()) {
                                    val cleanSrc = safeUrlDecode(src.substringBefore('#'))
                                    val resolved = resolvePath(ncxDir, cleanSrc)
                                    val key = findEntryKey(allKeys, resolved, cleanSrc)
                                    if (key != null) {
                                        result.putIfAbsent(key, label)
                                    }
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.substringAfterLast(':').lowercase(Locale.US)
                        if (tag == "navlabel") insideNavLabel = false
                        if (tag == "navpoint") {
                            inNavPoint = false
                            currentLabel = null
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {}
        return result
    }

    private fun parseEpub3NavTitles(html: String, navDir: String, allKeys: Set<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        try {
            // Focus on <nav ... toc ...>...</nav> if present, otherwise scan the whole nav document
            val tocNavMatch = Regex(
                "<nav[^>]*type\\s*=\\s*[\"']toc[\"'][^>]*>(.*?)</nav>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            ).find(html)
            val section = tocNavMatch?.groupValues?.get(1) ?: html

            val linkRegex = Regex(
                "<a[^>]*href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            for (m in linkRegex.findAll(section)) {
                val rawHref = m.groupValues[1]
                val label = htmlToText(m.groupValues[2]).replace(Regex("\\s+"), " ").trim()
                if (rawHref.isBlank() || label.isBlank()) continue
                val cleanHref = safeUrlDecode(rawHref.substringBefore('#'))
                if (cleanHref.isBlank()) continue
                val resolved = resolvePath(navDir, cleanHref)
                val key = findEntryKey(allKeys, resolved, cleanHref)
                if (key != null) {
                    result.putIfAbsent(key, label)
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun safeUrlDecode(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (_: Exception) {
        raw
    }

    private fun findEntryKey(allKeys: Set<String>, resolved: String, fallbackHref: String): String? {
        return allKeys.firstOrNull { it.equals(resolved, ignoreCase = true) }
            ?: allKeys.firstOrNull {
                it.endsWith("/$fallbackHref", ignoreCase = true) || it.equals(fallbackHref, ignoreCase = true)
            }
    }

    private fun cleanChapterTitle(raw: String): String? {
        val cleaned = decodeHtmlEntities(raw)
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.length < 2) return null
        return if (cleaned.length > 110) cleaned.take(107).trimEnd() + "…" else cleaned
    }

    private fun resolvePath(baseDir: String, relative: String): String {
        val combined = if (baseDir.isBlank()) relative else "$baseDir/$relative"
        val parts = ArrayDeque<String>()
        for (segment in combined.replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(segment)
            }
        }
        return parts.joinToString("/")
    }

    private fun extractBestChapterHeading(html: String, bookTitle: String): String? {
        // 1) Try explicit heading tags h1..h4 (combine consecutive h1 + h2 if first is just "Chapter 1")
        val headingMatches = Regex(
            "<h[1-4][^>]*>(.*?)</h[1-4]>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).findAll(html).take(2).toList()

        if (headingMatches.isNotEmpty()) {
            val first = htmlToText(headingMatches[0].groupValues[1]).replace(Regex("\\s+"), " ").trim()
            if (first.length in 2..110) {
                if (headingMatches.size >= 2 && first.split(Regex("\\s+")).size <= 3) {
                    val second = htmlToText(headingMatches[1].groupValues[1]).replace(Regex("\\s+"), " ").trim()
                    if (second.length in 2..70 && !second.equals(first, ignoreCase = true)) {
                        return "$first: $second"
                    }
                }
                return first
            }
        }

        // 2) Try <p class="...chapter...|...title...|...heading...">
        val styledPara = Regex(
            "<p[^>]*class\\s*=\\s*[\"'][^\"']*(?:chapter|title|heading|chap)[^\"']*[\"'][^>]*>(.*?)</p>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(html)
        if (styledPara != null) {
            val text = htmlToText(styledPara.groupValues[1]).replace(Regex("\\s+"), " ").trim()
            if (text.length in 2..100) return text
        }

        // 3) Fallback to <head><title> if it isn't just the book title or generic
        val titleMatch = Regex(
            "<title[^>]*>(.*?)</title>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(html)
        if (titleMatch != null) {
            val titleText = htmlToText(titleMatch.groupValues[1]).replace(Regex("\\s+"), " ").trim()
            val lower = titleText.lowercase(Locale.US)
            if (titleText.length in 2..100 &&
                !titleText.equals(bookTitle, ignoreCase = true) &&
                lower != "untitled" &&
                lower != "unknown" &&
                lower != "table of contents"
            ) {
                return titleText
            }
        }
        return null
    }

    private fun htmlToText(html: String): String {
        var s = html
            .replace(Regex("<(script|style|head|title)[^>]*>.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</(p|div|h[1-6]|li|blockquote|section|article|tr)>", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("<[^>]+>"), " ")
        s = decodeHtmlEntities(s)
        return s
    }

    private fun decodeHtmlEntities(input: String): String {
        var s = input
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&rsquo;", "’")
            .replace("&lsquo;", "‘")
            .replace("&rdquo;", "”")
            .replace("&ldquo;", "“")

        s = Regex("&#(\\d+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        s = Regex("&#[xX]([0-9a-fA-F]+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return s
    }

    private fun readAllBytes(stream: ZipInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
