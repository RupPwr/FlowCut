package com.flowcut.app.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class CaptionParserAuditTest {

    @Test
    fun parseSrtStream_handlesUtf8Bom_utf16Le_utf16Be_andWebVtt() {
        val sampleSrt = """
            1
            00:00:01,000 --> 00:00:03,250
            <i>Hello</i> {\an8}world!

            2
            00:00:04.500 --> 00:00:06.000
            2 < 5 is true
        """.trimIndent()

        // UTF-8 with BOM
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            sampleSrt.toByteArray(Charsets.UTF_8)
        val utf8Result = CaptionParser.parseSrtStream(ByteArrayInputStream(utf8BomBytes))
        assertTrue("Expected UTF-8 BOM SRT success, got $utf8Result", utf8Result is SrtParseResult.Success)
        val utf8Cues = (utf8Result as SrtParseResult.Success).cues
        assertEquals(2, utf8Cues.size)
        assertEquals("Hello world!", utf8Cues[0].text)
        assertEquals(1_000_000L, utf8Cues[0].startUs)
        assertEquals(3_250_000L, utf8Cues[0].endUs)
        assertEquals("2 < 5 is true", utf8Cues[1].text)

        // UTF-16LE with BOM
        val utf16LeBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            sampleSrt.toByteArray(Charsets.UTF_16LE)
        val utf16LeResult = CaptionParser.parseSrtStream(ByteArrayInputStream(utf16LeBytes))
        assertTrue("Expected UTF-16LE SRT success, got $utf16LeResult", utf16LeResult is SrtParseResult.Success)
        assertEquals(2, (utf16LeResult as SrtParseResult.Success).cues.size)

        // UTF-16BE with BOM
        val utf16BeBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            sampleSrt.toByteArray(Charsets.UTF_16BE)
        val utf16BeResult = CaptionParser.parseSrtStream(ByteArrayInputStream(utf16BeBytes))
        assertTrue("Expected UTF-16BE SRT success, got $utf16BeResult", utf16BeResult is SrtParseResult.Success)
        assertEquals(2, (utf16BeResult as SrtParseResult.Success).cues.size)

        // WebVTT with NOTE, STYLE, and cue settings
        val vtt = """
            WEBVTT

            NOTE This is a comment block
            that spans two lines.

            00:01.200 --> 00:03.400 align:start position:10%
            Welcome to FlowCut
        """.trimIndent()
        val vttResult = CaptionParser.parseSrtStream(ByteArrayInputStream(vtt.toByteArray(Charsets.UTF_8)))
        assertTrue(vttResult is SrtParseResult.Success)
        val vttCues = (vttResult as SrtParseResult.Success).cues
        assertEquals(1, vttCues.size)
        assertEquals("Welcome to FlowCut", vttCues[0].text)
        assertEquals(1_200_000L, vttCues[0].startUs)
        assertEquals(3_400_000L, vttCues[0].endUs)
    }

    @Test
    fun parseSrtStream_recoversFromMalformedBlocks_omittedBlankLines_andGiantLine() {
        val giantGarbage = "<font color=\"red\" " + "x".repeat(40_000)
        val malformed = buildString {
            appendLine("1")
            appendLine("broken --> timestamp")
            appendLine("Should be skipped")
            appendLine()
            appendLine("2")
            appendLine("00:00:05,000 --> 00:00:02,000") // Reversed end < start
            appendLine("Recovered reversed cue")
            appendLine("3") // Omitted blank line before next cue
            appendLine("00:00:06:500 --> 00:00:08") // Colon millis + missing millis
            appendLine("Colon and short timing")
            appendLine()
            appendLine("4")
            appendLine("00:00:09,000 --> 00:00:10,000")
            appendLine(giantGarbage)
            appendLine()
            appendLine("5")
            appendLine("00:00:11,000 --> 00:00:12,000")
            appendLine("42") // Numeric-only caption followed by blank line must be preserved
            appendLine()
        }

        val startNs = System.nanoTime()
        val result = CaptionParser.parseSrtStream(ByteArrayInputStream(malformed.toByteArray(Charsets.UTF_8)))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Expected recovery success, got $result", result is SrtParseResult.Success)
        assertTrue("Malformed giant line must parse fast without regex hang (${elapsedMs}ms)", elapsedMs < 500L)

        val success = result as SrtParseResult.Success
        assertEquals(4, success.cues.size)
        assertTrue(success.skippedMalformedBlocks >= 1)

        // Reversed timestamp clamped to at least minDurationUs
        assertEquals("Recovered reversed cue", success.cues[0].text)
        assertEquals(5_000_000L, success.cues[0].startUs)
        assertEquals(5_200_000L, success.cues[0].endUs)

        // Omitted blank line did not swallow cue index "3"
        assertEquals("Colon and short timing", success.cues[1].text)
        assertEquals(6_500_000L, success.cues[1].startUs)
        assertEquals(8_000_000L, success.cues[1].endUs)

        // Giant line capped cleanly to MAX_CUE_TEXT_CHARS
        assertTrue(success.cues[2].text.length <= CaptionParser.MAX_CUE_TEXT_CHARS)

        // Numeric-only subtitle with blank line preserved
        assertEquals("42", success.cues[3].text)
    }

    @Test
    fun validationAndBinarySniffing_rejectsInvalidBinaryEmptyAndOversizedFilesCleanly() {
        // Metadata validation
        assertEquals(
            SrtImportError.UNSUPPORTED_FILE_TYPE,
            CaptionParser.validateSelectedFileMetadata("movie.mp4", "video/mp4", 10_000_000L)?.error
        )
        assertEquals(
            SrtImportError.UNSUPPORTED_FILE_TYPE,
            CaptionParser.validateSelectedFileMetadata("photo.jpg", "image/jpeg", 500_000L)?.error
        )
        assertEquals(
            SrtImportError.UNSUPPORTED_FILE_TYPE,
            CaptionParser.validateSelectedFileMetadata("doc.pdf", "application/pdf", 120_000L)?.error
        )
        assertEquals(
            SrtImportError.EMPTY_FILE,
            CaptionParser.validateSelectedFileMetadata("empty.srt", "application/x-subrip", 0L)?.error
        )
        assertEquals(
            SrtImportError.FILE_TOO_LARGE,
            CaptionParser.validateSelectedFileMetadata("huge.srt", "text/plain", 80L * 1024L * 1024L)?.error
        )
        // Legitimate large 3 MB SRT passes metadata check into streaming parser
        assertNull(
            CaptionParser.validateSelectedFileMetadata("movie_full.srt", "application/x-subrip", 3L * 1024L * 1024L)
        )

        // Empty stream
        val emptyRes = CaptionParser.parseSrtStream(ByteArrayInputStream(ByteArray(0)))
        assertTrue(emptyRes is SrtParseResult.Failure)
        assertEquals(SrtImportError.EMPTY_FILE, (emptyRes as SrtParseResult.Failure).error)

        // Binary magic headers renamed as .srt (PNG, PDF, ZIP, MP4)
        val binaryPayloads = listOf(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), // PNG
            "%PDF-1.7\n1 0 obj\n".toByteArray(Charsets.US_ASCII), // PDF
            byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00), // ZIP
            byteArrayOf(0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D), // MP4 ftyp
            "hello\u0000binary\u0000data".toByteArray(Charsets.UTF_8) // NUL bytes
        )
        for (payload in binaryPayloads) {
            val res = CaptionParser.parseSrtStream(ByteArrayInputStream(payload))
            assertTrue("Expected binary payload rejection", res is SrtParseResult.Failure)
            assertEquals(SrtImportError.INVALID_BINARY_CONTENT, (res as SrtParseResult.Failure).error)
            assertTrue((res.message).isNotBlank())
        }

        // Large non-SRT plain text log fails fast via prologue cutoff
        val nonSrtLog = buildString {
            repeat(2_000) { idx ->
                appendLine("2026-01-01 INFO Event #$idx normal log text without subtitle arrows")
            }
        }
        val startNs = System.nanoTime()
        val nonSrtRes = CaptionParser.parseSrtStream(ByteArrayInputStream(nonSrtLog.toByteArray(Charsets.UTF_8)))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue(nonSrtRes is SrtParseResult.Failure)
        assertEquals(SrtImportError.NO_VALID_CUES, (nonSrtRes as SrtParseResult.Failure).error)
        assertTrue("Non-SRT log must fail fast (${elapsedMs}ms)", elapsedMs < 300L)
    }

    @Test
    fun parseSrtStream_handlesLarge10000CueFileSmoothlyWithCapAndSupportsCancellation() {
        val baos = ByteArrayOutputStream(512 * 1024)
        for (i in 0 until 10_000) {
            val startSec = i * 2
            val endSec = startSec + 1
            val sh = startSec / 3600
            val sm = (startSec % 3600) / 60
            val ss = startSec % 60
            val eh = endSec / 3600
            val em = (endSec % 3600) / 60
            val es = endSec % 60
            val block = String.format(
                "%d\n%02d:%02d:%02d,000 --> %02d:%02d:%02d,500\nSubtitle line number %d for performance testing.\n\n",
                i + 1, sh, sm, ss, eh, em, es, i + 1
            )
            baos.write(block.toByteArray(Charsets.UTF_8))
        }
        val largeSrtBytes = baos.toByteArray()
        assertTrue("Test payload should exceed 500 KB", largeSrtBytes.size > 500_000)

        val startNs = System.nanoTime()
        val res = CaptionParser.parseSrtStream(
            inputStream = ByteArrayInputStream(largeSrtBytes),
            maxBytes = CaptionParser.LOW_END_MAX_SRT_BYTES,
            maxCues = 250
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("Large valid SRT should succeed cleanly, got $res", res is SrtParseResult.Success)
        val success = res as SrtParseResult.Success
        assertEquals(250, success.cues.size)
        assertTrue(success.truncatedByLimit)
        assertTrue("Streaming large SRT must finish rapidly (${elapsedMs}ms)", elapsedMs < 300L)
        assertEquals("Subtitle line number 1 for performance testing.", success.cues.first().text)
        assertEquals("Subtitle line number 250 for performance testing.", success.cues.last().text)

        // Cancellation test
        val cancelFlag = AtomicBoolean(true)
        val cancelRes = CaptionParser.parseSrtStream(
            inputStream = ByteArrayInputStream(largeSrtBytes),
            isCancelled = { cancelFlag.get() }
        )
        assertTrue(cancelRes is SrtParseResult.Failure)
        assertEquals(SrtImportError.CANCELLED, (cancelRes as SrtParseResult.Failure).error)
    }

    @Test
    fun deviceAdaptiveBudgets_andFitCuesToTimeline_behaveDeterministically() {
        assertEquals(CaptionParser.LOW_END_MAX_SRT_BYTES, CaptionParser.maxSrtBytesForRamMb(2048L))
        assertEquals(CaptionParser.MID_RANGE_MAX_SRT_BYTES, CaptionParser.maxSrtBytesForRamMb(4096L))
        assertEquals(CaptionParser.HIGH_END_MAX_SRT_BYTES, CaptionParser.maxSrtBytesForRamMb(8192L))

        assertTrue(CaptionParser.maxCuesForRamMb(2048L) < CaptionParser.maxCuesForRamMb(4096L))
        assertTrue(CaptionParser.maxCuesForRamMb(4096L) < CaptionParser.maxCuesForRamMb(8192L))

        val cues = listOf(
            CaptionCue("First", 0L, 2_000_000L),
            CaptionCue("Clamped", 4_000_000L, 8_000_000L),
            CaptionCue("Out of range", 6_000_000L, 9_000_000L)
        )
        val fit = CaptionParser.fitCuesToTimeline(
            cues = cues,
            timelineDurationUs = 5_000_000L,
            offsetUs = 0L,
            minDurationUs = 200_000L,
            maxSlots = 10
        )
        assertEquals(2, fit.cuesToAdd.size)
        assertEquals(5_000_000L, fit.cuesToAdd[1].endUs)
        assertEquals(1, fit.skippedOutOfRangeCount)
        assertFalse(fit.cappedBySlotLimit)

        // Slot cap enforcement
        val capped = CaptionParser.fitCuesToTimeline(
            cues = cues,
            timelineDurationUs = 10_000_000L,
            maxSlots = 1
        )
        assertEquals(1, capped.cuesToAdd.size)
        assertTrue(capped.cappedBySlotLimit)
        assertNotNull(capped.cuesToAdd.firstOrNull())
    }
}
