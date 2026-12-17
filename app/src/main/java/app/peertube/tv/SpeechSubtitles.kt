package app.peertube.tv

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.os.Build
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/** Speech recognition runs on 16 kHz mono audio. */
private const val SPEECH_RATE = 16_000
/** Audio is recognized this far ahead of playback, so subtitles appear on time. */
private const val SPEECH_AHEAD_MS = 45_000L
/** A cue stays on screen a little after its speech ends, unless the next one starts. */
private const val SPEECH_LINGER_MS = 800L

internal object SpeechSubtitles {

    /** Match the process ABI to the native libraries packaged in the APK. */
    val supported: Boolean = if (android.os.Process.is64Bit()) {
        Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
    } else {
        Build.SUPPORTED_32_BIT_ABIS.contains("armeabi-v7a")
    }
}

/**
 * The speech model: NVIDIA NeMo Fast Conformer CTC for Belarusian, German, English, Spanish, French, Croatian, Italian,
 * Polish, Russian and Ukrainian (int8, from the sherpa-onnx model releases), and the Silero voice activity detector.
 */
internal object SpeechSubtitleModel {
    private const val RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    private const val ARCHIVE = RELEASE + "sherpa-onnx-nemo-fast-conformer-ctc-be-de-en-es-fr-hr-it-pl-ru-uk-20k-int8.tar.bz2"
    private const val VAD = RELEASE + "silero_vad.onnx"
    class WifiRequired : IOException("Wi-Fi required")

    private fun directory(context: Context) = File(context.filesDir, "speech-subtitles")
    fun model(context: Context) = File(directory(context), "model.int8.onnx")
    fun tokens(context: Context) = File(directory(context), "tokens.txt")
    fun vad(context: Context) = File(directory(context), "silero_vad.onnx")
    fun ready(context: Context) = listOf(model(context), tokens(context), vad(context)).all { it.isFile && it.length() > 0 }

    /** Downloads and unpacks the model, reporting progress from 0 to 1. Nothing is kept unless every file arrived. */
    suspend fun download(context: Context, wifiOnly: Boolean, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        if (wifiOnly && connectivity?.isActiveNetworkMetered != false) throw WifiRequired()
        val target = directory(context)
        val partial = File(context.filesDir, "speech-subtitles.part").apply { deleteRecursively(); mkdirs() }
        try {
            fetch(ARCHIVE) { input, length ->
                var read = 0L
                val counting = object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                        if (it > 0) { read += it; if (length > 0) progress((read.toFloat() / length).coerceAtMost(0.99f)) }
                    }
                }
                TarArchiveInputStream(BZip2CompressorInputStream(counting.buffered())).use { tar ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val entry = tar.nextEntry ?: break
                        val name = entry.name.substringAfterLast('/')
                        if (!entry.isDirectory && name in setOf("model.int8.onnx", "tokens.txt")) File(partial, name).outputStream().use { tar.copyTo(it) }
                    }
                }
            }
            fetch(VAD) { input, _ -> File(partial, "silero_vad.onnx").outputStream().use { input.copyTo(it) } }
            if (listOf("model.int8.onnx", "tokens.txt", "silero_vad.onnx").any { File(partial, it).length() == 0L }) throw IOException("Incomplete model")
            target.deleteRecursively()
            if (!partial.renameTo(target)) throw IOException("Cannot store model")
            progress(1f)
        } finally { partial.deleteRecursively() }
    }

    /** A small text file, such as a playlist, read through the app's network settings. */
    fun text(url: String): String {
        var result = ""
        fetch(url) { input, _ -> result = input.bufferedReader().readText() }
        return result
    }

    private inline fun fetch(url: String, read: (InputStream, Long) -> Unit) {
        ApiFactory.modelHttpGet(url).use { reply ->
            if (!reply.isSuccessful) throw IOException("HTTP ${reply.code}")
            val body = reply.body
            read(body.byteStream(), body.contentLength())
        }
    }
}

/** Prefer an audio-only stream to avoid downloading video twice. */
internal fun Video.speechAudioUrl(): String? {
    val media = files.orEmpty() + streamingPlaylists.orEmpty().flatMap { it.files.orEmpty() }
    val secure = media.filter { it.fileUrl?.startsWith("https://", true) == true }
    return (secure.firstOrNull { it.hasVideo == false }
        ?: secure.filter { it.hasVideo != false }.minByOrNull { it.resolution?.id?.takeIf { height -> height > 0 } ?: Int.MAX_VALUE }
        ?: secure.firstOrNull())?.fileUrl
}

