package com.flowcut.app.engine.perf

/**
 * Playback frame pacing parameters resolved from real display refresh rate, Android SDK version,
 * and device hardware capabilities.
 *
 * Pure Kotlin (zero android.* imports) for deterministic JVM unit testing.
 */
data class PlaybackFramePacing(
    /**
     * Minimum interval (ns) between consecutive `GLSurfaceView.requestRender()` calls during
     * [com.flowcut.app.core.playback.PlayMode.PLAYING].
     *
     * - 0L on 60Hz and 90Hz displays (never introduces 45Hz beat judder on 90Hz panels).
     * - 14.5ms on >=110Hz (120Hz/144Hz) displays so playback locks onto exact 2:1 60.0Hz vsync
     *   cadence, eliminating 8.33ms `isGlDrawInFlight` beat-frequency stuttering and redundant
     *   duplicate GPU draws of 24/30/60fps video.
     */
    val minPlaybackRenderIntervalNs: Long,
    /**
     * Target `Surface.setFrameRate(...)` hint for Android 11–16 (API 30–36).
     * `0f` clears / skips voting so already-smooth 60Hz/90Hz Android 11–14 devices keep native cadence.
     */
    val preferredSurfaceFrameRateHz: Float
)

/**
 * Safe, Android-version- and VPU-aware MediaFormat configuration hints for Main Clip decoding.
 */
data class MainCodecConfigHints(
    val priority: Int,
    val operatingRate: Int,
    val useLowLatency: Boolean,
    val disableOperatingRateKey: Boolean = false
)

/**
 * Cross-device adaptive preview policy spanning Android 11 (API 30) through Android 16 (API 36)
 * across entry-level single-VPU phones (e.g. Unisoc T700 / Helio G80), mid-range 5G phones
 * (e.g. Dimensity 810 / 120Hz Android 16 devices), and flagship SoCs.
 *
 * Strictly governs LIVE PREVIEW only — Final Export quality and resolution are never modified.
 */
object PreviewAdaptivePolicy {

    /**
     * 14.5ms threshold cleanly bridges 1x (8.33ms) and 2x (16.67ms) 120Hz Choreographer ticks
     * so every 2nd tick renders at rock-solid 60.0Hz without skipping into 40Hz/30Hz.
     */
    const val HIGH_REFRESH_60HZ_PACE_NS: Long = 14_500_000L

    /** Cooldown before retrying a transiently failed PIP stream decoder (e.g. Android 11 reclaim). */
    const val STREAM_RECOVERY_COOLDOWN_MS: Long = 2_500L

    /** Maximum automatic stream recovery retries per PIP item before staying on retriever fallback. */
    const val MAX_STREAM_RECOVERY_RETRIES: Int = 2

    /**
     * Resolves live preview playback frame pacing for the active display and Android version.
     *
     * Key invariants:
     * - 60Hz displays (e.g. Redmi 9 Prime) and 90Hz displays (e.g. Xiaomi Note 11T 5G, Moto E40):
     *   `minPlaybackRenderIntervalNs = 0L` — NEVER introduces uneven 45Hz cadence on 90Hz panels.
     * - 120Hz+ displays (e.g. OPPO K14x 5G Android 16, flagship 120Hz phones): locks GL playback
     *   draws to exact 2:1 60Hz cadence AND votes `60f` via `Surface.setFrameRate` (seamless on
     *   API 31+) so Android 15/16 Adaptive Refresh Rate (ARR) never oscillates 60↔90↔120Hz mid-play.
     */
    /**
     * Zero-allocation primitive hot-path helper for `FrameDriver.onRequestRender` (Rule R10).
     * Returns [HIGH_REFRESH_60HZ_PACE_NS] on >=110Hz (120Hz/144Hz) panels and `0L` on 60Hz/90Hz.
     */
    fun resolvePlaybackRenderIntervalNs(displayRefreshHz: Float): Long {
        if (!displayRefreshHz.isFinite() || displayRefreshHz < 110f) return 0L
        return HIGH_REFRESH_60HZ_PACE_NS
    }

    fun resolvePlaybackFramePacing(
        displayRefreshHz: Float,
        sdk: Int,
        contentFps: Int = 30
    ): PlaybackFramePacing {
        val safeHz = if (displayRefreshHz.isFinite() && displayRefreshHz > 0f) displayRefreshHz else 60f
        if (safeHz >= 110f) {
            return PlaybackFramePacing(
                minPlaybackRenderIntervalNs = HIGH_REFRESH_60HZ_PACE_NS,
                preferredSurfaceFrameRateHz = if (sdk >= 30) 60f else 0f
            )
        }
        // On Android 15/16 (API 35+) 90Hz ARR panels, voting 60Hz for standard 30/60fps video
        // keeps SurfaceFlinger from hunting between 60Hz and 90Hz while leaving Android 11-14 untouched.
        val arrSurfaceVote = if (sdk >= 35 && safeHz >= 85f && contentFps <= 60) 60f else 0f
        return PlaybackFramePacing(
            minPlaybackRenderIntervalNs = 0L,
            preferredSurfaceFrameRateHz = arrSurfaceVote
        )
    }

