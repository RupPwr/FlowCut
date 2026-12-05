package com.flowcut.app.editor

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure-Kotlin timed caption cue (timestamps in timeline microseconds).
 */
data class CaptionCue(
    val text: String,
    val startUs: Long,
    val endUs: Long
) {
    val durationUs: Long get() = (endUs - startUs).coerceAtLeast(0L)
}

/**
 * Pure-Kotlin result of fitting parsed [CaptionCue]s into a project timeline and available layer slots.
 */
data class CaptionTimelineFitResult(
    val cuesToAdd: List<CaptionCue>,
    val skippedOutOfRangeCount: Int = 0,
    val cappedBySlotLimit: Boolean = false
)

/**
 * Typed failure reasons for subtitle (.srt/.vtt) file validation and streaming import.
 */
enum class SrtImportError {
    EMPTY_FILE,
    FILE_TOO_LARGE,
    UNSUPPORTED_FILE_TYPE,
    INVALID_BINARY_CONTENT,
    NO_VALID_CUES,
    CANCELLED,
    READ_ERROR
}

/**
 * Structured result of streaming SRT/VTT import.
 */
sealed class SrtParseResult {
    data class Success(
        val cues: List<CaptionCue>,
        val skippedMalformedBlocks: Int = 0,
        val truncatedByLimit: Boolean = false
    ) : SrtParseResult()

    data class Failure(
        val error: SrtImportError,
        val message: String
    ) : SrtParseResult()
}

/**
 * Pure-Kotlin subtitle & script caption parser.
 * Supports:
 * - Streaming, memory-bounded SubRip (.srt) and WebVTT (.vtt) parsing with zero regex backtracking.
 * - Binary/corrupted/oversized file rejection before allocating heap memory.
 * - Multi-line scripts or pasted paragraphs with automatic sentence/word-chunk splitting
 *   and proportional word-weighted timing across a timeline span.
 */
object CaptionParser {

    const val DEFAULT_MIN_CUE_DURATION_US: Long = 200_000L
    const val DEFAULT_MAX_WORDS_PER_CUE: Int = 8

    const val LOW_END_MAX_SRT_BYTES: Long = 1L * 1024L * 1024L
    const val MID_RANGE_MAX_SRT_BYTES: Long = 2L * 1024L * 1024L
    const val HIGH_END_MAX_SRT_BYTES: Long = 4L * 1024L * 1024L
    const val DEFAULT_MAX_SRT_BYTES: Long = MID_RANGE_MAX_SRT_BYTES
    const val MAX_METADATA_FILE_BYTES: Long = 50L * 1024L * 1024L

    const val DEFAULT_MAX_PARSED_CUES: Int = 500
    const val MAX_LINE_CHARS: Int = 2048
    const val MAX_CUE_TEXT_CHARS: Int = 280
    const val MAX_LINES_PER_CUE: Int = 4
    const val MAX_MANUAL_SCRIPT_CHARS: Int = 24_000

    private const val BINARY_SAMPLE_BYTES = 4096
    private const val MAX_DETECTION_SCAN_LINES = 256
    private const val MAX_PROLOGUE_LINES_WITHOUT_TIMING = 512
    private const val CANCEL_CHECK_LINE_INTERVAL = 64

    private val SENTENCE_SPLIT_REGEX = Regex("""(?<=[.!?।])\s+""")
    private val WHITESPACE_SPLIT_REGEX = Regex("""\s+""")

    private val BLOCKED_BINARY_EXTENSIONS = setOf(
        "mp4", "mov", "mkv", "avi", "webm", "3gp", "m4v", "ts", "flv", "wmv",
        "mp3", "wav", "aac", "flac", "ogg", "m4a", "opus", "amr",
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "ico", "svg",
        "pdf", "zip", "rar", "7z", "gz", "tar", "bz2", "xz",
        "apk", "aab", "exe", "dll", "so", "dex", "bin", "iso", "dmg",
        "doc", "docx", "xls", "xlsx", "ppt", "pptx", "db", "sqlite"
    )

    private val BLOCKED_BINARY_MIME_TYPES = setOf(
        "application/pdf",
        "application/zip",
        "application/x-zip-compressed",
        "application/x-rar-compressed",
        "application/x-7z-compressed",
        "application/gzip",
        "application/vnd.android.package-archive",
        "application/x-msdownload",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    )

    private data class TimingSpan(
        val startUs: Long,
        val endUs: Long
    )

    /**
     * Computes a safe maximum SRT stream read budget adapted to device total RAM (Android 11+ low/mid/high tier).
     */
    fun maxSrtBytesForRamMb(totalRamMb: Long): Long = when {
        totalRamMb <= 0L -> MID_RANGE_MAX_SRT_BYTES
        totalRamMb <= 3072L -> LOW_END_MAX_SRT_BYTES
        totalRamMb <= 6144L -> MID_RANGE_MAX_SRT_BYTES
        else -> HIGH_END_MAX_SRT_BYTES
    }

    /**
     * Computes a safe maximum parsed cue cap adapted to device total RAM.
     */
    fun maxCuesForRamMb(totalRamMb: Long): Int = when {
        totalRamMb <= 0L -> DEFAULT_MAX_PARSED_CUES
        totalRamMb <= 3072L -> 250
        totalRamMb <= 6144L -> DEFAULT_MAX_PARSED_CUES
        else -> 800
    }

