package com.flowcut.app.engine.perf

/**
 * Pure Kotlin tier classification and resource budget policy.
 * Zero android.* dependencies to ensure 100% JVM unit testability.
 */
object TierPolicy {

    /**
     * Maps hardware profile to device tier via [DeviceCapabilityMatrix] (single source of truth).
     */
    fun tier(p: DeviceProfile): Tier = DeviceCapabilityMatrix.resolve(p).tier

    /**
     * Resolves legacy [Tier] directly from an already-resolved [DeviceCapabilityMatrix].
     */
    fun tier(matrix: DeviceCapabilityMatrix): Tier = matrix.tier

    /**
     * Resolves quality and resource budgets based on device profile via [DeviceCapabilityMatrix].
     */
    fun budget(p: DeviceProfile): QualityBudget = DeviceCapabilityMatrix.resolve(p).qualityBudget

    /**
     * Resolves quality and resource budgets directly from an already-resolved [DeviceCapabilityMatrix].
     */
    fun budget(matrix: DeviceCapabilityMatrix): QualityBudget = matrix.qualityBudget
}
