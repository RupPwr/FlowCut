package com.flowcut.app.engine.nativeengine

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flowcut.app.core.time.TimeMap
import com.flowcut.app.model.Clip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin

/**
 * Real-device multi-clip preview smoothness and zero-freeze instrumented test:
 *
 * Generates 3 distinct colored/moving 1.5s 720x1280 @ 30fps H.264+AAC MP4 clips
 * (Clip A = Red, Clip B = Green, Clip C = Blue; total = 4.5s), assembles a multi-clip
 * Snapshot v5 timeline alternating Slot 0 <-> Slot 5, and verifies continuous playback
 * across all 3 clips in BOTH:
 *  1. Normal Mode (HW decode, Safe Mode OFF, Perf HUD OFF)
 *  2. Safe Mode ON (SW FFmpeg decode) + 2Hz Perf HUD Polling ON
 */
@RunWith(AndroidJUnit4::class)
class NativePreviewSmoothnessAndNoFreezeInstrumentedTest {

    companion object {
        private const val TAG = "FlowCutPreviewGate"
        private const val CLIP_WIDTH = 720
        private const val CLIP_HEIGHT = 1280
        private const val PREVIEW_WIDTH = 540
        private const val PREVIEW_HEIGHT = 960
        private const val CLIP_DURATION_MS = 1500L
        private const val CLIP_FPS = 30
    }

    @Test
    fun multiClipPlayback_normalAndSafeMode_sustainedFpsZeroFreezesAndSlotHandoff() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue("libflowcut_native.so failed to load", NativeEngineBridge.isNativeLibraryLoaded)

        val ts = System.currentTimeMillis()
        val clipAFile = File(context.cacheDir, "prev_clipA_$ts.mp4")
        val clipBFile = File(context.cacheDir, "prev_clipB_$ts.mp4")
        val clipCFile = File(context.cacheDir, "prev_clipC_$ts.mp4")