    /**
     * Fast pre-read validation using ContentResolver metadata so obviously invalid or huge non-subtitle
     * files (e.g., videos, images, PDFs, or empty files) are rejected before opening a stream.
     * Note: Large valid .srt/.vtt files up to [maxMetadataBytes] are allowed into the streaming parser,
     * which bounds actual RAM & bytes read per device tier.
     */
    fun validateSelectedFileMetadata(
        displayName: String?,
        mimeType: String?,
        fileSizeBytes: Long?,
        maxMetadataBytes: Long = MAX_METADATA_FILE_BYTES
    ): SrtParseResult.Failure? {
        val normalizedName = displayName?.trim()?.lowercase(Locale.US).orEmpty()
        val dotIndex = normalizedName.lastIndexOf('.')
        if (dotIndex >= 0 && dotIndex < normalizedName.lastIndex) {
            val ext = normalizedName.substring(dotIndex + 1)
            if (ext in BLOCKED_BINARY_EXTENSIONS) {
                return SrtParseResult.Failure(
                    error = SrtImportError.UNSUPPORTED_FILE_TYPE,
                    message = "Invalid file. Please select a valid .srt file."
                )
            }
        }

        val normalizedMime = mimeType?.trim()?.lowercase(Locale.US).orEmpty()
        if (normalizedMime.isNotEmpty()) {
            if (normalizedMime.startsWith("video/") ||
                normalizedMime.startsWith("audio/") ||
                normalizedMime.startsWith("image/") ||
                normalizedMime in BLOCKED_BINARY_MIME_TYPES
            ) {
                return SrtParseResult.Failure(
                    error = SrtImportError.UNSUPPORTED_FILE_TYPE,
                    message = "Invalid file. Please select a valid .srt file."
                )
            }
        }

        if (fileSizeBytes != null) {
            if (fileSizeBytes == 0L) {
                return SrtParseResult.Failure(
                    error = SrtImportError.EMPTY_FILE,
                    message = "Selected subtitle file is empty."
                )
            }
            if (fileSizeBytes > maxMetadataBytes) {
                return SrtParseResult.Failure(
                    error = SrtImportError.FILE_TOO_LARGE,
                    message = "File is too large. Please select a smaller .srt file."
                )
            }
        }

        return null
    }

    /**
     * Sniffs the initial byte prefix to reject binary files (images, video, PDF, ZIP, ELF, NUL-heavy payloads)
     * and detect UTF-8 / UTF-16LE / UTF-16BE encodings.
     * Returns null if the sample appears to be binary or non-text data.
     */
    fun detectTextCharsetOrNull(sample: ByteArray, length: Int): Charset? {
        val len = minOf(length, sample.size)
        if (len <= 0) return null

        // UTF-32 BOMs are not supported as plain SRT; reject ambiguous 4-byte NUL BOMs early.
        if (len >= 4 &&
            sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte() &&
            sample[2] == 0x00.toByte() && sample[3] == 0x00.toByte()
        ) {
            return null
        }
        if (len >= 4 &&
            sample[0] == 0x00.toByte() && sample[1] == 0x00.toByte() &&
            sample[2] == 0xFE.toByte() && sample[3] == 0xFF.toByte()
        ) {
            return null
        }

        // UTF-16LE BOM
        if (len >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
            return Charsets.UTF_16LE
        }
        // UTF-16BE BOM
        if (len >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
            return Charsets.UTF_16BE
        }

        // Reject common binary magic headers immediately.
        if (matchesBinaryMagicHeader(sample, len)) {
            return null
        }

        // Skip UTF-8 BOM if present before scanning for NUL/control bytes.
        val startOffset = if (len >= 3 &&
            sample[0] == 0xEF.toByte() &&
            sample[1] == 0xBB.toByte() &&
            sample[2] == 0xBF.toByte()
        ) {
            3
        } else {
            0
        }

        val inspected = len - startOffset
        if (inspected <= 0) return Charsets.UTF_8

        var suspiciousControlCount = 0
        for (i in startOffset until len) {
            val b = sample[i].toInt() and 0xFF
            if (b == 0) {
                // NUL byte without UTF-16 BOM indicates binary payload.
                return null
            }
            val isControl = b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D
            if (isControl) {
                suspiciousControlCount++
            }
        }

        // Allow at most 5% stray control chars in malformed text files; reject binary payloads.
        if (suspiciousControlCount * 20 > inspected) {
            return null
        }
        return Charsets.UTF_8
    }

