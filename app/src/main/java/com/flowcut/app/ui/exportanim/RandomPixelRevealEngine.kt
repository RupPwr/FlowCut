package com.flowcut.app.ui.exportanim

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Represents a single micro-pixel cluster on the circular semiconductor wafer.
 *
 * @property cellId Dense index in `0 until totalCells`
 * @property gridX Column index in `0 until gridSize`
 * @property gridY Row index in `0 until gridSize`
 * @property normX Normalized horizontal coordinate inside wafer circle `[-1f, 1f]`
 * @property normY Normalized vertical coordinate inside wafer circle `[-1f, 1f]`
 */
data class WaferPixelCell(
    val cellId: Int,
    val gridX: Int,
    val gridY: Int,
    val normX: Float,
    val normY: Float
)

/**
 * Pure-Kotlin Random Pixel Reveal Engine.
 *
 * Guarantees:
 * 1. **Non-Linear, Non-Directional Printing**: Pixels/micro-clusters never sweep left-to-right
 *    or top-to-bottom. A deterministic Fisher-Yates permutation with organic micro-cluster
 *    pairing scatters printing simultaneously across all quadrants of the circular wafer.
 * 2. **Exact Progress Completeness**:
 *    - At `progress == 0.0f`, `revealedCount == 0`.
 *    - At `progress == 1.0f`, `revealedCount == totalCells` (100% of wafer pixels revealed).
 * 3. **Zero Per-Frame Allocations**: Uses primitive `IntArray` and `FloatArray` buffers so the
 *    60 FPS render loop never triggers GC pressure on Android 11+ low-RAM devices.
 */
