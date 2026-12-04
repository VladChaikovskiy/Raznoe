package com.raznoe.katana

import com.raznoe.katana.model.RawPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A captured tone is replayed byte for byte, so what gets captured and the
 * order it is written back in are the whole correctness story.
 */
class RawPatchTest {

    private val read = mapOf(
        "20 00 06 00" to listOf(1, 60, 80, 50, 50, 50, 50),  // amp block
        "20 00 04 00" to listOf(0, 0, 0, 0, 0),              // FX-BOX selectors
        "20 00 58 00" to listOf(1, 30, 45),                  // noise suppressor
        "7F 00 00 00" to listOf(1),                          // system probe
        "20 10 00 00" to listOf(9, 9, 9),                    // patch metadata
        "00 00 00 00" to listOf(0, 0, 0, 0),                 // identity area
        "10 00 24 00" to listOf(3),
    )

    /** Only the live edit area is worth replaying; the rest is not ours. */
    @Test fun liveAreaOnly_keepsTheAmpAreaAndDropsSystemBlocks() {
        val live = RawPatch.liveAreaOnly(read)
        assertEquals(setOf("20 00 06 00", "20 00 04 00", "20 00 58 00"), live.keys)
    }

    @Test fun liveAreaOnly_ignoresMalformedKeys() {
        val live = RawPatch.liveAreaOnly(
            mapOf("20 00 06" to listOf(1), "zz zz zz zz" to listOf(1), "20 00 06 00" to listOf(1)),
        )
        assertEquals(setOf("20 00 06 00"), live.keys)
    }

    /**
     * The FX-BOX selector block decides which slot each effect occupies, so it
     * has to be written before the slot contents it points at. Sorting by
     * address gets that for free: 04 comes before 06 and the rest.
     */
    @Test fun writeOrder_putsTheSelectorBlockFirst() {
        val order = RawPatch.writeOrder(RawPatch.liveAreaOnly(read)).map { it.first }
        assertEquals("20 00 04 00", order.first())
        assertEquals(listOf("20 00 04 00", "20 00 06 00", "20 00 58 00"), order)
    }

    @Test fun writeOrder_skipsEmptyBlocks() {
        val order = RawPatch.writeOrder(
            mapOf("20 00 06 00" to emptyList(), "20 00 04 00" to listOf(1)),
        )
        assertEquals(1, order.size)
        assertEquals("20 00 04 00", order.first().first)
    }

    @Test fun byteCount_countsEveryCapturedByte() {
        val patch = RawPatch("Тон", RawPatch.liveAreaOnly(read))
        assertEquals(7 + 5 + 3, patch.byteCount)
        assertTrue(patch.blocks.isNotEmpty())
    }

    // ---- full-patch capture: the byte image becomes write blocks ----------

    private fun img(vararg runs: Pair<IntArray, List<Int>>): Map<Int, Int> {
        val m = HashMap<Int, Int>()
        for ((a, bytes) in runs) {
            val base = RawPatch.flat(a[0], a[1], a[2], a[3])
            bytes.forEachIndexed { i, b -> m[base + i] = b }
        }
        return m
    }

    @Test fun fromImage_keepsEveryByteAndNothingElse() {
        val amp = (0 until 40).map { it * 3 % 128 }
        val ns = listOf(1, 40, 30)
        val m = img(intArrayOf(0x20, 0, 0x06, 0) to amp, intArrayOf(0x20, 0, 0x58, 0) to ns)
        val blocks = RawPatch.fromImage(m)
        assertEquals(listOf("20 00 06 00", "20 00 58 00"), blocks.keys.toList())
        assertEquals(amp, blocks["20 00 06 00"])
        assertEquals(ns, blocks["20 00 58 00"])
    }

    @Test fun fromImage_gapStartsNewBlock_neverFillsIt() {
        val m = img(intArrayOf(0x20, 0, 0x0A, 0) to listOf(1, 2, 3), intArrayOf(0x20, 0, 0x0A, 5) to listOf(9))
        val blocks = RawPatch.fromImage(m)
        assertEquals(mapOf("20 00 0A 00" to listOf(1, 2, 3), "20 00 0A 05" to listOf(9)), blocks)
    }