    /**
     * Streams and parses an SRT/VTT [InputStream] with strict byte, line-length, and cue caps.
     * Large valid SRT files are handled gracefully up to [maxCues] and [maxBytes] without OOM or ANR;
     * invalid/binary/non-SRT files fail fast with a concise error message.
     */
    fun parseSrtStream(
        inputStream: InputStream,
        offsetUs: Long = 0L,
        minDurationUs: Long = DEFAULT_MIN_CUE_DURATION_US,
        maxBytes: Long = DEFAULT_MAX_SRT_BYTES,
        maxCues: Int = DEFAULT_MAX_PARSED_CUES,
        isCancelled: () -> Boolean = { false }
    ): SrtParseResult {
        if (isCancelled()) {
            return SrtParseResult.Failure(SrtImportError.CANCELLED, "Import cancelled.")
        }

        val safeMaxBytes = maxBytes.coerceAtLeast(4096L)
        val safeMaxCues = maxCues.coerceAtLeast(1)

        return try {
            val sample = ByteArray(BINARY_SAMPLE_BYTES)
            var sampleLen = 0
            while (sampleLen < sample.size) {
                if (isCancelled()) {
                    return SrtParseResult.Failure(SrtImportError.CANCELLED, "Import cancelled.")
                }
                val read = inputStream.read(sample, sampleLen, sample.size - sampleLen)
                if (read <= 0) break
                sampleLen += read
            }

            if (sampleLen == 0) {
                return SrtParseResult.Failure(
                    error = SrtImportError.EMPTY_FILE,
                    message = "Selected subtitle file is empty."
                )
            }

            val charset = detectTextCharsetOrNull(sample, sampleLen)
                ?: return SrtParseResult.Failure(
                    error = SrtImportError.INVALID_BINARY_CONTENT,
                    message = "Invalid SRT file. Please select a valid .srt file."
                )

            val bomBytesToSkip = when {
                charset == Charsets.UTF_8 && sampleLen >= 3 &&
                    sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte() -> 3
                (charset == Charsets.UTF_16LE || charset == Charsets.UTF_16BE) && sampleLen >= 2 -> 2
                else -> 0
            }

            val combinedStream = PrefixConcatInputStream(
                prefix = sample,
                prefixOffset = bomBytesToSkip,
                prefixLength = sampleLen - bomBytesToSkip,
                tail = inputStream
            )
            val boundedStream = BoundedInputStream(
                delegate = combinedStream,
                maxBytes = safeMaxBytes,
                initialBytesCounted = bomBytesToSkip.toLong()
            )

            val reader = InputStreamReader(boundedStream, charset)
            val result = parseSrtFromReader(
                reader = reader,
                offsetUs = offsetUs,
                minDurationUs = minDurationUs,
                maxCues = safeMaxCues,
                isCancelled = isCancelled,
                didExceedByteLimit = { boundedStream.exceededLimit }
            )

            if (boundedStream.exceededLimit && result is SrtParseResult.Success) {
                result.copy(truncatedByLimit = true)
            } else {
                result
            }
        } catch (_: IOException) {
            SrtParseResult.Failure(
                error = SrtImportError.READ_ERROR,
                message = "Unable to read the selected SRT file."
            )
        } catch (_: OutOfMemoryError) {
            SrtParseResult.Failure(
                error = SrtImportError.FILE_TOO_LARGE,
                message = "SRT file is too large for this device."
            )
        } catch (_: Throwable) {
            SrtParseResult.Failure(
                error = SrtImportError.READ_ERROR,
                message = "Invalid or corrupted SRT file."
            )
        }
    }

    private fun stripLeadingBom(text: String): String =
        if (text.startsWith('\uFEFF')) text.substring(1) else text

    /**
     * Returns true if the text looks like an SRT or WebVTT file containing timestamp arrow lines.
     * Bounded to at most [MAX_DETECTION_SCAN_LINES] non-blank lines with zero regex backtracking.
     */
    fun containsSrtTimestamps(input: String): Boolean {
        val normalized = stripLeadingBom(input)
        if (normalized.isBlank()) return false

        var scannedNonBlank = 0
        var lineStart = 0
        val len = normalized.length
        while (lineStart < len && scannedNonBlank < MAX_DETECTION_SCAN_LINES) {
            var lineEnd = lineStart
            while (lineEnd < len) {
                val c = normalized[lineEnd]
                if (c == '\n' || c == '\r') break
                lineEnd++
            }
            val candidateLen = minOf(lineEnd - lineStart, MAX_LINE_CHARS)
            if (candidateLen > 0) {
                val slice = normalized.substring(lineStart, lineStart + candidateLen).trim()
                if (slice.isNotEmpty()) {
                    scannedNonBlank++
                    if (parseTimingLineFast(slice) != null) {
                        return true
                    }
                }
            }
            lineStart = lineEnd + 1
            if (lineEnd < len && normalized[lineEnd] == '\r' && lineStart < len && normalized[lineStart] == '\n') {
                lineStart++
            }
        }
        return false
    }

    /**
     * Parses SubRip (.srt) or WebVTT (.vtt) text into sorted [CaptionCue]s.
     * Applies [offsetUs] to every cue timestamp and guarantees each cue lasts at least [minDurationUs].
     */
    fun parseSrt(
        input: String,
        offsetUs: Long = 0L,
        minDurationUs: Long = DEFAULT_MIN_CUE_DURATION_US,
        maxCues: Int = Int.MAX_VALUE
    ): List<CaptionCue> {
        val normalized = stripLeadingBom(input)
        if (normalized.isBlank()) return emptyList()
        val result = parseSrtFromReader(
            reader = StringReader(normalized),
            offsetUs = offsetUs,
            minDurationUs = minDurationUs,
            maxCues = maxCues.coerceAtLeast(1),
            isCancelled = { false },
            didExceedByteLimit = { false }
        )
        return when (result) {
            is SrtParseResult.Success -> result.cues
            is SrtParseResult.Failure -> emptyList()
        }
    }

