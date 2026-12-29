package com.aibookreader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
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
    val isMultilingual: Boolean
)

data class KokoroVoiceOption(
    val sid: Int,
    val name: String,
    val styleHint: String
)

data class VoiceProfile(
    val genre: String,
    val toneDescription: String,
    val pace: Float,
    val enSpeakerId: Int,
    val multiSpeakerId: Int
)

object BookAudioEngine {

    // Shorter chunks keep on-device neural synthesis fast and responsive on phones
    private const val MAX_CHUNK_CHARS = 380
    private const val PDF_PAGES_PER_CHAPTER = 12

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
    private var activeTts: OfflineTts? = null
    private var activePackId: String? = null

    /**
     * Downloadable offline Kokoro-82M voice packs.
     * Internet is used ONLY while downloading a pack; reading is 100% offline afterwards.
     */
    val voicePacks: List<VoicePack> = listOf(
        VoicePack(
            id = "kokoro-en-v0_19",
            name = "Kokoro English Pack (11 Human Voices)",
            description = "Warm American & British audiobook narrators. Recommended for English books.",
            approxSizeLabel = "~305 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-en-v0_19.tar.bz2",
            isMultilingual = false
        ),
        VoicePack(
            id = "kokoro-multi-lang-v1_0",
            name = "Kokoro Multilingual Pack (53+ Voices)",
            description = "Supports English, Hindi, Spanish, French, Japanese, Chinese & more offline.",
            approxSizeLabel = "~330 MB",
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_0.tar.bz2",
            isMultilingual = true
        )
    )

    /**
     * Exact speaker IDs bundled inside kokoro-en-v0_19.tar.bz2.
     */
    val englishVoices: List<KokoroVoiceOption> = listOf(
        KokoroVoiceOption(0, "af (Blend)", "Smooth, balanced American female"),
        KokoroVoiceOption(1, "af_bella", "Warm, expressive American female"),
        KokoroVoiceOption(2, "af_nicole", "Soft, intimate American female"),
        KokoroVoiceOption(3, "af_sarah", "Clear, friendly American female"),
        KokoroVoiceOption(4, "af_sky", "Bright, lively American female"),
        KokoroVoiceOption(5, "am_adam", "Steady, classic American male"),
        KokoroVoiceOption(6, "am_michael", "Calm, crisp American male"),
        KokoroVoiceOption(7, "bf_emma", "Polished, natural British female"),
        KokoroVoiceOption(8, "bf_isabella", "Gentle, literary British female"),
        KokoroVoiceOption(9, "bm_george", "Rich, deep British male narrator"),
        KokoroVoiceOption(10, "bm_lewis", "Measured, suspenseful British male")
    )

    /**
     * Automatic genre-to-human-voice mapping (100% offline).
     */
    val genreProfiles: List<VoiceProfile> = listOf(
        VoiceProfile("Fantasy", "Rich British storyteller with vivid pacing", 0.96f, enSpeakerId = 9, multiSpeakerId = 26),
        VoiceProfile("Sci-Fi", "Calm, crisp narrator with steady clarity", 0.98f, enSpeakerId = 6, multiSpeakerId = 17),
        VoiceProfile("Thriller / Mystery", "Deep, tense, measured narrator", 0.93f, enSpeakerId = 10, multiSpeakerId = 27),
        VoiceProfile("Horror", "Slow, eerie, atmospheric storyteller", 0.88f, enSpeakerId = 10, multiSpeakerId = 27),
        VoiceProfile("Romance", "Warm, expressive, intimate cadence", 0.95f, enSpeakerId = 1, multiSpeakerId = 3),
        VoiceProfile("Non-Fiction / Self-Help", "Clear, friendly conversational narrator", 1.02f, enSpeakerId = 3, multiSpeakerId = 9),
        VoiceProfile("Biography / History", "Grounded documentary storyteller", 0.96f, enSpeakerId = 9, multiSpeakerId = 26),
        VoiceProfile("Children's", "Bright, playful, lively warmth", 0.96f, enSpeakerId = 4, multiSpeakerId = 10),
        VoiceProfile("General Fiction", "Polished, natural audiobook narrator", 0.97f, enSpeakerId = 7, multiSpeakerId = 21)
    )

    fun profileForGenre(genre: String): VoiceProfile {
        return genreProfiles.firstOrNull { it.genre.equals(genre, ignoreCase = true) }
            ?: genreProfiles.first { it.genre == "General Fiction" }
    }