class RandomPixelRevealEngine(
    val gridSize: Int = DEFAULT_GRID_SIZE,
    seed: Long = System.nanoTime()
) {
    companion object {
        const val DEFAULT_GRID_SIZE = 44
        const val LOW_RAM_GRID_SIZE = 32
        const val IGNITION_FLASH_DURATION_SEC = 0.42f
    }

    /** All active cells lying inside the circular semiconductor wafer mask. */
    val cells: Array<WaferPixelCell>

    /** Total number of circular wafer cells to print across `0.0f..1.0f`. */
    val totalCells: Int

    /**
     * Randomized reveal permutation: `revealOrder[rank] = cellId`.
     * Printing proceeds by advancing `revealedCount` through this shuffled sequence.
     */
    val revealOrder: IntArray

    /** Inverse lookup: `revealRankOfCell[cellId] = rank`. */
    val revealRankOfCell: IntArray

    /**
     * Timestamp (in animation seconds) when each `cellId` was revealed (`-1f` if unexposed).
     * Used by the wafer renderer to compute incandescent EUV burn-in flash decay.
     */
    val revealTimeSec: FloatArray

    /** Current number of revealed cells (`0..totalCells`). */
    var revealedCount: Int = 0
        private set

    /**
     * Ring buffer of the most recently revealed `cellId`s so multiple scanning beams
     * can lock onto newly printing random locations simultaneously.
     */
    private val recentRevealedRing = IntArray(64) { -1 }
    private var recentHead = 0
    private var recentSize = 0

    init {
        val list = ArrayList<WaferPixelCell>(gridSize * gridSize)
        val half = gridSize * 0.5f
        // Slight radius margin (0.985f) produces crisp stepped silicon die boundary like a real wafer
        val maxRadiusSq = 0.985f * 0.985f
        var id = 0
        for (gy in 0 until gridSize) {
            val ny = ((gy + 0.5f) - half) / half
            for (gx in 0 until gridSize) {
                val nx = ((gx + 0.5f) - half) / half
                if (nx * nx + ny * ny <= maxRadiusSq) {
                    list.add(
                        WaferPixelCell(
                            cellId = id++,
                            gridX = gx,
                            gridY = gy,
                            normX = nx,
                            normY = ny
                        )
                    )
                }
            }
        }
        cells = list.toTypedArray()
        totalCells = cells.size
        revealOrder = IntArray(totalCells)
        revealRankOfCell = IntArray(totalCells)
        revealTimeSec = FloatArray(totalCells) { -1f }

        reseed(seed)
    }

    /**
     * Generates a fresh randomized pixel & micro-cluster printing sequence and resets
     * all cells to unexposed photoresist state.
     */
    fun reseed(seed: Long = System.nanoTime()) {
        val rng = Random(seed)
        val visited = BooleanArray(totalCells)
        val gridToCell = IntArray(gridSize * gridSize) { -1 }
        for (c in cells) {
            gridToCell[c.gridY * gridSize + c.gridX] = c.cellId
        }

        // Step 1: Build completely shuffled pool of all wafer cell IDs (Fisher-Yates)
        val pool = IntArray(totalCells) { it }
        for (i in totalCells - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = pool[i]
            pool[i] = pool[j]
            pool[j] = tmp
        }

        // Step 2: Interleave single random pixels with occasional tiny 2-3 pixel micro-clusters
        // scattered across all 4 quadrants so printing looks like authentic multi-die EUV exposure
        // while preserving full global spatial randomness.
        val neighborDx = intArrayOf(1, -1, 0, 0)
        val neighborDy = intArrayOf(0, 0, 1, -1)
        var writeIdx = 0

        for (i in 0 until totalCells) {
            val rootId = pool[i]
            if (visited[rootId]) continue
            visited[rootId] = true
            revealOrder[writeIdx++] = rootId

            // 38% chance to expose 1-2 adjacent micro-die pixels right beside this random hit
            if (rng.nextFloat() < 0.38f && writeIdx < totalCells) {
                val root = cells[rootId]
                val extraCount = if (rng.nextFloat() < 0.35f) 2 else 1
                var added = 0
                val startDir = rng.nextInt(4)
                for (d in 0 until 4) {
                    if (added >= extraCount || writeIdx >= totalCells) break
                    val dir = (startDir + d) and 3
                    val nx = root.gridX + neighborDx[dir]
                    val ny = root.gridY + neighborDy[dir]
                    if (nx in 0 until gridSize && ny in 0 until gridSize) {
                        val nId = gridToCell[ny * gridSize + nx]
                        if (nId >= 0 && !visited[nId]) {
                            visited[nId] = true
                            revealOrder[writeIdx++] = nId
                            added++
                        }
                    }
                }
            }
        }

        // Build inverse lookup & clear state
        for (rank in 0 until totalCells) {
            revealRankOfCell[revealOrder[rank]] = rank
        }
        resetRevealState()
    }

    /**
     * Clears exposed timestamps without reshuffling the order.
     */
    fun resetRevealState() {
        revealedCount = 0
        revealTimeSec.fill(-1f)
        recentRevealedRing.fill(-1)
        recentHead = 0
        recentSize = 0
    }

    /**
     * Synchronizes revealed pixel count strictly to [progress] (`0.0f..1.0f`).
     *
     * @return Number of newly exposed cells during this frame (`>= 0`).
     */
    fun updateForProgress(progress: Float, nowSec: Float): Int {
        val clamped = progress.coerceIn(0f, 1f)
        val targetCount = when {
            clamped <= 0f -> 0
            clamped >= 0.9995f -> totalCells
            else -> ceil((clamped * totalCells).toDouble()).toInt().coerceIn(0, totalCells)
        }

        if (targetCount < revealedCount) {
            // Explicit rewind (e.g., retry reset)
            for (rank in targetCount until revealedCount) {
                revealTimeSec[revealOrder[rank]] = -1f
            }
            revealedCount = targetCount
            return 0
        }

        val newlyExposed = targetCount - revealedCount
        if (newlyExposed > 0) {
            // Stagger ignition timestamps slightly across a batch so simultaneous pops feel fluid
            val spreadSec = min(0.06f, newlyExposed * 0.002f)
            for (i in 0 until newlyExposed) {
                val rank = revealedCount + i
                val cellId = revealOrder[rank]
                val fraction = if (newlyExposed > 1) i.toFloat() / (newlyExposed - 1).toFloat() else 1f
                revealTimeSec[cellId] = max(0f, nowSec - spreadSec * (1f - fraction))

                recentRevealedRing[recentHead] = cellId
                recentHead = (recentHead + 1) % recentRevealedRing.size
                if (recentSize < recentRevealedRing.size) recentSize++
            }
            revealedCount = targetCount
        }
        return newlyExposed
    }

    /**
     * Returns whether a specific cell has been exposed.
     */
    fun isRevealed(cellId: Int): Boolean = revealTimeSec[cellId] >= 0f

    /**
     * Returns normalized ignition flash intensity `[0f, 1f]` for a cell at `nowSec`.
     * `1.0f` = freshly laser-struck incandescent flash; `0.0f` = settled crisp video pixel.
     */
    fun ignitionIntensity(cellId: Int, nowSec: Float): Float {
        val t = revealTimeSec[cellId]
        if (t < 0f) return 0f
        val age = nowSec - t
        if (age <= 0f) return 1f
        if (age >= IGNITION_FLASH_DURATION_SEC) return 0f
        val linear = 1f - (age / IGNITION_FLASH_DURATION_SEC)
        return linear * linear
    }

    /**
     * Picks a target cell for a specific scanning beam slot (`beamIndex`), preferring
     * freshly revealed random cells so beams visually ignite the exact pixels appearing,
     * and falling back to upcoming frontier cells during brief encoder pauses (without
     * revealing them prematurely!).
     */
    fun pickBeamTargetCell(beamIndex: Int, hopSequence: Int): WaferPixelCell {
        if (totalCells == 0) return WaferPixelCell(0, 0, 0, 0f, 0f)

        // 1. Prefer recently revealed random cells distributed across beam slots
        if (recentSize > 0) {
            val lookback = (beamIndex * 7 + hopSequence * 3) % recentSize
            val ringIdx = (recentHead - 1 - lookback + recentRevealedRing.size) % recentRevealedRing.size
            val cellId = recentRevealedRing[ringIdx]
            if (cellId in 0 until totalCells) {
                return cells[cellId]
            }
        }

        // 2. Otherwise inspect upcoming unexposed frontier cells (pure visual targeting; no fake reveal)
        val remaining = totalCells - revealedCount
        val rank = if (remaining > 0) {
            val window = min(remaining, 96)
            val offset = ((beamIndex * 19 + hopSequence * 13) % window).let { if (it < 0) it + window else it }
            (revealedCount + offset).coerceIn(0, totalCells - 1)
        } else {
            ((beamIndex * 23 + hopSequence * 17) % totalCells).let { if (it < 0) it + totalCells else it }
        }
        return cells[revealOrder[rank]]
    }
}