    /**
     * Splits raw script/paragraph text into clean caption lines (<= [maxWordsPerCue] words per line
     * for single long paragraphs, while preserving intentional line breaks).
     */
    fun splitScriptIntoLines(
        script: String,
        maxWordsPerCue: Int = DEFAULT_MAX_WORDS_PER_CUE
    ): List<String> {
        val normalized = stripLeadingBom(script)
        if (normalized.isBlank()) return emptyList()
        val bounded = if (normalized.length > MAX_MANUAL_SCRIPT_CHARS) {
            normalized.substring(0, MAX_MANUAL_SCRIPT_CHARS)
        } else {
            normalized
        }
        val limit = maxWordsPerCue.coerceIn(3, 20)
        val result = ArrayList<String>()

        for (rawLine in bounded.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val sentences = line.split(SENTENCE_SPLIT_REGEX)
            for (rawSentence in sentences) {
                val sentence = rawSentence.trim()
                if (sentence.isEmpty()) continue
                val words = sentence.split(WHITESPACE_SPLIT_REGEX).filter { it.isNotEmpty() }
                if (words.size <= limit) {
                    result.add(words.joinToString(" "))
                } else {
                    var idx = 0
                    while (idx < words.size) {
                        val remaining = words.size - idx
                        val take = if (remaining > limit && remaining <= limit + 2) {
                            // Avoid dangling 1-2 word orphan cue at end of sentence
                            remaining / 2
                        } else {
                            minOf(limit, remaining)
                        }
                        result.add(words.subList(idx, idx + take).joinToString(" "))
                        idx += take
                    }
                }
            }
        }
        return result
    }

    /**
     * Converts either SRT/VTT content or plain script text into timed [CaptionCue]s.
     * - If SRT/VTT timestamps are present, preserves exact timestamps shifted by [startUs].
     * - Otherwise distributes captions across `[startUs, endUs]` proportionally to phrase length
     *   (so short lines move faster and longer lines stay readable).
     */
    fun parseInputToTimedCues(
        input: String,
        startUs: Long,
        endUs: Long,
        minDurationUs: Long = DEFAULT_MIN_CUE_DURATION_US,
        maxCues: Int = DEFAULT_MAX_PARSED_CUES
    ): List<CaptionCue> {
        val normalized = stripLeadingBom(input)
        if (normalized.isBlank()) return emptyList()
        if (containsSrtTimestamps(normalized)) {
            return parseSrt(
                input = normalized,
                offsetUs = startUs.coerceAtLeast(0L),
                minDurationUs = minDurationUs,
                maxCues = maxCues
            )
        }

        val bounded = if (normalized.length > MAX_MANUAL_SCRIPT_CHARS) {
            normalized.substring(0, MAX_MANUAL_SCRIPT_CHARS)
        } else {
            normalized
        }
        val lines = ArrayList<String>()
        for (rawLine in bounded.lineSequence()) {
            val cleaned = cleanCaptionLine(rawLine)
            if (cleaned.isNotEmpty()) {
                lines.add(cleaned)
                if (lines.size >= maxCues) break
            }
        }
        if (lines.isEmpty()) return emptyList()

        return distributePhrasesToTimedCues(lines, startUs, endUs, minDurationUs)
    }

    /**
     * Distributes pre-split [phrases] across `[startUs, endUs]` with duration proportional
     * to each phrase's readable weight (character count + floor), guaranteeing every cue
     * meets [minDurationUs].
     */
    fun distributePhrasesToTimedCues(
        phrases: List<String>,
        startUs: Long,
        endUs: Long,
        minDurationUs: Long = DEFAULT_MIN_CUE_DURATION_US
    ): List<CaptionCue> {
        val valid = phrases.map { cleanCaptionLine(it) }.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return emptyList()

        val effStart = startUs.coerceAtLeast(0L)
        val minTotal = valid.size.toLong() * minDurationUs
        val effEnd = max(endUs, effStart + max(1_000_000L, minTotal))
        val totalSpanUs = effEnd - effStart

        // Weight each phrase by readable characters with a minimum floor so very short words remain legible.
        val weights = DoubleArray(valid.size) { idx ->
            valid[idx].length.coerceAtLeast(4).toDouble()
        }
        val weightSum = weights.sum().coerceAtLeast(1.0)
        val distributableUs = (totalSpanUs - minTotal).coerceAtLeast(0L)

        val cues = ArrayList<CaptionCue>(valid.size)
        var cursorUs = effStart
        for (i in valid.indices) {
            val cueStart = cursorUs
            val cueEnd = if (i == valid.lastIndex) {
                effEnd
            } else {
                val extra = ((distributableUs.toDouble() * weights[i]) / weightSum).roundToLong()
                (cueStart + minDurationUs + extra).coerceAtMost(effEnd - (valid.size - 1 - i) * minDurationUs)
            }
            if (cueEnd - cueStart < minDurationUs) break
            cues.add(CaptionCue(text = valid[i], startUs = cueStart, endUs = cueEnd))
            cursorUs = cueEnd
        }
        return cues
    }