    fun voicePackById(packId: String): VoicePack {
        return voicePacks.firstOrNull { it.id == packId } ?: voicePacks.first()
    }

    fun voiceLabelFor(pack: VoicePack, sid: Int): String {
        return if (!pack.isMultilingual) {
            englishVoices.firstOrNull { it.sid == sid }?.let { "${it.name} (${it.styleHint})" }
                ?: "Speaker #$sid"
        } else {
            "Voice #$sid"
        }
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

            // Verify required files extracted cleanly before replacing finalDir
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
                        // Strip top-level folder prefix (e.g., "kokoro-en-v0_19/")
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
            error("Voice pack '${pack.name}' is not downloaded yet. Tap 🎙 Voice Packs to download it once.")
        }

        val modelFile = findFile(dir, "model.int8.onnx")
            ?: findFile(dir, "model.onnx")
            ?: error("Missing model.onnx in ${pack.id}")
        val voicesFile = findFile(dir, "voices.bin") ?: error("Missing voices.bin in ${pack.id}")
        val tokensFile = findFile(dir, "tokens.txt") ?: error("Missing tokens.txt in ${pack.id}")
        val espeakDir = findDir(dir, "espeak-ng-data")?.absolutePath.orEmpty()
        val dictDir = findDir(dir, "dict")?.absolutePath.orEmpty()