/**
 * The HLS media playlist describing [url] when it is one of PeerTube's fragmented MP4 files: it sits next to the
 * master playlist and is named after the file. Reading from its byte ranges avoids seeking inside the file,
 * which Android's extractor can only do by scanning it from the start.
 */
internal fun Video.speechAudioPlaylist(url: String): String? {
    val playlist = streamingPlaylists.orEmpty().firstOrNull { list -> list.files.orEmpty().any { it.fileUrl == url } } ?: return null
    val folder = playlist.playlistUrl?.substringBeforeLast('/', "")?.takeIf(String::isNotEmpty) ?: return null
    val name = url.substringAfterLast('/').takeIf { it.endsWith("-fragmented.mp4") } ?: return null
    return "$folder/" + name.removeSuffix("-fragmented.mp4") + ".m3u8"
}

/** Where a fragmented MP4's header ends and each of its fragments starts, from its HLS media playlist. */
internal data class HlsLayout(val headerLength: Long, val segments: List<HlsSegment>)
internal data class HlsSegment(val startMs: Long, val offset: Long)

internal fun parseHlsLayout(text: String): HlsLayout? {
    var header: Long? = null
    val segments = mutableListOf<HlsSegment>()
    var time = 0.0
    var duration: Double? = null
    var next = 0L
    for (line in text.lineSequence().map(String::trim)) when {
        line.startsWith("#EXT-X-MAP:") -> Regex("BYTERANGE=\"([0-9]+)@0\"").find(line)?.let { header = it.groupValues[1].toLong() }
        line.startsWith("#EXTINF:") -> duration = line.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull()
        line.startsWith("#EXT-X-BYTERANGE:") -> {
            val range = line.removePrefix("#EXT-X-BYTERANGE:")
            val length = range.substringBefore('@').toLongOrNull() ?: return null
            val offset = range.substringAfter('@', "").toLongOrNull() ?: next
            segments += HlsSegment((time * 1000).toLong(), offset)
            time += duration ?: return null
            next = offset + length
        }
    }
    return HlsLayout(header ?: return null, segments.takeIf { it.isNotEmpty() } ?: return null)
}

/** Merge a newly recognized segment into the sorted cue list in one pass. */
internal fun mergeSpeechCues(existing: List<TranslatedCue>, incoming: List<TranslatedCue>): List<TranslatedCue> {
    if (incoming.isEmpty()) return existing
    val sorted = incoming.sortedBy { it.startMs }
    val start = sorted.first().startMs
    val end = sorted.last().endMs
    val before = existing.filter { it.startMs < start }.map {
        if (it.endMs > start) it.copy(endMs = start) else it
    }
    val after = existing.filter { it.startMs >= end }
    return before + sorted.mapIndexed { index, cue ->
        val next = sorted.getOrNull(index + 1)?.startMs ?: after.firstOrNull()?.startMs
        val until = cue.endMs + SPEECH_LINGER_MS
        cue.copy(endMs = if (next == null) until else minOf(until, next))
    } + after
}

/** Find the active cue in a time-ordered transcript. */
internal fun List<TranslatedCue>.speechCueAt(position: Long): TranslatedCue? {
    var low = 0
    var high = lastIndex
    while (low <= high) {
        val mid = (low + high) ushr 1
        val cue = this[mid]
        when {
            position < cue.startMs -> high = mid - 1
            position >= cue.endMs -> low = mid + 1
            else -> return cue
        }
    }
    return null
}

/** Longest subtitle line made from one stretch of speech; longer speech is split at word boundaries. */
private const val SPEECH_LINE_CHARS = 84

/**
 * Splits one recognized stretch of speech, from [startMs] to [endMs], into subtitle lines short enough to read.
 * Each line starts when its first word was spoken, from the recognizer's token times (seconds from the start of
 * the stretch; a token beginning a word starts with "▁"); without them, time is shared out by length.
 */