    /**
     * Fits [cues] cleanly into `[0, timelineDurationUs]` with optional [offsetUs] shift and
     * enforces [maxSlots] remaining text-layer capacity without modifying the input list.
     */
    fun fitCuesToTimeline(
        cues: List<CaptionCue>,
        timelineDurationUs: Long,
        offsetUs: Long = 0L,
        minDurationUs: Long = DEFAULT_MIN_CUE_DURATION_US,
        maxSlots: Int = 40
    ): CaptionTimelineFitResult {
        if (cues.isEmpty() || maxSlots <= 0) {
            return CaptionTimelineFitResult(
                cuesToAdd = emptyList(),
                skippedOutOfRangeCount = 0,
                cappedBySlotLimit = cues.isNotEmpty() && maxSlots <= 0
            )
        }
        val safeTimelineEnd = timelineDurationUs.coerceAtLeast(minDurationUs)
        val result = ArrayList<CaptionCue>(minOf(cues.size, maxSlots))
        var skippedOutOfRange = 0
        var capped = false

        for (cue in cues) {
            val text = cue.text.trim()
            if (text.isEmpty()) continue
            val shiftedStart = (cue.startUs + offsetUs).coerceAtLeast(0L)
            if (shiftedStart >= safeTimelineEnd) {
                skippedOutOfRange++
                continue
            }
            val rawEnd = (cue.endUs + offsetUs).coerceAtLeast(shiftedStart)
            val clampedEnd = minOf(rawEnd, safeTimelineEnd)
            if (clampedEnd - shiftedStart < minDurationUs) {
                skippedOutOfRange++
                continue
            }
            if (result.size >= maxSlots) {
                capped = true
                break
            }
            result.add(CaptionCue(text = text, startUs = shiftedStart, endUs = clampedEnd))
        }

        return CaptionTimelineFitResult(
            cuesToAdd = result,
            skippedOutOfRangeCount = skippedOutOfRange,
            cappedBySlotLimit = capped
        )
    }

    /**
     * Core streaming line-by-line SRT/VTT parser.
     * Uses O(1) working memory per line, recovers gracefully from malformed blocks, and
     * respects cancellation and cue caps without loading the full file into memory.
     */
    private fun parseSrtFromReader(
        reader: Reader,
        offsetUs: Long,
        minDurationUs: Long,
        maxCues: Int,
        isCancelled: () -> Boolean,
        didExceedByteLimit: () -> Boolean
    ): SrtParseResult {
        val lineReader = BoundedLineReader(reader, MAX_LINE_CHARS)
        val cues = ArrayList<CaptionCue>(minOf(maxCues, 64))
        val activeLines = ArrayList<String>(MAX_LINES_PER_CUE)
        var activeTiming: TimingSpan? = null
        var lastActiveLineWasPureDigits = false
        var activeCharCount = 0
        var skippingVttMetadataBlock = false
        var skippedMalformed = 0
        var truncatedByLimit = false
        var linesRead = 0
        var nonBlankLinesBeforeFirstTiming = 0
        var foundAnyTiming = false
        var outOfOrder = false
        var lastCueStartUs = Long.MIN_VALUE

        fun flushActiveCue(stripTrailingNumericIndex: Boolean): Boolean {
            val timing = activeTiming ?: return false
            if (stripTrailingNumericIndex && lastActiveLineWasPureDigits && activeLines.isNotEmpty()) {
                activeLines.removeAt(activeLines.lastIndex)
            }
            val finalized = if (activeLines.isNotEmpty()) {
                val startUs = (timing.startUs + offsetUs).coerceAtLeast(0L)
                val endUs = max(timing.endUs + offsetUs, startUs + minDurationUs)
                if (startUs < lastCueStartUs) {
                    outOfOrder = true
                }
                lastCueStartUs = startUs
                cues.add(
                    CaptionCue(
                        text = activeLines.joinToString("\n"),
                        startUs = startUs,
                        endUs = endUs
                    )
                )
                true
            } else {
                skippedMalformed++
                false
            }
            activeTiming = null
            activeLines.clear()
            activeCharCount = 0
            lastActiveLineWasPureDigits = false
            return finalized
        }

        while (true) {
            if ((linesRead and (CANCEL_CHECK_LINE_INTERVAL - 1)) == 0 && isCancelled()) {
                return SrtParseResult.Failure(SrtImportError.CANCELLED, "Import cancelled.")
            }

            val rawLine = lineReader.readLine() ?: break
            linesRead++

            val trimmed = if (linesRead == 1) stripLeadingBom(rawLine).trim() else rawLine.trim()

            if (trimmed.isEmpty()) {
                skippingVttMetadataBlock = false
                if (activeTiming != null) {
                    flushActiveCue(stripTrailingNumericIndex = false)
                    if (cues.size >= maxCues) {
                        truncatedByLimit = true
                        break
                    }
                }
                continue
            }

            // Skip WebVTT header / NOTE / STYLE / REGION blocks cleanly.
            if (activeTiming == null) {
                if (skippingVttMetadataBlock) {
                    val timingInsideSkipped = parseTimingLineFast(trimmed)
                    if (timingInsideSkipped == null) {
                        continue
                    } else {
                        skippingVttMetadataBlock = false
                    }
                } else if (isVttMetadataHeader(trimmed)) {
                    skippingVttMetadataBlock = true
                    continue
                }
            }

            val timing = parseTimingLineFast(trimmed)
            if (timing != null) {
                foundAnyTiming = true
                if (activeTiming != null) {
                    // Blank line between cues was omitted; drop trailing cue index if present.
                    flushActiveCue(stripTrailingNumericIndex = true)
                    if (cues.size >= maxCues) {
                        truncatedByLimit = true
                        break
                    }
                }
                activeTiming = timing
                activeLines.clear()
                activeCharCount = 0
                lastActiveLineWasPureDigits = false
                continue
            }

            if (activeTiming != null) {
                val pureDigits = isPureAsciiDigits(trimmed)
                val cleaned = cleanCaptionLine(trimmed)
                if (cleaned.isNotEmpty() && activeLines.size < MAX_LINES_PER_CUE && activeCharCount < MAX_CUE_TEXT_CHARS) {
                    val remainingChars = MAX_CUE_TEXT_CHARS - activeCharCount
                    val clipped = if (cleaned.length > remainingChars) {
                        cleaned.substring(0, remainingChars).trimEnd()
                    } else {
                        cleaned
                    }
                    if (clipped.isNotEmpty()) {
                        activeLines.add(clipped)
                        activeCharCount += clipped.length
                        lastActiveLineWasPureDigits = pureDigits
                    }
                } else if (pureDigits && activeLines.size < MAX_LINES_PER_CUE) {
                    // Track trailing pure-digit line in case next line is a timing line without a blank separator.
                    lastActiveLineWasPureDigits = false
                }
            } else {
                if (trimmed.contains("-->")) {
                    // Malformed timing line (e.g. broken timestamp syntax)
                    skippedMalformed++
                }
                if (!foundAnyTiming) {
                    nonBlankLinesBeforeFirstTiming++
                    if (nonBlankLinesBeforeFirstTiming >= MAX_PROLOGUE_LINES_WITHOUT_TIMING) {
                        break
                    }
                }
            }
        }

        if (isCancelled()) {
            return SrtParseResult.Failure(SrtImportError.CANCELLED, "Import cancelled.")
        }

        if (activeTiming != null && cues.size < maxCues) {
            flushActiveCue(stripTrailingNumericIndex = false)
        }

        if (cues.isEmpty()) {
            if (didExceedByteLimit()) {
                return SrtParseResult.Failure(
                    error = SrtImportError.FILE_TOO_LARGE,
                    message = "SRT file is too large."
                )
            }
            return SrtParseResult.Failure(
                error = SrtImportError.NO_VALID_CUES,
                message = "Invalid SRT file. No valid captions found."
            )
        }

        if (outOfOrder) {
            cues.sortBy { it.startUs }
        }

        return SrtParseResult.Success(
            cues = cues,
            skippedMalformedBlocks = skippedMalformed,
            truncatedByLimit = truncatedByLimit
        )
    }

