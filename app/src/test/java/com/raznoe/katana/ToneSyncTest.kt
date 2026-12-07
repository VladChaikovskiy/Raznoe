package com.raznoe.katana

import com.raznoe.katana.model.RawPatch
import com.raznoe.katana.model.ToneSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identical-tone guarantees: a capture that loses replies is completed by the
 * retry pass, and a recall that loses writes is detected and repaired.
 */
class ToneSyncTest {

    private fun f(a: Int, b: Int, c: Int, d: Int) = RawPatch.flat(a, b, c, d)

    /** A simulated amp: answers RQ1 with whatever bytes it holds. */
    private fun answer(amp: Map<Int, Int>, ranges: List<com.raznoe.katana.protocol.KatanaParams.ReadRange>,
                       drop: (Int) -> Boolean = { false }): Map<Int, Int> {
        val got = HashMap<Int, Int>()
        ranges.forEachIndexed { i, r ->
            if (drop(i)) return@forEachIndexed
            val base = f(r.address[0], r.address[1], r.address[2], r.address[3])
            for (k in 0 until r.size) amp[base + k]?.let { got[base + k] = it }
        }
        return got
    }

    private fun sampleAmp(): Map<Int, Int> {
        val amp = HashMap<Int, Int>()
        val rnd = java.util.Random(3)
        for (page in listOf(0x04, 0x06, 0x08, 0x0A, 0x10, 0x11, 0x28, 0x34, 0x58)) {
            val len = 10 + rnd.nextInt(110)
            for (i in 0 until len) amp[f(0x20, 0, page, i)] = rnd.nextInt(128)
        }
        // A section in the 20 01 area, which the old capture never read.
        for (i in 0 until 40) amp[f(0x20, 1, 0x02, i)] = rnd.nextInt(128)
        return amp
    }

    @Test fun capture_withLostReplies_isCompletedByRetry() {
        val amp = sampleAmp()
        val scan = com.raznoe.katana.protocol.KatanaParams.GEN3_CAPTURE_SCAN + ToneSync.GEN3_PROBE_HIGH
        // Lose every 7th reply, as a busy Bluetooth link does.
        val image = HashMap(answer(amp, scan) { it % 7 == 3 })
        assertTrue("the first pass really did miss bytes", image.size < amp.size)
        image.putAll(answer(amp, ToneSync.retryRanges(image)))
        assertEquals(amp, image)
    }

    @Test fun recall_detectsAndRepairsDroppedWrites() {
        val amp = sampleAmp()
        val tone = RawPatch.fromImage(amp)
        val expected = ToneSync.expected(tone)
        assertEquals(amp, expected) // 20 01 kept as live area too
        // The amp holds an older tone, and some writes of the recall are lost.
        val onAmp = HashMap(expected.mapValues { (it.value + 5) % 128 })
        RawPatch.writeOrder(tone).forEachIndexed { i, (key, data) ->
            if (i % 4 == 1) return@forEachIndexed
            val a = key.split(" ").map { it.toInt(16) }
            data.forEachIndexed { k, b -> onAmp[f(a[0], a[1], a[2], a[3]) + k] = b }
        }
        val bad = ToneSync.mismatches(expected, answer(onAmp, ToneSync.readBack(expected)))
        assertTrue(bad.isNotEmpty())
        for ((key, data) in ToneSync.repairBlocks(expected, bad)) {
            val a = key.split(" ").map { it.toInt(16) }
            data.forEachIndexed { k, b -> onAmp[f(a[0], a[1], a[2], a[3]) + k] = b }
        }
        assertTrue(ToneSync.mismatches(expected, answer(onAmp, ToneSync.readBack(expected))).isEmpty())
    }

    @Test fun missingReply_countsAsMismatch() {
        val expected = mapOf(f(0x20, 0, 6, 0) to 10, f(0x20, 0, 6, 1) to 11)
        assertEquals(setOf(f(0x20, 0, 6, 1)), ToneSync.mismatches(expected, mapOf(f(0x20, 0, 6, 0) to 10)))
    }

    @Test fun readBack_staysWithinPagesAndBlockSize() {
        val bytes = (0 until 200).associate { f(0x20, 0, 0x10, 0) + it to it % 128 }
        val ranges = ToneSync.readBack(bytes)
        assertEquals(200, ranges.sumOf { it.size })
        assertTrue(ranges.all { it.size <= 64 && it.address[3] + it.size <= 128 })
    }
}