    /**
     * Resolves live preview `SurfaceView` fixed buffer short-side pixels.
     *
     * - Entry-level single-VPU / LOW-tier devices (Mali-G52 MC2, 4GB RAM): uses 540p when PIP
     *   layers are present or under governor pressure — cutting fragment fill-rate & DRAM bandwidth
     *   by ~44% while remaining sharp inside a ~360dp phone preview viewport.
     * - Mid-Range (Xiaomi Note 11T 5G, OPPO K14x 5G) and High-End/Flagship: full 720p preview.
     * - Final Export is completely isolated and unaffected.
     */
    fun resolvePreviewSurfaceShortSidePx(
        device: DeviceProfile,
        tier: Tier = DeviceCapabilityMatrix.resolve(device).tier,
        hasVideoPips: Boolean = false,
        governorLevel: Level = Level.FULL
    ): Int = resolvePreviewSurfaceShortSidePx(
        matrix = DeviceCapabilityMatrix.resolve(device),
        tierOverride = tier,
        hasVideoPips = hasVideoPips,
        governorLevel = governorLevel
    )

    fun resolvePreviewSurfaceShortSidePx(
        matrix: DeviceCapabilityMatrix,
        tierOverride: Tier = matrix.tier,
        hasVideoPips: Boolean = false,
        governorLevel: Level = Level.FULL
    ): Int {
        val baseShortSide = when {
            tierOverride == Tier.LOW || matrix.isSingleVpu ->
                if (hasVideoPips || governorLevel != Level.FULL || matrix.gpuTier == GpuTier.LOW) 540 else 640
            governorLevel == Level.MINIMAL && hasVideoPips && tierOverride == Tier.MID -> 600
            else -> 720
        }
        val learnedCap = matrix.quirks.previewResolutionCap
        return if (learnedCap != null && learnedCap >= 360) minOf(baseShortSide, learnedCap) else baseShortSide
    }

    /**
     * Resolves safe hardware MediaCodec hints for Main Clip (`FrameSource`) across Android 11–16.
     *
     * - Android 15/16 (API 35/36, e.g. OPPO K14x 5G): uses bounded realistic operating rate
     *   (60–120fps instead of `Short.MAX_VALUE` = 32767) and lets Codec2 pipeline output frames
     *   (`useLowLatency = false`) to avoid ColorOS/Codec2 operating-rate clamping and bursty stalls.
     * - Constrained single-VPU SoCs (e.g. Helio G80 / Unisoc T700): uses bounded operating rate
     *   and allows VPU pipelining so Main Clip + PIP never deadlock on the shared VPU block.
     * - Chipsets/OEMs flagged by [DeviceQuirks.disableOperatingRateKey] omit `KEY_OPERATING_RATE`
     *   entirely so buggy vendor HALs never hang on `configure()`.
     * - Proven Android 11–14 mid/high devices (e.g. Xiaomi Note 11T 5G Android 13): preserves
     *   existing full-speed configuration unchanged.
     */
    fun resolveMainCodecConfigHints(
        device: DeviceProfile,
        clipFps: Int = 30
    ): MainCodecConfigHints = resolveMainCodecConfigHints(
        matrix = DeviceCapabilityMatrix.resolve(device),
        clipFps = clipFps
    )

    fun resolveMainCodecConfigHints(
        matrix: DeviceCapabilityMatrix,
        clipFps: Int = 30
    ): MainCodecConfigHints {
        val device = matrix.profile
        val safeFps = clipFps.coerceIn(24, 60)
        val disableOpRate = matrix.quirks.disableOperatingRateKey
        if (device.sdk >= 35 || matrix.isSingleVpu || disableOpRate) {
            return MainCodecConfigHints(
                priority = 0,
                operatingRate = (safeFps * 2).coerceIn(60, 120),
                useLowLatency = false,
                disableOperatingRateKey = disableOpRate
            )
        }
        return MainCodecConfigHints(
            priority = 0,
            operatingRate = Short.MAX_VALUE.toInt(),
            useLowLatency = device.sdk >= 30,
            disableOperatingRateKey = false
        )
    }