    /**
     * Zero-regex O(n) parser for SRT/VTT timing lines:
     * `HH:MM:SS,mmm --> HH:MM:SS,mmm` (also supports `.`, optional hours `MM:SS.mmm`,
     * 1-3 digit millis, optional trailing WebVTT settings, and colon millisecond typo `HH:MM:SS:mmm`).
     */
    private fun parseTimingLineFast(trimmedLine: String): TimingSpan? {
        val arrowIdx = trimmedLine.indexOf("-->")
        if (arrowIdx <= 0) return null

        // Left token: trim trailing spaces before "-->"
        var leftEnd = arrowIdx
        while (leftEnd > 0 && trimmedLine[leftEnd - 1] <= ' ') leftEnd--
        if (leftEnd <= 0) return null

        val startUs = parseTimestampTokenFast(trimmedLine, 0, leftEnd) ?: return null

        // Right token: skip leading spaces after "-->", stop at first whitespace (WebVTT cue settings)
        var rightStart = arrowIdx + 3
        val len = trimmedLine.length
        while (rightStart < len && trimmedLine[rightStart] <= ' ') rightStart++
        if (rightStart >= len) return null

        var rightEnd = rightStart
        while (rightEnd < len && trimmedLine[rightEnd] > ' ') rightEnd++

        val endUs = parseTimestampTokenFast(trimmedLine, rightStart, rightEnd) ?: return null
        return TimingSpan(startUs = startUs, endUs = endUs)
    }