        try {
            generateMovingColorMp4(clipAFile, Color.rgb(220, 35, 35))
            generateMovingColorMp4(clipBFile, Color.rgb(35, 200, 55))
            generateMovingColorMp4(clipCFile, Color.rgb(40, 95, 230))

            NativeEngineConfig.resetSafeMode(context)
            NativeEngineBridge.setSafeMode(false)

            val normalReport = runPlaybackPass(
                clipsFiles = listOf(clipAFile, clipBFile, clipCFile),
                safeModeOn = false,
                pollPerfHud = false
            )
            Log.i(TAG, "PREVIEW_NORMAL_MODE: $normalReport")
            assertPassReport("NORMAL", normalReport, expectHardware = true)

            NativeEngineConfig.setSafeModeEnabled(context, true, "instrumented_safe_mode_preview_test")
            NativeEngineBridge.setSafeMode(true)
            val safeReport = runPlaybackPass(
                clipsFiles = listOf(clipAFile, clipBFile, clipCFile),
                safeModeOn = true,
                pollPerfHud = true
            )
            Log.i(TAG, "PREVIEW_SAFE_MODE_HUD: $safeReport")
            assertPassReport("SAFE_MODE_HUD", safeReport, expectHardware = false)
        } finally {
            NativeEngineConfig.resetSafeMode(context)
            NativeEngineBridge.setSafeMode(false)
            try { clipAFile.delete() } catch (_: Throwable) {}
            try { clipBFile.delete() } catch (_: Throwable) {}
            try { clipCFile.delete() } catch (_: Throwable) {}
        }
    }

    private data class PlaybackReport(
        val safeMode: Boolean,
        val displayOutputFrames: Int,
        val sustainedFps: Double,
        val maxFrameGapMs: Long,
        val monotonicClockChecks: Int,
        val clipADecodedFrames: Long,
        val clipBDecodedFrames: Long,
        val clipCDecodedFrames: Long,
        val clipAPtsUs: Long,
        val clipBPtsUs: Long,
        val clipCPtsUs: Long,
        val clipASawDominantColor: Boolean,
        val clipBSawDominantColor: Boolean,
        val clipCSawDominantColor: Boolean,
        val clipAModes: Set<NativeDecodeMode>,
        val clipBModes: Set<NativeDecodeMode>,
        val clipCModes: Set<NativeDecodeMode>,
        val totalDroppedFrames: Long,
        val hudPollCount: Int,
        val anyStalled: Boolean
    )

    private fun assertPassReport(label: String, r: PlaybackReport, expectHardware: Boolean) {
        assertTrue(
            "[$label] Expected sustained FPS >= 15.0 (rendered=${r.displayOutputFrames}, fps=${"%.1f".format(r.sustainedFps)})",
            r.sustainedFps >= 15.0 && r.displayOutputFrames >= 60
        )
        assertTrue(
            "[$label] Max frame gap too large (${r.maxFrameGapMs}ms)",
            r.maxFrameGapMs in 1L..500L
        )
        assertTrue("[$label] MasterClock checks must advance monotonically (${r.monotonicClockChecks})", r.monotonicClockChecks >= 25)
        assertTrue("[$label] Clip A renderedFrames=${r.clipADecodedFrames} too low (froze?)", r.clipADecodedFrames >= 10L)
        assertTrue("[$label] Clip B renderedFrames=${r.clipBDecodedFrames} too low (froze?)", r.clipBDecodedFrames >= 10L)
        assertTrue("[$label] Clip C renderedFrames=${r.clipCDecodedFrames} too low (froze?)", r.clipCDecodedFrames >= 10L)
        assertTrue("[$label] Clip A PTS=${r.clipAPtsUs}us did not advance cleanly", r.clipAPtsUs >= 300_000L)
        assertTrue("[$label] Clip B PTS=${r.clipBPtsUs}us did not advance cleanly", r.clipBPtsUs >= 300_000L)
        assertTrue("[$label] Clip C PTS=${r.clipCPtsUs}us did not advance cleanly", r.clipCPtsUs >= 300_000L)
        assertTrue("[$label] Never observed Clip A Red pixels in rendered preview output", r.clipASawDominantColor)
        assertTrue("[$label] Never observed Clip B Green pixels in rendered preview output", r.clipBSawDominantColor)
        assertTrue("[$label] Never observed Clip C Blue pixels in rendered preview output", r.clipCSawDominantColor)
        assertFalse("[$label] Decoder reported stalled during playback", r.anyStalled)
        if (expectHardware) {
            assertTrue("[$label] Expected HW mode on Clip A (${r.clipAModes})", r.clipAModes.contains(NativeDecodeMode.HW_MEDIACODEC))
            assertTrue("[$label] Expected HW mode on Clip B (${r.clipBModes})", r.clipBModes.contains(NativeDecodeMode.HW_MEDIACODEC))
            assertTrue("[$label] Expected HW mode on Clip C (${r.clipCModes})", r.clipCModes.contains(NativeDecodeMode.HW_MEDIACODEC))
        } else {
            assertTrue("[$label] Expected SW_FFMPEG on Clip A in Safe Mode (${r.clipAModes})", r.clipAModes.contains(NativeDecodeMode.SW_FFMPEG))
            assertTrue("[$label] Expected SW_FFMPEG on Clip B in Safe Mode (${r.clipBModes})", r.clipBModes.contains(NativeDecodeMode.SW_FFMPEG))
            assertTrue("[$label] Expected SW_FFMPEG on Clip C in Safe Mode (${r.clipCModes})", r.clipCModes.contains(NativeDecodeMode.SW_FFMPEG))
            assertTrue("[$label] Expected Perf HUD polling > 0", r.hudPollCount >= 5)
        }
    }

    private fun runPlaybackPass(
        clipsFiles: List<File>,
        safeModeOn: Boolean,
        pollPerfHud: Boolean
    ): PlaybackReport {
        val cbThread = HandlerThread("PreviewGateCallbacks_${if (safeModeOn) "sw" else "hw"}").apply { start() }
        val cbHandler = Handler(cbThread.looper)

        val imageReader = ImageReader.newInstance(
            PREVIEW_WIDTH,
            PREVIEW_HEIGHT,
            PixelFormat.RGBA_8888,
            4
        )
        val outputFrames = AtomicInteger(0)
        val lastFrameMonoMs = AtomicLong(0L)
        val maxGapMs = AtomicLong(0L)
        val sawRed = AtomicInteger(0)
        val sawGreen = AtomicInteger(0)
        val sawBlue = AtomicInteger(0)

        val session = NativeEngineBridge.createSession()
        assertTrue("createSession failed", session > 0L)

        imageReader.setOnImageAvailableListener({ reader ->
            val img = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                val prev = lastFrameMonoMs.getAndSet(now)
                if (prev > 0L) {
                    val gap = now - prev
                    while (true) {
                        val cur = maxGapMs.get()
                        if (gap <= cur || maxGapMs.compareAndSet(cur, gap)) break
                    }
                }
                outputFrames.incrementAndGet()
                val plane = img.planes[0]
                val buf = plane.buffer
                // Avoid sampling border sweep bar; check corner interior pixel (40, 40)
                val offset = 40 * plane.rowStride + 40 * plane.pixelStride
                if (offset + 3 < buf.capacity()) {
                    val r = buf.get(offset).toInt() and 0xFF
                    val g = buf.get(offset + 1).toInt() and 0xFF
                    val b = buf.get(offset + 2).toInt() and 0xFF
                    if (r > g + 70 && r > b + 70) sawRed.incrementAndGet()
                    if (g > r + 60 && g > b + 60) sawGreen.incrementAndGet()
                    if (b > r + 70 && b > g + 60) sawBlue.incrementAndGet()
                }
            } finally {
                img.close()
            }
        }, cbHandler)

        val oesTexIds = IntArray(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
        val surfaceTextures = arrayOfNulls<SurfaceTexture>(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
        val surfaces = arrayOfNulls<Surface>(NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS)
        val pfds = mutableListOf<ParcelFileDescriptor>()

        try {
            val clips = clipsFiles.mapIndexed { idx, f ->
                Clip(
                    id = "gate_clip_${idx + 1}",
                    path = f.absolutePath,
                    durationMs = CLIP_DURATION_MS,
                    width = CLIP_WIDTH,
                    height = CLIP_HEIGHT,
                    rotation = 0,
                    frameRate = CLIP_FPS
                )
            }
            val timeMaps = clips.associate { c ->
                c.id to TimeMap(0L, CLIP_DURATION_MS * 1000L, 1, 1)
            }
            val snapshot = NativeTimelineSnapshotMapper.buildSnapshot(
                version = 1L,
                clips = clips,
                overlays = emptyList(),
                aspectRatio = 9f / 16f,
                clipTimeMaps = timeMaps,
                canvasFps = CLIP_FPS.toFloat()
            )
            val (snapBuf, snapBytes) = NativeTimelineSnapshotMapper.serializeToDirectBuffer(snapshot)
            val diff = NativeEngineBridge.applyTimelineSnapshot(session, snapBuf, snapBytes)
            assertTrue("applyTimelineSnapshot failed", diff.applied)

            NativeEngineBridge.configureVideoPool(session, if (safeModeOn) 0 else 2)
            assertTrue(
                "attachDisplaySurface failed",
                NativeEngineBridge.attachDisplaySurface(
                    handle = session,
                    surface = imageReader.surface,
                    width = PREVIEW_WIDTH,
                    height = PREVIEW_HEIGHT,
                    shortSideCapPx = 720,
                    outOesTexIds = oesTexIds
                )
            )

            for (slot in 0 until NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS) {
                val texId = oesTexIds[slot]
                if (texId <= 0) continue
                val st = SurfaceTexture(texId).apply {
                    setOnFrameAvailableListener({
                        NativeEngineBridge.markSlotFrameAvailable(session, slot)
                    }, cbHandler)
                }
                surfaceTextures[slot] = st
                surfaces[slot] = Surface(st)
                assertTrue(
                    "attachSlotSurfaceTexture failed on slot $slot",
                    NativeEngineBridge.attachSlotSurfaceTexture(session, slot, st)
                )
            }

            val mainItems = snapshot.mainClips
            assertEquals("Expected 3 main clips in snapshot", 3, mainItems.size)
            val layerIds = mainItems.map { it.itemId }

            val audioSpecs = ArrayList<NativeAudioTrackSpec>(mainItems.size)
            mainItems.forEachIndexed { idx, item ->
                val file = File(item.mediaUri)
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pfds.add(pfd)
                val slot = if (idx % 2 == 0) {
                    NativeVideoLayerSpec.MAIN_SLOT_A
                } else {
                    NativeVideoLayerSpec.MAIN_SLOT_B
                }
                val attached = NativeEngineBridge.attachVideoLayer(
                    handle = session,
                    spec = NativeVideoLayerSpec(
                        layerId = item.itemId,
                        isMain = true,
                        zOrder = 0,
                        slotIndex = slot,
                        fd = pfd.fd,
                        length = pfd.statSize,
                        timelineStartUs = item.timelineStartUs,
                        timelineEndUs = item.timelineEndUs,
                        sourceInUs = item.sourceStartUs,
                        playbackRate = 1.0f,
                        targetMaxFps = 30f,
                        disableOperatingRateKey = false,
                        preferSoftwareDecode = safeModeOn
                    ),
                    surface = surfaces[slot]!!
                )
                assertTrue("attachVideoLayer failed for ${item.stableKey} slot=$slot", attached)
                audioSpecs.add(
                    NativeAudioTrackSpec(
                        fd = pfd.fd,
                        length = pfd.statSize,
                        timelineStartUs = item.timelineStartUs,
                        timelineEndUs = item.timelineEndUs,
                        sourceInUs = item.sourceStartUs,
                        volume = 0.5f,
                        muted = false,
                        speed = 1.0f,
                        trackKind = NativeAudioTrackSpec.TRACK_KIND_MAIN
                    )
                )
            }
            assertTrue("configureAudioTracks failed", NativeEngineBridge.configureAudioTracks(session, audioSpecs))

            NativeEngineBridge.seekTo(session, 0L)
            NativeEngineBridge.updateVisibleWindow(session, 0L)
            SystemClock.sleep(120L)

            val startPlayMs = SystemClock.elapsedRealtime()
            assertTrue("play(session) failed", NativeEngineBridge.play(session))

            var lastClockUs = 0L
            var monotonicChecks = 0
            var clipAMaxFrames = 0L
            var clipBMaxFrames = 0L
            var clipCMaxFrames = 0L
            var clipAMaxPts = -1L
            var clipBMaxPts = -1L
            var clipCMaxPts = -1L
            val clipAModes = LinkedHashSet<NativeDecodeMode>()
            val clipBModes = LinkedHashSet<NativeDecodeMode>()
            val clipCModes = LinkedHashSet<NativeDecodeMode>()
            var anyStalled = false
            var hudPolls = 0
            var lastHudPollMs = 0L
            var latestDropped = 0L

            val deadlineMs = startPlayMs + 4800L
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                val nowMs = SystemClock.elapsedRealtime()
                val clockUs = NativeEngineBridge.getMasterClockUs(session)
                assertTrue(
                    "NativeMasterClock went backwards! prev=${lastClockUs}us curr=${clockUs}us",
                    clockUs >= lastClockUs - 1000L
                )
                if (clockUs > lastClockUs) {
                    monotonicChecks++
                }
                lastClockUs = clockUs

                when {
                    clockUs < 1_450_000L -> {
                        val s = NativeEngineBridge.getLayerStats(session, layerIds[0])
                        if (s.activeMode != NativeDecodeMode.NONE) clipAModes.add(s.activeMode)
                        clipAMaxFrames = maxOf(clipAMaxFrames, s.renderedFrames)
                        clipAMaxPts = maxOf(clipAMaxPts, s.lastPtsUs)
                        if (s.isStalled) anyStalled = true
                    }
                    clockUs in 1_550_000L..2_950_000L -> {
                        val s = NativeEngineBridge.getLayerStats(session, layerIds[1])
                        if (s.activeMode != NativeDecodeMode.NONE) clipBModes.add(s.activeMode)
                        clipBMaxFrames = maxOf(clipBMaxFrames, s.renderedFrames)
                        clipBMaxPts = maxOf(clipBMaxPts, s.lastPtsUs)
                        if (s.isStalled) anyStalled = true
                    }
                    clockUs >= 3_050_000L -> {
                        val s = NativeEngineBridge.getLayerStats(session, layerIds[2])
                        if (s.activeMode != NativeDecodeMode.NONE) clipCModes.add(s.activeMode)
                        clipCMaxFrames = maxOf(clipCMaxFrames, s.renderedFrames)
                        clipCMaxPts = maxOf(clipCMaxPts, s.lastPtsUs)
                        if (s.isStalled) anyStalled = true
                    }
                }

                if (pollPerfHud && nowMs - lastHudPollMs >= 450L) {
                    val m = NativeEngineBridge.getPerfMetrics(session)
                    latestDropped = m.droppedFrames
                    hudPolls++
                    lastHudPollMs = nowMs
                }

                if (clockUs >= 4_450_000L) break
                SystemClock.sleep(50L)
            }

            NativeEngineBridge.pause(session)
            val elapsedMs = (SystemClock.elapsedRealtime() - startPlayMs).coerceAtLeast(1L)
            if (!pollPerfHud) {
                latestDropped = NativeEngineBridge.getPerfMetrics(session).droppedFrames
            }
            val totalOutFrames = outputFrames.get()
            val fps = totalOutFrames.toDouble() * 1000.0 / elapsedMs.toDouble()

            return PlaybackReport(
                safeMode = safeModeOn,
                displayOutputFrames = totalOutFrames,
                sustainedFps = fps,
                maxFrameGapMs = maxGapMs.get(),
                monotonicClockChecks = monotonicChecks,
                clipADecodedFrames = clipAMaxFrames,
                clipBDecodedFrames = clipBMaxFrames,
                clipCDecodedFrames = clipCMaxFrames,
                clipAPtsUs = clipAMaxPts,
                clipBPtsUs = clipBMaxPts,
                clipCPtsUs = clipCMaxPts,
                clipASawDominantColor = sawRed.get() > 0,
                clipBSawDominantColor = sawGreen.get() > 0,
                clipCSawDominantColor = sawBlue.get() > 0,
                clipAModes = clipAModes,
                clipBModes = clipBModes,
                clipCModes = clipCModes,
                totalDroppedFrames = latestDropped,
                hudPollCount = hudPolls,
                anyStalled = anyStalled
            )
        } finally {
            NativeEngineBridge.detachDisplaySurface(session)
            NativeEngineBridge.destroySession(session)
            for (p in pfds) {
                try { p.close() } catch (_: Throwable) {}
            }
            for (i in 0 until NativeVideoLayerSpec.TOTAL_SURFACE_SLOTS) {
                try { surfaces[i]?.release() } catch (_: Throwable) {}
                try { surfaceTextures[i]?.release() } catch (_: Throwable) {}
            }
            try { imageReader.close() } catch (_: Throwable) {}
            try { cbThread.quitSafely() } catch (_: Throwable) {}
        }
    }

    private fun generateMovingColorMp4(outFile: File, bgColor: Int) {
        val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, CLIP_WIDTH, CLIP_HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, CLIP_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }

        val vEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val aEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        var vTrack = -1
        var aTrack = -1
        var muxStarted = false
        val pendingA = ArrayList<Pair<ByteBuffer, MediaCodec.BufferInfo>>()
        val pendingV = ArrayList<Pair<ByteBuffer, MediaCodec.BufferInfo>>()

        fun maybeStartMuxer() {
            if (!muxStarted && vTrack >= 0 && aTrack >= 0) {
                muxer.start()
                muxStarted = true
                for ((buf, info) in pendingV) muxer.writeSampleData(vTrack, buf, info)
                for ((buf, info) in pendingA) muxer.writeSampleData(aTrack, buf, info)
                pendingV.clear()
                pendingA.clear()
            }
        }

        fun drainCodec(codec: MediaCodec, isVideo: Boolean, eos: Boolean) {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, if (eos) 5000L else 0L)
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos) break
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (isVideo) vTrack = muxer.addTrack(codec.outputFormat)
                    else aTrack = muxer.addTrack(codec.outputFormat)
                    maybeStartMuxer()
                } else if (outIdx >= 0) {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val copy = ByteBuffer.allocateDirect(info.size).apply {
                            put(buf)
                            flip()
                        }
                        val copyInfo = MediaCodec.BufferInfo().apply {
                            set(0, info.size, info.presentationTimeUs, info.flags)
                        }
                        if (muxStarted) {
                            muxer.writeSampleData(if (isVideo) vTrack else aTrack, copy, copyInfo)
                        } else {
                            (if (isVideo) pendingV else pendingA).add(copy to copyInfo)
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }

        val r = Color.red(bgColor)
        val g = Color.green(bgColor)
        val b = Color.blue(bgColor)
        val bgY = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(16, 235).toByte()
        val bgU = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(16, 240).toByte()
        val bgV = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(16, 240).toByte()
        val whiteY = 235.toByte()

        try {
            vEnc.configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            vEnc.start()

            aEnc.configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEnc.start()

            val bgYRow = ByteArray(CLIP_WIDTH) { bgY }
            val whiteYRow = ByteArray(CLIP_WIDTH) { whiteY }
            val bgChromaW = CLIP_WIDTH / 2

            val totalVideoFrames = ((CLIP_DURATION_MS * CLIP_FPS) / 1000L).toInt()
            var frameCursor = 0
            while (frameCursor < totalVideoFrames) {
                val inIdx = vEnc.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val img = vEnc.getInputImage(inIdx)!!
                    try {
                        val barTop = (200 + ((frameCursor.toFloat() / totalVideoFrames.toFloat()) * (CLIP_HEIGHT - 400f))).toInt()
                        val barBottom = (barTop + 32).coerceAtMost(CLIP_HEIGHT)
                        val yPlane = img.planes[0]
                        val yBuf = yPlane.buffer
                        val yRowStride = yPlane.rowStride
                        for (row in 0 until CLIP_HEIGHT) {
                            yBuf.position(row * yRowStride)
                            yBuf.put(if (row in barTop until barBottom) whiteYRow else bgYRow)
                        }
                        val uPlane = img.planes[1]
                        val vPlane = img.planes[2]
                        val uBuf = uPlane.buffer
                        val vBuf = vPlane.buffer
                        val uvRowStride = uPlane.rowStride
                        val uvPixelStride = uPlane.pixelStride
                        if (uvPixelStride == 1) {
                            val uRow = ByteArray(bgChromaW) { bgU }
                            val vRow = ByteArray(bgChromaW) { bgV }
                            for (row in 0 until CLIP_HEIGHT / 2) {
                                uBuf.position(row * uPlane.rowStride)
                                uBuf.put(uRow)
                                vBuf.position(row * vPlane.rowStride)
                                vBuf.put(vRow)
                            }
                        } else {
                            for (row in 0 until CLIP_HEIGHT / 2) {
                                val baseU = row * uvRowStride
                                val baseV = row * vPlane.rowStride
                                var off = 0
                                for (col in 0 until bgChromaW) {
                                    uBuf.put(baseU + off, bgU)
                                    vBuf.put(baseV + off, bgV)
                                    off += uvPixelStride
                                }
                            }
                        }
                    } finally {
                        img.close()
                    }
                    val ptsUs = (frameCursor.toLong() * 1_000_000L) / CLIP_FPS.toLong()
                    vEnc.queueInputBuffer(inIdx, 0, CLIP_WIDTH * CLIP_HEIGHT * 3 / 2, ptsUs, 0)
                    frameCursor++
                }
                drainCodec(vEnc, isVideo = true, eos = false)
            }
            while (true) {
                val eosV = vEnc.dequeueInputBuffer(5000L)
                if (eosV >= 0) {
                    val ptsUs = (totalVideoFrames.toLong() * 1_000_000L) / CLIP_FPS.toLong()
                    vEnc.queueInputBuffer(eosV, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drainCodec(vEnc, isVideo = true, eos = false)
            }

            // Encode 1.5s of clean 48kHz stereo 440Hz PCM into AAC
            val totalAudioSamples = ((CLIP_DURATION_MS * 48_000L) / 1000L).toInt()
            var sampleCursor = 0
            val chunkSamples = 1024
            val pcmBytes = ByteArray(chunkSamples * 4)
            while (sampleCursor < totalAudioSamples) {
                val inIdx = aEnc.dequeueInputBuffer(5000L)
                if (inIdx >= 0) {
                    val inBuf = aEnc.getInputBuffer(inIdx)!!
                    val n = minOf(chunkSamples, totalAudioSamples - sampleCursor)
                    var bi = 0
                    for (s in 0 until n) {
                        val t = (sampleCursor + s).toDouble() / 48_000.0
                        val v = (sin(2.0 * PI * 440.0 * t) * 4000.0).toInt().toShort()
                        val lo = (v.toInt() and 0xFF).toByte()
                        val hi = ((v.toInt() ushr 8) and 0xFF).toByte()
                        pcmBytes[bi++] = lo; pcmBytes[bi++] = hi
                        pcmBytes[bi++] = lo; pcmBytes[bi++] = hi
                    }
                    inBuf.clear()
                    inBuf.put(pcmBytes, 0, n * 4)
                    val ptsUs = (sampleCursor.toLong() * 1_000_000L) / 48_000L
                    aEnc.queueInputBuffer(inIdx, 0, n * 4, ptsUs, 0)
                    sampleCursor += n
                }
                drainCodec(aEnc, isVideo = false, eos = false)
            }
            while (true) {
                val eosInIdx = aEnc.dequeueInputBuffer(5000L)
                if (eosInIdx >= 0) {
                    aEnc.queueInputBuffer(
                        eosInIdx,
                        0,
                        0,
                        (sampleCursor.toLong() * 1_000_000L) / 48_000L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    break
                }
                drainCodec(aEnc, isVideo = false, eos = false)
            }

            drainCodec(vEnc, isVideo = true, eos = true)
            drainCodec(aEnc, isVideo = false, eos = true)
            if (muxStarted) muxer.stop()
        } finally {
            try { vEnc.stop(); vEnc.release() } catch (_: Throwable) {}
            try { aEnc.stop(); aEnc.release() } catch (_: Throwable) {}
            try { muxer.release() } catch (_: Throwable) {}
        }
    }
}