internal fun speechLines(text: String, tokens: List<String>, times: List<Float>, startMs: Long, endMs: Long): List<TranslatedCue> {
    val whole = speechText(text)
    if (whole.isEmpty()) return emptyList()
    if (whole.length <= SPEECH_LINE_CHARS) return listOf(TranslatedCue(startMs, endMs, whole))
    // Words with the time each began.
    val words = mutableListOf<Pair<String, Long>>()
    if (tokens.isNotEmpty() && tokens.size == times.size) tokens.forEachIndexed { index, token ->
        val at = startMs + (times[index] * 1000).toLong()
        if (token.startsWith("▁") || words.isEmpty()) words += token.removePrefix("▁") to at
        else words[words.lastIndex] = words.last().first + token to words.last().second
    }
    if (words.joinToString("") { it.first }.lowercase() != whole.replace(" ", "").lowercase()) {
        // Tokens that do not spell the text: share time out by position in the text instead.
        words.clear()
        var offset = 0
        for (word in whole.split(' ')) {
            words += word to startMs + (endMs - startMs) * offset / whole.length
            offset += word.length + 1
        }
    }
    val lines = mutableListOf<Pair<StringBuilder, Long>>()
    for ((word, at) in words.filter { it.first.isNotBlank() }) {
        val current = lines.lastOrNull()
        if (current == null || current.first.length + 1 + word.length > SPEECH_LINE_CHARS) lines += StringBuilder(word) to at
        else current.first.append(' ').append(word)
    }
    return lines.mapIndexed { index, (line, at) ->
        // Only the first line begins a sentence; later ones keep the recognizer's case.
        TranslatedCue(at, lines.getOrNull(index + 1)?.second ?: endMs, if (index == 0) speechText(line.toString()) else line.toString())
    }
}

/** Turns the recognizer's raw words into a subtitle line. */
internal fun speechText(raw: String): String = raw.replace(Regex("\\s+"), " ").trim()
    .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

/**
 * Creates subtitles for one video from its sound: reads the audio ahead of playback, finds speech with the
 * voice activity detector and recognizes each part on the device.
 */
/** Completed transcripts are stored privately and bounded to avoid growing indefinitely. */
private object SpeechTranscriptCache {
    private fun file(context: Context, url: String): File {
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, "speech-transcripts").apply { mkdirs() }, "$key.json")
    }
    fun load(context: Context, url: String): List<TranslatedCue>? = runCatching {
        val file = file(context, url)
        if (!file.isFile || file.length() > 8_000_000) null
        else {
            val type = object : com.google.gson.reflect.TypeToken<List<TranslatedCue>>() {}.type
            val cues: List<TranslatedCue> = com.google.gson.Gson().fromJson(file.readText(), type)
            cues.takeIf { it.isNotEmpty() && it.all { cue -> cue.endMs > cue.startMs && cue.text.isNotBlank() } }
        }
    }.getOrNull()
    fun save(context: Context, url: String, cues: List<TranslatedCue>) {
        if (cues.isEmpty()) return
        runCatching {
            val destination = file(context, url)
            val data = com.google.gson.Gson().toJson(cues)
            if (data.length <= 8_000_000) {
                destination.writeText(data)
                destination.parentFile?.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
                    ?.drop(32)?.forEach { it.delete() }
            }
        }
    }
}

/** A transcript is complete only when recognized ranges cover the video without gaps. */
internal fun coversWholeVideo(ranges: List<LongRange>): Boolean {
    var end = 0L
    for (range in ranges.sortedBy { it.first }) {
        if (range.first > end + 1) return false
        if (range.last == Long.MAX_VALUE) return true
        end = maxOf(end, range.last)
    }
    return false
}

internal class SpeechSubtitleSession(private val context: Context, private val url: String, private val playlist: String? = null) {
    private var layout: HlsLayout? = null
    private var layoutRead = false
    private val mutableCues = MutableStateFlow<List<TranslatedCue>>(emptyList())
    val cues = mutableCues.asStateFlow()
    /** "preparing" while the model loads, "running", "done" when the whole video is recognized, or "failed". */
    val state = MutableStateFlow("preparing")
    /** Stretches of the video already recognized, as start to end in ms. */
    private val covered = mutableListOf<LongRange>()