    /**
     * Parses a single timestamp token `[start, end)` in O(k) time with zero allocations.
     * Supports:
     * - `H:MM:SS,mmm` / `HH:MM:SS,mmm` / `HHH:MM:SS.mmm`
     * - `MM:SS,mmm` / `MM:SS.mmm`
     * - Malformed variants: `HH:MM:SS:mmm` or missing fractional part `HH:MM:SS`
     */
    private fun parseTimestampTokenFast(s: String, start: Int, end: Int): Long? {
        if (end - start < 4 || end - start > 24) return null

        // Split into up to 4 numeric groups separated by ':', and optional fractional group after ',' or '.'
        var g0 = -1L
        var g1 = -1L
        var g2 = -1L
        var g3 = -1L
        var colonGroups = 0
        var millis = 0L
        var hasFraction = false

        var i = start
        var current = 0L
        var digits = 0

        while (i < end) {
            val c = s[i]
            when {
                c in '0'..'9' -> {
                    if (digits < 6) {
                        current = current * 10L + (c - '0')
                    }
                    digits++
                }
                c == ':' -> {
                    if (digits == 0 || hasFraction) return null
                    when (colonGroups) {
                        0 -> g0 = current
                        1 -> g1 = current
                        2 -> g2 = current
                        else -> return null
                    }
                    colonGroups++
                    current = 0L
                    digits = 0
                }
                c == ',' || c == '.' -> {
                    if (digits == 0 || hasFraction) return null
                    when (colonGroups) {
                        0 -> return null // Must have at least MM:SS before fraction
                        1 -> g1 = current
                        2 -> g2 = current
                        else -> return null
                    }
                    hasFraction = true
                    i++
                    // Parse fractional milliseconds (1 to 3 significant digits; ignore extra sub-ms digits)
                    var fracDigits = 0
                    var fracVal = 0L
                    while (i < end) {
                        val fc = s[i]
                        if (fc !in '0'..'9') return null
                        if (fracDigits < 3) {
                            fracVal = fracVal * 10L + (fc - '0')
                        }
                        fracDigits++
                        i++
                    }
                    if (fracDigits == 0) return null
                    millis = when (fracDigits) {
                        1 -> fracVal * 100L
                        2 -> fracVal * 10L
                        else -> fracVal
                    }
                    // Finished consuming full token
                    digits = -1
                    break
                }
                else -> return null
            }
            i++
        }

        if (!hasFraction) {
            if (digits <= 0) return null
            when (colonGroups) {
                1 -> g1 = current // MM:SS
                2 -> g2 = current // HH:MM:SS
                3 -> g3 = current // HH:MM:SS:mmm (common malformed colon separator)
                else -> return null
            }
        }

        val hours: Long
        val minutes: Long
        val seconds: Long
        when (colonGroups) {
            1 -> {
                hours = 0L
                minutes = g0
                seconds = g1
            }
            2 -> {
                hours = g0
                minutes = g1
                seconds = g2
            }
            3 -> {
                hours = g0
                minutes = g1
                seconds = g2
                millis = when {
                    g3 < 0L -> return null
                    g3 > 999L -> g3.toString().take(3).toLongOrNull() ?: 0L
                    else -> g3
                }
            }
            else -> return null
        }

        if (hours < 0L || hours > 999L || minutes < 0L || minutes > 99L || seconds < 0L || seconds > 59L) {
            return null
        }

        val totalMs = ((hours * 3600L + minutes * 60L + seconds) * 1000L) + millis
        return totalMs * 1000L
    }

    private fun isVttMetadataHeader(trimmed: String): Boolean {
        return trimmed.startsWith("WEBVTT") ||
            trimmed == "NOTE" || trimmed.startsWith("NOTE ") ||
            trimmed == "STYLE" || trimmed.startsWith("STYLE ") ||
            trimmed == "REGION" || trimmed.startsWith("REGION ")
    }

    private fun isPureAsciiDigits(s: String): Boolean {
        if (s.isEmpty() || s.length > 9) return false
        for (i in s.indices) {
            if (s[i] !in '0'..'9') return false
        }
        return true
    }

    /**
     * Single-pass O(n) caption cleaner with zero regex backtracking.
     * Strips HTML styling tags (`<i>`, `<b>`, `<font ...>`) and ASS/SSA override blocks (`{\an8}`),
     * sanitizes control characters, and collapses excess whitespace.
     */
    private fun cleanCaptionLine(raw: String): String {
        if (raw.isEmpty()) return ""
        val len = minOf(raw.length, MAX_LINE_CHARS)
        val out = StringBuilder(minOf(len, MAX_CUE_TEXT_CHARS))
        var i = 0
        var lastWasSpace = true

        while (i < len && out.length < MAX_CUE_TEXT_CHARS) {
            val c = raw[i]
            // Strip HTML tag `<...>` only when bounded & closed within 64 chars (preserves literal `2 < 5`).
            if (c == '<') {
                val close = findBoundedChar(raw, i + 1, minOf(len, i + 65), '>')
                if (close > i + 1 && isLikelyTagNameStart(raw[i + 1])) {
                    i = close + 1
                    continue
                }
            }
            // Strip ASS/SSA style tags `{\...}` bounded within 48 chars.
            if (c == '{' && i + 1 < len && raw[i + 1] == '\\') {
                val close = findBoundedChar(raw, i + 2, minOf(len, i + 49), '}')
                if (close > i + 1) {
                    i = close + 1
                    continue
                }
            }

            val normalizedChar = when {
                c == '\t' || c == '\u00A0' -> ' '
                c.code < 0x20 || c == '\uFEFF' -> ' '
                else -> c
            }

            if (normalizedChar == ' ') {
                if (!lastWasSpace) {
                    out.append(' ')
                    lastWasSpace = true
                }
            } else {
                out.append(normalizedChar)
                lastWasSpace = false
            }
            i++
        }

        if (out.isNotEmpty() && out[out.lastIndex] == ' ') {
            out.setLength(out.length - 1)
        }
        return out.toString()
    }

    private fun findBoundedChar(s: String, start: Int, limit: Int, target: Char): Int {
        var idx = start
        while (idx < limit) {
            if (s[idx] == target) return idx
            idx++
        }
        return -1
    }