        // Include any lexicon*.txt files inside the pack (required by multilingual Kokoro v1.0)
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
     * Generates a natural offline WAV clip using the installed Kokoro-82M model.
     * Returns Pair(audioFile, wasFromCache).
     */
    suspend fun synthesizeChunkOffline(
        context: Context,
        text: String,
        profile: VoiceProfile,
        packId: String,
        speakerOverride: Int?
    ): Pair<File, Boolean> = withContext(Dispatchers.IO) {
        val pack = voicePackById(packId)
        val sid = speakerOverride ?: if (pack.isMultilingual) profile.multiSpeakerId else profile.enSpeakerId
        val cacheDir = File(context.cacheDir, "tts_cache").apply { mkdirs() }
        val cacheKey = sha256("kokoro|${pack.id}|$sid|${profile.pace}|$text")
        val outFile = File(cacheDir, "$cacheKey.wav")

        if (outFile.exists() && outFile.length() > 128) {
            return@withContext outFile to true
        }

        ttsMutex.withLock {
            // Re-check cache in case prefetch finished while waiting for mutex
            if (outFile.exists() && outFile.length() > 128) {
                return@withLock outFile to true
            }

            val engine = ensureEngineLoadedLocked(context, pack)
            val audio = engine.generate(
                text = text,
                sid = sid,
                speed = profile.pace.coerceIn(0.75f, 1.25f)
            )
            if (audio.samples.isEmpty()) {
                error("Offline voice engine produced empty audio for this paragraph.")
            }

            val saved = try {
                audio.save(outFile.absolutePath)
            } catch (_: Exception) {
                false
            }
            if (!saved || !outFile.exists() || outFile.length() <= 44) {
                val wavBytes = floatsToWav(audio.samples, audio.sampleRate)
                outFile.writeBytes(wavBytes)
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

        if (opfPath != null && entries.containsKey(opfPath)) {
            val opfDir = opfPath.substringBeforeLast('/', "")
            val opfXml = String(entries[opfPath]!!, Charsets.UTF_8)
            val parsedOpf = parseOpf(opfXml)
            if (!parsedOpf.title.isNullOrBlank()) bookTitle = parsedOpf.title.trim()

            for (idRef in parsedOpf.spineIds) {
                val href = parsedOpf.manifest[idRef] ?: continue
                val cleanHref = try {
                    URLDecoder.decode(href.substringBefore('#'), "UTF-8")
                } catch (_: Exception) {
                    href.substringBefore('#')
                }
                val resolved = resolvePath(opfDir, cleanHref)
                val matchKey = entries.keys.firstOrNull { it.equals(resolved, ignoreCase = true) }
                    ?: entries.keys.firstOrNull {
                        it.endsWith("/$cleanHref", ignoreCase = true) || it.equals(cleanHref, ignoreCase = true)
                    }
                if (matchKey != null && matchKey !in orderedChapterPaths) {
                    orderedChapterPaths.add(matchKey)
                }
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
            val rawHtml = String(entries[path] ?: continue, Charsets.UTF_8)
            val extractedHeading = extractFirstHeading(rawHtml)
            val cleanText = cleanText(htmlToText(rawHtml))
            if (cleanText.length < 40) continue

            if (sampleBuilder.length < 10000) {
                sampleBuilder.append(cleanText.take(10000 - sampleBuilder.length)).append('\n')
            }

            val chunks = chunkBySentences(cleanText)
            if (chunks.isNotEmpty()) {
                val title = if (!extractedHeading.isNullOrBlank() && extractedHeading.length in 2..80) {
                    extractedHeading
                } else {
                    "Chapter ${chapters.size + 1}"
                }
                chapters.add(BookChapter(title = title, chunks = chunks))
            }
        }

        if (chapters.isEmpty()) error("No readable chapters were found inside this EPUB.")

        val id = sha256("epub|$bookTitle|${chapters.size}|${chapters.first().chunks.firstOrNull().orEmpty()}").take(16)
        return@withContext ParsedBook(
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
        val bookTitle = fileName.substringBeforeLast('.')

        context.contentResolver.openInputStream(uri)?.use { stream ->
            PDDocument.load(stream).use { doc ->
                val pageCount = doc.numberOfPages
                if (pageCount <= 0) error("This PDF has no pages.")

                val stripper = PDFTextStripper()
                var startPage = 1
                var sectionIdx = 1
                while (startPage <= pageCount) {
                    val endPage = minOf(startPage + PDF_PAGES_PER_CHAPTER - 1, pageCount)
                    stripper.startPage = startPage
                    stripper.endPage = endPage
                    val cleaned = cleanText(stripper.getText(doc).orEmpty())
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
        } ?: error("Could not open PDF file.")

        if (chapters.isEmpty()) {
            error("No readable text found. This PDF may be scanned images (OCR is required).")
        }

        val id = sha256("pdf|$bookTitle|${chapters.size}|${chapters.first().chunks.firstOrNull().orEmpty()}").take(16)
        return@withContext ParsedBook(
            id = id,
            title = bookTitle,
            sampleText = sampleBuilder.toString(),
            chapters = chapters
        )
    }

    /**
     * 100% offline weighted genre detector — matches the right Kokoro narrator voice automatically.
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

    private fun chunkBySentences(text: String): List<String> {
        val paragraphs = text.split(Regex("\\n\\n+"))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            val s = current.toString().trim()
            if (s.isNotEmpty()) chunks.add(s)
            current.setLength(0)
        }

        for (para in paragraphs) {
            val sentences = para.trim().split(Regex("(?<=[.!?])\\s+"))
            for (rawSentence in sentences) {
                val sentence = rawSentence.trim()
                if (sentence.isEmpty()) continue

                if (sentence.length > MAX_CHUNK_CHARS) {
                    var start = 0
                    while (start < sentence.length) {
                        var end = minOf(start + MAX_CHUNK_CHARS, sentence.length)
                        if (end < sentence.length) {
                            val space = sentence.lastIndexOf(' ', end)
                            if (space > start) end = space
                        }
                        val part = sentence.substring(start, end).trim()
                        if (part.isNotEmpty()) {
                            if (current.isNotEmpty() && current.length + part.length + 1 > MAX_CHUNK_CHARS) flush()
                            if (current.isNotEmpty()) current.append(' ')
                            current.append(part)
                            flush()
                        }
                        start = end + 1
                    }
                } else {
                    if (current.isNotEmpty() && current.length + sentence.length + 1 > MAX_CHUNK_CHARS) {
                        flush()
                    }
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(sentence)
                }
            }
            if (current.length > MAX_CHUNK_CHARS * 0.65) flush()
        }
        flush()
        return chunks
    }

    private data class OpfInfo(
        val title: String?,
        val manifest: Map<String, String>,
        val spineIds: List<String>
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
                            if (!id.isNullOrBlank() && !href.isNullOrBlank()) manifest[id] = href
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
        return OpfInfo(title = title, manifest = manifest, spineIds = spineIds)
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

    private fun extractFirstHeading(html: String): String? {
        val match = Regex("<h[1-3][^>]*>(.*?)</h[1-3]>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html) ?: return null
        return htmlToText(match.groupValues[1]).replace(Regex("\\s+"), " ").trim()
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