    suspend fun run(position: () -> Long, playing: () -> Boolean) = withContext(Dispatchers.Default) {
        val cached = kotlinx.coroutines.withContext(Dispatchers.IO) { SpeechTranscriptCache.load(context, url) }
        if (cached != null) {
            mutableCues.value = cached
            state.value = "done"
            awaitCancellation()
        }
        val recognizer = try {
            OfflineRecognizer(null, OfflineRecognizerConfig(featConfig = FeatureConfig(SPEECH_RATE, 80),
                modelConfig = OfflineModelConfig(nemo = OfflineNemoEncDecCtcModelConfig(SpeechSubtitleModel.model(context).path),
                    tokens = SpeechSubtitleModel.tokens(context).path, numThreads = 1)))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Throwable) { debug("recognizer failed", error); state.value = "failed"; return@withContext }
        try {
            state.value = "running"
            var next: Long? = position()
            while (true) {
                ensureActive()
                // After the end of the video, wait until playback moves to a stretch not recognized yet.
                if (next == null) {
                    delay(1_000)
                    val playback = position()
                    if (covered.any { playback in it }) continue
                    next = playback
                }
                // Continue after a stretch that already covers the playback position.
                val from: Long = next
                val stretch = covered.firstOrNull { from in it }
                if (stretch?.last == Long.MAX_VALUE) { next = null; continue }
                next = recognizeFrom(stretch?.let { if (it.last < Long.MAX_VALUE) it.last + 1 else it.last } ?: from, recognizer, position, playing)
                state.value = if (next == null) "done" else "running"
                if (next == null && coversWholeVideo(covered)) kotlinx.coroutines.withContext(Dispatchers.IO) { SpeechTranscriptCache.save(context, url, mutableCues.value) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Throwable) { debug("recognition failed", error); state.value = "failed" }
        finally { recognizer.release() }
    }

    /**
     * Recognizes from [startMs] on. Returns where to continue after the user moved playback away from the stretch
     * being read, or null at the end of the video.
     */
    private suspend fun recognizeFrom(startMs: Long, recognizer: OfflineRecognizer, position: () -> Long, playing: () -> Boolean): Long? {
        val vad = Vad(null, VadModelConfig(SileroVadModelConfig(SpeechSubtitleModel.vad(context).path, threshold = 0.5f,
            minSilenceDuration = 0.3f, minSpeechDuration = 0.25f, maxSpeechDuration = 6f), sampleRate = SPEECH_RATE))
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        val playbackAtStart = position()
        val range = covered.size.also { covered.add(startMs..startMs) }
        try {
            val playlistUrl = playlist
            if (!layoutRead && playlistUrl != null) {
                layout = runCatching { parseHlsLayout(SpeechSubtitleModel.text(playlistUrl)) }.getOrNull()
                layoutRead = true
            }
            val file = HttpMediaDataSource(url)
            // A fragmented file is read as its header followed by the fragment holding the starting point.
            val segment = layout?.segments?.lastOrNull { it.startMs <= startMs && it.offset >= (layout?.headerLength ?: Long.MAX_VALUE) }
            debug("reading $url from $startMs ms, fragment at ${segment?.startMs}")
            extractor.setDataSource(if (segment != null) SplicedMediaDataSource(file, layout!!.headerLength, segment.offset) else file)
            val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).apply { configure(format, null, null, 0); start() }
            if (segment == null) extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            // Fragments normally carry their own times; if the extractor counts from the spliced start, shift them.
            var shiftUs: Long? = null
            val resampler = Resampler()
            val window = FloatArray(512); var filled = 0
            var fed = 0L // 16 kHz samples given to the detector
            var baseMs = -1L
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            fun takeSegments() {
                while (!vad.empty()) {
                    val segment = vad.front()
                    val start = baseMs + segment.start * 1000 / SPEECH_RATE
                    val stream = recognizer.createStream()
                    try {
                        stream.acceptWaveform(segment.samples, SPEECH_RATE)
                        recognizer.decode(stream)
                        val result = recognizer.getResult(stream)
                        val end = start + segment.samples.size * 1000L / SPEECH_RATE
                        val lines = speechLines(result.text, result.tokens.toList(), result.timestamps.toList(), start, end)
                        if (lines.isNotEmpty()) mutableCues.value = mergeSpeechCues(mutableCues.value, lines)
                    } finally { stream.release() }
                    vad.pop()
                }
            }
            while (true) {
                coroutineContext.ensureActive()
                if (!playing()) { delay(500); continue }
                val reachedMs = if (baseMs < 0) startMs else baseMs + fed * 1000 / SPEECH_RATE
                covered[range] = startMs..reachedMs
                val playback = position()
                // The user jumped back before this stretch, or past what has been read: start again there.
                if (playback < minOf(startMs, playbackAtStart) - 2_000 || playback > reachedMs + 10_000) return playback
                if (reachedMs > playback + SPEECH_AHEAD_MS) { delay(500); continue }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                        if (size < 0) { codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else {
                            val shift = shiftUs ?: (if (segment != null && extractor.sampleTime < (segment.startMs - 1_000) * 1000)
                                segment.startMs * 1000 - extractor.sampleTime else 0L).also { shiftUs = it }
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime + shift, 0); extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    if (info.size == 0) {
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            if (filled > 0) { vad.acceptWaveform(window.copyOf(filled)); fed += filled }
                            vad.flush(); takeSegments()
                            covered[range] = startMs..Long.MAX_VALUE
                            return null
                        }
                        continue
                    }
                    val buffer = codec.getOutputBuffer(out) ?: throw IOException("Missing decoded audio")
                    val output = codec.outputFormat
                    val channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val floatPcm = output.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        output.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    buffer.position(info.offset); buffer.limit(info.offset + info.size); buffer.order(ByteOrder.nativeOrder())
                    require(channels > 0 && rate > 0) { "Invalid audio format" }
                    val frames = info.size / channels / (if (floatPcm) 4 else 2)
                    // Skip sound before the starting point: seeking lands on the frame at or before it.
                    val skip = if (info.presentationTimeUs < startMs * 1000) ((startMs * 1000 - info.presentationTimeUs) * rate / 1_000_000).toInt().coerceAtMost(frames) else 0
                    if (baseMs < 0 && skip < frames) baseMs = maxOf(startMs, info.presentationTimeUs / 1000)
                    val mono = FloatArray(frames - skip)
                    if (floatPcm) { val samples = buffer.asFloatBuffer()
                        for (frame in skip until frames) { var sum = 0f; for (c in 0 until channels) sum += samples.get(frame * channels + c); mono[frame - skip] = sum / channels } }
                    else { val samples = buffer.asShortBuffer()
                        for (frame in skip until frames) { var sum = 0f; for (c in 0 until channels) sum += samples.get(frame * channels + c) / 32768f; mono[frame - skip] = sum / channels } }
                    codec.releaseOutputBuffer(out, false)
                    for (sample in resampler.toSpeechRate(mono, rate)) {
                        window[filled++] = sample
                        if (filled == window.size) { vad.acceptWaveform(window.copyOf()); fed += filled; filled = 0; takeSegments() }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        if (filled > 0) { vad.acceptWaveform(window.copyOf(filled)); fed += filled }
                        vad.flush(); takeSegments()
                        covered[range] = startMs..Long.MAX_VALUE
                        return null
                    }
                }
            }
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }
            extractor.release(); vad.release()
        }
    }

    /** Linear resampling to 16 kHz that carries its position across buffers. */
    private class Resampler {
        private var last = 0f
        private var offset = 0.0
        fun toSpeechRate(input: FloatArray, rate: Int): FloatArray {
            if (rate == SPEECH_RATE) return input
            val step = rate.toDouble() / SPEECH_RATE
            val out = FloatArray((input.size / step).toInt() + 2)
            var count = 0
            var position = offset
            while (position < input.size) {
                val index = position.toInt(); val fraction = (position - index).toFloat()
                val before = if (index == 0) last else input[index - 1]
                out[count++] = before + (input[index] - before) * fraction
                position += step
            }
            offset = position - input.size
            if (input.isNotEmpty()) last = input.last()
            return out.copyOf(count)
        }
    }
}