    private fun isLikelyTagNameStart(c: Char): Boolean {
        return c == '/' || c in 'a'..'z' || c in 'A'..'Z'
    }

    private fun matchesBinaryMagicHeader(b: ByteArray, len: Int): Boolean {
        // PNG: 89 50 4E 47
        if (len >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()) return true
        // JPEG: FF D8 FF
        if (len >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return true
        // GIF: GIF8
        if (len >= 4 && b[0] == 0x47.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x38.toByte()) return true
        // PDF: %PDF
        if (len >= 4 && b[0] == 0x25.toByte() && b[1] == 0x50.toByte() && b[2] == 0x44.toByte() && b[3] == 0x46.toByte()) return true
        // ZIP / APK / DOCX: PK\x03\x04 or PK\x05\x06
        if (len >= 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
            ((b[2] == 0x03.toByte() && b[3] == 0x04.toByte()) || (b[2] == 0x05.toByte() && b[3] == 0x06.toByte()))
        ) return true
        // ELF: 7F 45 4C 46
        if (len >= 4 && b[0] == 0x7F.toByte() && b[1] == 0x45.toByte() && b[2] == 0x4C.toByte() && b[3] == 0x46.toByte()) return true
        // MP4 / MOV: bytes 4..7 == "ftyp"
        if (len >= 8 && b[4] == 0x66.toByte() && b[5] == 0x74.toByte() && b[6] == 0x79.toByte() && b[7] == 0x70.toByte()) return true
        // Matroska / WebM: 1A 45 DF A3
        if (len >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()) return true
        // OGG: OggS
        if (len >= 4 && b[0] == 0x4F.toByte() && b[1] == 0x67.toByte() && b[2] == 0x67.toByte() && b[3] == 0x53.toByte()) return true
        // RIFF (WAV/AVI/WEBP): RIFF
        if (len >= 4 && b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte()) return true
        // MP3 ID3: ID3
        if (len >= 3 && b[0] == 0x49.toByte() && b[1] == 0x44.toByte() && b[2] == 0x33.toByte()) return true
        // GZIP: 1F 8B
        if (len >= 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()) return true
        return false
    }

    /**
     * Memory-safe line reader that never buffers unbounded single-line payloads.
     * Characters beyond [maxLineChars] on any line are discarded cleanly until EOL.
     */
    private class BoundedLineReader(
        private val reader: Reader,
        private val maxLineChars: Int
    ) {
        private val buffer = CharArray(4096)
        private var pos = 0
        private var limit = 0
        private var eof = false
        private var skipNextLf = false
        private val lineBuilder = StringBuilder(256)

        fun readLine(): String? {
            if (eof && pos >= limit) return null
            lineBuilder.setLength(0)
            var sawAnyChar = false

            while (true) {
                if (pos >= limit) {
                    val read = reader.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        eof = true
                        return if (sawAnyChar) lineBuilder.toString() else null
                    }
                    pos = 0
                    limit = read
                }

                val c = buffer[pos++]
                if (skipNextLf) {
                    skipNextLf = false
                    if (c == '\n') continue
                }

                sawAnyChar = true
                if (c == '\n') {
                    return lineBuilder.toString()
                }
                if (c == '\r') {
                    skipNextLf = true
                    return lineBuilder.toString()
                }

                if (lineBuilder.length < maxLineChars) {
                    lineBuilder.append(c)
                }
            }
        }
    }

    /**
     * Prepends an already-read byte prefix in front of an [InputStream] without copying the tail stream.
     */
    private class PrefixConcatInputStream(
        private val prefix: ByteArray,
        prefixOffset: Int,
        prefixLength: Int,
        private val tail: InputStream
    ) : InputStream() {
        private var prefixPos = prefixOffset
        private val prefixEnd = prefixOffset + prefixLength

        override fun read(): Int {
            if (prefixPos < prefixEnd) {
                return prefix[prefixPos++].toInt() and 0xFF
            }
            return tail.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val prefixRemaining = prefixEnd - prefixPos
            if (prefixRemaining > 0) {
                val toCopy = minOf(len, prefixRemaining)
                System.arraycopy(prefix, prefixPos, b, off, toCopy)
                prefixPos += toCopy
                return toCopy
            }
            return tail.read(b, off, len)
        }
    }

    /**
     * Caps total bytes read from [delegate] to [maxBytes], flagging [exceededLimit] if the stream
     * contains additional bytes beyond the configured limit.
     */
    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
        initialBytesCounted: Long = 0L
    ) : InputStream() {
        private var bytesRead: Long = initialBytesCounted
        var exceededLimit: Boolean = false
            private set

        override fun read(): Int {
            if (bytesRead >= maxBytes) {
                val extra = delegate.read()
                if (extra != -1) {
                    exceededLimit = true
                }
                return -1
            }
            val v = delegate.read()
            if (v != -1) {
                bytesRead++
            }
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len <= 0) return 0
            val remaining = maxBytes - bytesRead
            if (remaining <= 0L) {
                val probe = delegate.read()
                if (probe != -1) {
                    exceededLimit = true
                }
                return -1
            }
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, toRead)
            if (n > 0) {
                bytesRead += n.toLong()
            }
            return n
        }
    }
}