    @Test fun fromImage_splitsAtPageAndSize_withoutLosingBytes() {
        // 300 contiguous bytes from 20 00 10 00 run across three pages.
        val bytes = (0 until 300).map { it % 128 }
        val blocks = RawPatch.fromImage(img(intArrayOf(0x20, 0, 0x10, 0) to bytes), maxBlock = 64)
        assertEquals(bytes, blocks.values.flatten())
        assertTrue(blocks.values.all { it.size <= 64 })
        for (k in blocks.keys) {
            val p = k.split(" ").map { it.toInt(16) }
            val n = blocks.getValue(k).size
            assertTrue("block $k crosses a page", p[3] + n <= 128)
        }
        assertTrue("20 00 11 00" in blocks.keys)
        assertTrue("20 00 12 00" in blocks.keys)
    }

    @Test fun captureThenRestore_writesBackExactlyWhatWasRead() {
        // Simulated amp: a sparse patch image across many sections.
        val amp = HashMap<Int, Int>()
        val rnd = java.util.Random(7)
        for (page in listOf(0x00, 0x04, 0x06, 0x08, 0x0A, 0x10, 0x11, 0x1C, 0x28, 0x34, 0x58)) {
            val len = 5 + rnd.nextInt(120)
            for (i in 0 until len) amp[RawPatch.flat(0x20, 0, page, i)] = rnd.nextInt(128)
        }
        // Capture: replay the 16-byte scan; the amp answers only for bytes it has.
        val seen = HashMap<Int, Int>()
        for (r in com.raznoe.katana.protocol.KatanaParams.GEN3_CAPTURE_SCAN) {
            val base = RawPatch.flat(r.address[0], r.address[1], r.address[2], r.address[3])
            for (i in 0 until r.size) amp[base + i]?.let { seen[base + i] = it }
        }
        val patch = RawPatch("t", RawPatch.fromImage(seen))
        // Restore onto a scrambled amp; every byte must come back.
        val restored = HashMap<Int, Int>()
        for ((key, data) in RawPatch.writeOrder(RawPatch.liveAreaOnly(patch.blocks))) {
            val a = key.split(" ").map { it.toInt(16) }
            val base = RawPatch.flat(a[0], a[1], a[2], a[3])
            data.forEachIndexed { i, b -> restored[base + i] = b }
        }
        assertEquals(amp, restored)
    }

    @Test fun captureScan_coversTheWholeTemporaryPatch() {
        val scan = com.raznoe.katana.protocol.KatanaParams.GEN3_CAPTURE_SCAN
        assertEquals(1024, scan.size)
        val covered = HashSet<Int>()
        for (r in scan) {
            assertEquals(0x20, r.address[0]); assertEquals(0x00, r.address[1])
            assertTrue(r.address[3] + r.size <= 128)
            val base = RawPatch.flat(r.address[0], r.address[1], r.address[2], r.address[3])
            for (i in 0 until r.size) covered += base + i
        }
        assertEquals(128 * 128, covered.size)
    }

    // ---- per-preset volume: exactly one byte changes ------------------------

    @Test fun withByte_changesOnlyThatByte() {
        val blocks = mapOf("20 00 06 00" to listOf(1, 50, 60, 70), "20 00 08 00" to listOf(9, 9))
        val addr = intArrayOf(0x20, 0x00, 0x06, 0x02)
        assertEquals(60, RawPatch.byteAt(blocks, addr))
        val out = RawPatch.withByte(blocks, addr, 85)
        assertEquals(listOf(1, 50, 85, 70), out["20 00 06 00"])
        assertEquals(listOf(9, 9), out["20 00 08 00"])
        assertEquals(85, RawPatch.byteAt(out, addr))
    }

    @Test fun withByte_missingAddressLeavesToneAlone() {
        val blocks = mapOf("20 00 08 00" to listOf(9, 9))
        val addr = intArrayOf(0x20, 0x00, 0x06, 0x02)
        assertEquals(null, RawPatch.byteAt(blocks, addr))
        assertEquals(blocks, RawPatch.withByte(blocks, addr, 85))
    }
}