    /**
     * Computes real remaining hardware VPU pixel-rate budget (pixels/sec) available to PIP layers
     * after reserving Main Clip's decode headroom.
     *
     * Uses real probed [DeviceProfile.hwAvcDecMaxPps] (from API 29+ PerformancePoints) when
     * available; falls back cleanly to tier defaults when `hwAvcDecMaxPps == 0L`.
     */
    fun computeEffectivePipVpuBudgetPps(
        device: DeviceProfile,
        tier: Tier = DeviceCapabilityMatrix.resolve(device).tier
    ): Long = computeEffectivePipVpuBudgetPps(
        matrix = DeviceCapabilityMatrix.resolve(device),
        tierOverride = tier
    )

    fun computeEffectivePipVpuBudgetPps(
        matrix: DeviceCapabilityMatrix,
        tierOverride: Tier = matrix.tier
    ): Long {
        val probedPps = matrix.profile.hwAvcDecMaxPps
        if (probedPps > 0L) {
            val mainReservePps = when {
                probedPps <= 150_000_000L -> 85_000_000L
                probedPps <= 260_000_000L -> 125_000_000L
                else -> 130_000_000L
            }
            return (probedPps - mainReservePps).coerceAtLeast(18_000_000L)
        }
        if (matrix.isSingleVpu) return 35_000_000L
        return when (tierOverride) {
            Tier.LOW -> 35_000_000L
            Tier.MID -> 80_000_000L
            Tier.HIGH -> 190_000_000L
        }
    }

    /**
     * Computes the maximum hardware PIP decoder instances safe for this SoC's real VPU throughput.
     * Prevents inflated HAL `maxSupportedInstances` (16–32 on Helio G80 / Unisoc T700) from
     * over-subscribing single-VPU hardware with raw multi-stream decoding, and routes straight to
     * software decode when [DeviceQuirks.preferSoftwarePipDecode] is active.
     */
    fun computeEffectiveMaxHwPipDecoders(
        device: DeviceProfile,
        tier: Tier = DeviceCapabilityMatrix.resolve(device).tier,
        reservedMainInstances: Int = 3
    ): Int = computeEffectiveMaxHwPipDecoders(
        matrix = DeviceCapabilityMatrix.resolve(device),
        tierOverride = tier,
        reservedMainInstances = reservedMainInstances
    )

    fun computeEffectiveMaxHwPipDecoders(
        matrix: DeviceCapabilityMatrix,
        tierOverride: Tier = matrix.tier,
        reservedMainInstances: Int = 3
    ): Int {
        if (matrix.quirks.preferSoftwarePipDecode) return 0
        val hwInstances = matrix.profile.hwAvcDecInstances.coerceAtLeast(1)
        val spareHw = (hwInstances - reservedMainInstances).coerceAtLeast(0)
        val baseMaxHw = when {
            matrix.isSingleVpu -> if (hwInstances >= 4) 1 else 0
            tierOverride == Tier.LOW -> if (hwInstances >= 5) 1 else 0
            tierOverride == Tier.MID -> spareHw.coerceIn(0, 2)
            else -> spareHw.coerceIn(0, 4)
        }
        val learnedPipCap = matrix.quirks.maxSafeConcurrentPipCap
        return if (learnedPipCap != null) minOf(baseMaxHw, learnedPipCap.coerceAtLeast(0)) else baseMaxHw
    }

    /**
     * Resolves the adaptive PIP update FPS cap for [EditorViewModel]'s periodic governor tick
     * without prematurely slashing MID/HIGH devices down to 15fps on minor transient pressure.
     */
    fun resolveGovernorPipUpdateFps(
        tier: Tier,
        baseBudgetFps: Int,
        governorLevel: Level
    ): Int {
        return when (governorLevel) {
            Level.FULL -> baseBudgetFps
            Level.REDUCED -> when (tier) {
                Tier.LOW -> minOf(baseBudgetFps, 15)
                Tier.MID -> minOf(baseBudgetFps, 24)
                Tier.HIGH -> minOf(baseBudgetFps, 30)
            }
            Level.MINIMAL -> when (tier) {
                Tier.LOW -> 12
                Tier.MID -> 15
                Tier.HIGH -> 20
            }
        }
    }

    /**
     * Returns true when a PIP stream that previously failed (e.g. transient Android 11 resource
     * reclaim or cold-start stall) should be allowed a bounded clean SW-first recovery attempt
     * instead of remaining permanently disabled for the rest of the session.
     */
    fun shouldAllowStreamRecoveryRetry(
        failedAtMs: Long,
        nowMs: Long,
        retryCount: Int
    ): Boolean {
        if (retryCount >= MAX_STREAM_RECOVERY_RETRIES) return false
        if (failedAtMs <= 0L) return true
        return (nowMs - failedAtMs) >= STREAM_RECOVERY_COOLDOWN_MS
    }
}
