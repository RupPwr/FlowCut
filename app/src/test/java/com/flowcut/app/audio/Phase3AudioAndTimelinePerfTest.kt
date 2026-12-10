package com.flowcut.app.audio

import com.flowcut.app.ui.timeline.BoundedTextCache
import org.junit.Assert.assertEquals
import org.junit.Test

class Phase3AudioAndTimelinePerfTest {

    @Test
    fun boundedTextCache_hitsWithoutRecomputingAndEnforcesLruCap() {
        val cache = BoundedTextCache<String, String>(maxEntriesPerBucket = 3, maxBuckets = 2)
        var computeCount = 0

        val v1 = cache.getOrPut("styleA", "00:01") { computeCount++; "layout_1" }
        val v1Again = cache.getOrPut("styleA", "00:01") { computeCount++; "layout_1_new" }
        assertEquals("layout_1", v1)
        assertEquals("layout_1", v1Again)
        assertEquals(1, computeCount)

        // Fill bucket past cap (3): access "00:01" stays recent, "00:02" gets evicted when 4th added
        cache.getOrPut("styleA", "00:02") { computeCount++; "layout_2" }
        cache.getOrPut("styleA", "00:03") { computeCount++; "layout_3" }
        cache.getOrPut("styleA", "00:01") { computeCount++; "should_hit" } // touch 00:01 -> MRU
        assertEquals(3, computeCount)

        cache.getOrPut("styleA", "00:04") { computeCount++; "layout_4" } // evicts 00:02
        assertEquals(3, cache.totalEntries())

        // 00:01 must still be cached (hit), 00:02 must recompute (miss)
        cache.getOrPut("styleA", "00:01") { computeCount++; "recomputed" }
        assertEquals(4, computeCount)
        cache.getOrPut("styleA", "00:02") { computeCount++; "layout_2_recomputed" }
        assertEquals(5, computeCount)
    }
}