private fun debug(message: String, error: Throwable? = null) {
    if (BuildConfig.DEBUG) android.util.Log.d("PeerIcheSpeechSubs", message, error)
}

/** A fragmented MP4 seen from its header straight on to the fragment at [from], as if the rest were not there. */
private class SplicedMediaDataSource(private val file: HttpMediaDataSource, private val header: Long, private val from: Long) : MediaDataSource() {
    override fun getSize(): Long = header + file.size - from
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = when {
        position >= getSize() -> -1
        position < header -> file.readAt(position, buffer, offset, minOf(size.toLong(), header - position).toInt())
        else -> file.readAt(from + position - header, buffer, offset, size)
    }
    override fun close() {}
}

/** Lets MediaExtractor read a remote file through the app's network settings (proxy included), in blocks. */
private class HttpMediaDataSource(private val url: String) : MediaDataSource() {
    private var length = -1L
    private var blockStart = -1L
    private var block = ByteArray(0)

    private fun request(from: Long, to: Long): Pair<ByteArray, Long> =
        ApiFactory.safeHttpGet(url, "bytes=$from-$to").use { reply ->
            if (reply.code != 206) throw IOException("HTTP ${reply.code}")
            val total = reply.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: throw IOException("No length")
            reply.body.bytes() to total
        }

    override fun getSize(): Long {
        if (length < 0) length = request(0, 0).second
        return length
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= getSize()) return -1
        if (position < blockStart || position >= blockStart + block.size) {
            val (bytes, _) = request(position, minOf(position + BLOCK - 1, length - 1))
            if (bytes.isEmpty()) throw IOException("Empty media range")
            blockStart = position; block = bytes
        }
        val count = minOf(size.toLong(), blockStart + block.size - position).toInt()
        System.arraycopy(block, (position - blockStart).toInt(), buffer, offset, count)
        return count
    }

    override fun close() {}

    companion object { private const val BLOCK = 512 * 1024L }
}
