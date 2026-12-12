package com.flowcut.app.audio

import android.content.Context
import android.os.Process
import com.flowcut.app.engine.perf.MemoryPressureCoordinator
import com.flowcut.app.engine.perf.MemoryPressureLevel
import com.flowcut.app.engine.perf.MemoryTrimParticipant
import com.flowcut.app.shared.BackgroundWorkGate
import com.flowcut.app.storage.StillClipMediaDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * WaveformData holds normalized [0.0f..1.0f] amplitude peaks for an audio track.
 * Immutable and pre-allocated so TimelineCanvas onDraw can iterate peaks with zero heap allocation.
 */
class WaveformData(
    val samplesPerSec: Int,
    val peaks: FloatArray
)

/**
 * WaveformService manages background audio waveform extraction and disk caching.
 *
 * Enforces Rule R10:
 * - Lock-free, zero-allocation peek() reads for 60/120fps timeline rendering.
 * - Compact binary disk persistence (1 byte per peak): loads 5-min waveform in < 1 ms.
 * - Streaming PCM accumulator keeps decode memory footprint < 16 KB during decoding.
 */
class WaveformService(
    val diskDir: File,
    private val scope: CoroutineScope,
    val samplesPerSec: Int = DEFAULT_SAMPLES_PER_SEC,
    private val appContext: Context? = null
) : MemoryTrimParticipant {
    constructor(
        context: Context,
        scope: CoroutineScope,
        samplesPerSec: Int = DEFAULT_SAMPLES_PER_SEC
    ) : this(
        context.noBackupFilesDir.resolve("waveforms"),
        scope,
        samplesPerSec,
        context.applicationContext
    )

    // Copy-on-write memory cache: reads are strictly lock-free and zero-allocation (Rule R10)
    @Volatile
    private var ready: Map<String, WaveformData> = emptyMap()

    // Optional project-scoped draft cache (`filesDir/drafts/{projectId}/cache/waveforms/`)
    @Volatile
    private var projectDiskDir: File? = activeProjectCacheDir

    private val inFlight = ConcurrentHashMap<String, Job>()
    // Tracks silent video clips (no audio track) so scrolling/editing doesn't re-probe MediaExtractor endlessly
    private val noAudioPaths = ConcurrentHashMap.newKeySet<String>()

    var onGeneratingChanged: ((Boolean) -> Unit)? = null
    @Volatile
    private var lastGeneratingReported: Boolean = false

    private fun checkGeneratingState() {
        val isGen = inFlight.isNotEmpty()
        if (isGen != lastGeneratingReported) {
            lastGeneratingReported = isGen
            val cb = onGeneratingChanged
            if (cb != null) {
                scope.launch(Dispatchers.Main) { cb(isGen) }
            }
        }
    }

    init {
        activeInstance = this
        MemoryPressureCoordinator.register(this)
        try {
            if (!diskDir.exists()) {
                diskDir.mkdirs()
            }
            projectDiskDir?.let { dir ->
                if (!dir.exists()) dir.mkdirs()
            }
        } catch (_: Throwable) {}
    }

    /**
     * Switches the active project-scoped waveform disk cache directory so reopened drafts
     * reuse cached `.wave` files in <1ms and deleted drafts leave zero orphaned cache files.
     */
    fun setProjectCacheDir(dir: File?) {
        projectDiskDir = dir
        if (dir != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    if (!dir.exists()) dir.mkdirs()
                } catch (_: Throwable) {}
            }
        }
    }

    override fun onMemoryPressure(level: MemoryPressureLevel) {
        when (level) {
            MemoryPressureLevel.SOFT -> trimMemory(20)
            MemoryPressureLevel.AGGRESSIVE -> trimMemory(8)
            MemoryPressureLevel.EMERGENCY -> trimMemory(2)
        }
    }

    /**
     * Hot-path safe read for TimelineCanvas onDraw (Rule R10).
     * Strictly lock-free, zero heap allocation, and zero disk/network I/O.
     */
    fun peek(path: String): WaveformData? = ready[path]

    /**
     * Enqueues background waveform extraction or disk loading for visible clips.
     */
    fun ensure(paths: Collection<String>, onChanged: () -> Unit) {
        for (path in paths) {
            if (path.isEmpty() || ready.containsKey(path) || noAudioPaths.contains(path) || inFlight.containsKey(path)) {
                continue
            }
            if (StillClipMediaDecoder.isDirectStillClipPath(path)) {
                noAudioPaths.add(path)
                continue
            }

            // Use LAZY start + putIfAbsent BEFORE starting so a fast disk-cache hit can never
            // finish and call inFlight.remove(path) before inFlight[path] = job runs!
            var launchedJob: Job? = null
            val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    val key = computeWaveformKey(path)
                    val fileName = "$key.wave"
                    val projDir = projectDiskDir
                    val projFile = projDir?.let { File(it, fileName) }
                    val globalFile = File(diskDir, fileName)

                    // 1. Try project-scoped draft disk cache first, then global cache fallback
                    var data = projFile?.let { readFromDisk(it) } ?: readFromDisk(globalFile)
                    if (data == null) {
                        // 2. Yield while user is actively scrolling, flinging, or playing
                        BackgroundWorkGate.awaitIdle()
                        // 3. Decode from media file (strictly 1 concurrent decode across the app)
                        data = waveformSemaphore.withPermit {
                            BackgroundWorkGate.awaitIdle()
                            decodeAudioWaveform(path)
                        }
                        if (data != null) {
                            BackgroundWorkGate.awaitIdle()
                            try {
                                val targetFile = projFile ?: globalFile
                                writeToDisk(targetFile, data)
                            } catch (_: Throwable) {}
                        } else {
                            // No audio track or un-decodable audio: remember to avoid repeated extractor overhead
                            if (noAudioPaths.size >= MAX_NO_AUDIO_CACHE) {
                                noAudioPaths.clear()
                            }
                            noAudioPaths.add(path)
                        }
                    }

                    if (data != null) {
                        publish(path, data)
                        withContext(Dispatchers.Main) {
                            onChanged()
                        }
                    }
                } catch (_: CancellationException) {
                } catch (_: Throwable) {
                } finally {
                    val self = launchedJob
                    if (self != null) {
                        inFlight.remove(path, self)
                    } else {
                        inFlight.remove(path)
                    }
                    checkGeneratingState()
                }
            }
            launchedJob = job
            if (inFlight.putIfAbsent(path, job) == null) {
                checkGeneratingState()
                job.start()
            } else {
                job.cancel()
            }
        }
    }

    /**
     * Trims in-memory waveforms down to [maxKeep] most-recently published entries under RAM pressure.
     */
    @Synchronized
    fun trimMemory(maxKeep: Int) {
        val target = maxKeep.coerceAtLeast(0)
        if (ready.size <= target) return
        if (target == 0) {
            ready = emptyMap()
            return
        }
        val next = LinkedHashMap(ready)
        while (next.size > target) {
            val oldest = next.keys.firstOrNull() ?: break
            next.remove(oldest)
        }
        ready = next
    }

    /**
     * Clears all in-memory waveform data and cancels pending decode jobs.
     */
    fun clearMemory() {
        MemoryPressureCoordinator.unregister(this)
        if (activeInstance === this) {
            activeInstance = null
        }
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        noAudioPaths.clear()
        ready = emptyMap()
        checkGeneratingState()
    }

    /**
     * Clears all cached binary waveform files on disk.
     */
    fun clearDiskCache() {
        try {
            diskDir.listFiles()?.forEach { file ->
                try { file.delete() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    private fun publish(path: String, data: WaveformData) {
        val next = LinkedHashMap(ready)
        next.remove(path)
        next[path] = data
        while (next.size > MAX_MEMORY_WAVEFORMS) {
            val oldest = next.keys.firstOrNull() ?: break
            next.remove(oldest)
        }
        ready = next
    }

    private fun decodeAudioWaveformNative(path: String): WaveformData? {
        if (!com.flowcut.app.engine.nativeengine.NativeEngineConfig.USE_NATIVE_ENGINE ||
            !com.flowcut.app.engine.nativeengine.NativeEngineBridge.isNativeLibraryLoaded
        ) {
            return null
        }
        return try {
            if (path.startsWith("content://")) {
                val ctx = appContext ?: return null
                val uri = android.net.Uri.parse(path)
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: return null
                try {
                    val length = pfd.statSize
                    val meta = com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadata(pfd.fd, length)
                    if (meta != null && !meta.hasAudio) {
                        return null
                    }
                    val targetSamples = computeNativeTargetSamples(meta?.durationUs ?: 0L)
                    val peaks = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractWaveformPeaks(
                        fd = pfd.fd,
                        length = length,
                        targetSamples = targetSamples
                    )
                    if (peaks != null && peaks.isNotEmpty()) WaveformData(samplesPerSec, peaks) else null
                } finally {
                    try { pfd.close() } catch (_: Throwable) {}
                }
            } else {
                val cleanPath = if (path.startsWith("file://")) {
                    android.net.Uri.parse(path).path ?: path.removePrefix("file://")
                } else {
                    path
                }
                val meta = com.flowcut.app.engine.nativeengine.NativeEngineBridge.probeMediaMetadataFromPath(cleanPath)
                if (meta != null && !meta.hasAudio) {
                    return null
                }
                val targetSamples = computeNativeTargetSamples(meta?.durationUs ?: 0L)
                val peaks = com.flowcut.app.engine.nativeengine.NativeEngineBridge.extractWaveformPeaksFromPath(
                    filePath = cleanPath,
                    targetSamples = targetSamples
                )
                if (peaks != null && peaks.isNotEmpty()) WaveformData(samplesPerSec, peaks) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun computeNativeTargetSamples(durationUs: Long): Int {
        val rawSamples = if (durationUs > 0L) {
            ceil((durationUs / 1_000_000.0) * samplesPerSec).toInt()
        } else {
            samplesPerSec * 10
        }
        return rawSamples.coerceIn(16, 120_000)
    }

    private suspend fun decodeAudioWaveform(path: String): WaveformData? {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}
        return decodeAudioWaveformNative(path)
    }

    companion object {
        @Volatile
        var activeInstance: WaveformService? = null

        @Volatile
        var activeProjectCacheDir: File? = null

        fun setActiveProjectCacheDir(dir: File?) {
            activeProjectCacheDir = dir
            activeInstance?.setProjectCacheDir(dir)
        }

        private val waveformSemaphore = Semaphore(1)
        const val DEFAULT_SAMPLES_PER_SEC = 50
        private const val MAGIC = 0x46435731 // "FCW1"

        /**
         * Pure-Kotlin peak extractor from 16-bit PCM for JVM unit testing without Android mocks.
         */
        fun computePeaksFromPcm16(
            pcmSamples: ShortArray,
            sampleCount: Int,
            sampleRate: Int,
            channels: Int,
            targetSamplesPerSec: Int = DEFAULT_SAMPLES_PER_SEC
        ): FloatArray {
            val ch = channels.coerceAtLeast(1)
            val validSamples = sampleCount.coerceIn(0, pcmSamples.size)
            val totalFrames = validSamples / ch
            if (totalFrames <= 0 || sampleRate <= 0 || targetSamplesPerSec <= 0) {
                return FloatArray(0)
            }

            val framesPerBucket = sampleRate.toDouble() / targetSamplesPerSec.toDouble()
            val totalBuckets = ceil(totalFrames / framesPerBucket).toInt().coerceAtLeast(1)
            val peaks = FloatArray(totalBuckets)

            var currentBucket = 0
            var bucketMax = 0
            var frameInBucket = 0.0

            var idx = 0
            for (f in 0 until totalFrames) {
                var frameMax = 0
                for (c in 0 until ch) {
                    val sample = abs(pcmSamples[idx++].toInt())
                    if (sample > frameMax) {
                        frameMax = sample
                    }
                }
                if (frameMax > bucketMax) {
                    bucketMax = frameMax
                }
                frameInBucket += 1.0

                if (frameInBucket >= framesPerBucket && currentBucket < totalBuckets) {
                    peaks[currentBucket] = (bucketMax.toFloat() / 32767f).coerceIn(0f, 1f)
                    currentBucket++
                    bucketMax = 0
                    frameInBucket -= framesPerBucket
                }
            }

            if (currentBucket < totalBuckets) {
                peaks[currentBucket] = (bucketMax.toFloat() / 32767f).coerceIn(0f, 1f)
            }

            return peaks
        }

        private const val MAX_MEMORY_WAVEFORMS = 32
        private const val MAX_NO_AUDIO_CACHE = 128

        fun computeWaveformKey(path: String): String {
            val file = File(path)
            val size = if (file.exists()) file.length() else 0L
            val mtime = if (file.exists()) file.lastModified() else 0L
            val input = "$path:$size:$mtime"
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(input.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun writeToDisk(file: File, data: WaveformData) {
            file.parentFile?.mkdirs()
            val tempFile = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                DataOutputStream(FileOutputStream(tempFile).buffered()).use { dos ->
                    dos.writeInt(MAGIC)
                    dos.writeInt(data.samplesPerSec)
                    dos.writeInt(data.peaks.size)
                    val buf = ByteArray(data.peaks.size)
                    for (i in data.peaks.indices) {
                        buf[i] = (data.peaks[i] * 255f).roundToInt().coerceIn(0, 255).toByte()
                    }
                    dos.write(buf)
                }
                if (!tempFile.renameTo(file)) {
                    tempFile.copyTo(file, overwrite = true)
                    tempFile.delete()
                }
            } catch (t: Throwable) {
                try { tempFile.delete() } catch (_: Throwable) {}
                throw t
            }
        }

        fun readFromDisk(file: File): WaveformData? {
            if (!file.exists() || file.length() < 12L) return null
            return try {
                DataInputStream(FileInputStream(file).buffered()).use { dis ->
                    val magic = dis.readInt()
                    if (magic != MAGIC) return null
                    val sps = dis.readInt()
                    val count = dis.readInt()
                    if (count < 0 || count > 10_000_000) return null
                    val buf = ByteArray(count)
                    dis.readFully(buf)
                    val peaks = FloatArray(count)
                    for (i in 0 until count) {
                        peaks[i] = (buf[i].toInt() and 0xFF) / 255f
                    }
                    WaveformData(sps, peaks)
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
}

fun computePeaksFromPcm16(
    pcmSamples: ShortArray,
    sampleCount: Int,
    sampleRate: Int,
    channels: Int,
    targetSamplesPerSec: Int = WaveformService.DEFAULT_SAMPLES_PER_SEC
): FloatArray = WaveformService.computePeaksFromPcm16(pcmSamples, sampleCount, sampleRate, channels, targetSamplesPerSec)
