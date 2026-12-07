package com.raznoe.katana.model

import com.raznoe.katana.protocol.KatanaParams

/**
 * The bookkeeping behind "identical tone": what to read so a capture misses
 * nothing, and how to prove that what the amp holds after a recall is, byte
 * for byte, what was saved. Pure functions, no I/O, so they are unit-tested.
 *
 * Addresses here are "flat": RawPatch.flat(a0, a1, a2, a3), 7 bits per byte.
 */
object ToneSync {

    const val CHUNK = 16

    /**
     * Gen 3's temporary patch may run past 20 00 7F 7F into 20 01 xx xx. Asking
     * one byte at the start of each of those 128 pages is cheap and tells us
     * which of them hold anything; the retry pass then reads them in full.
     */
    val GEN3_PROBE_HIGH: List<KatanaParams.ReadRange> =
        (0 until 128).map { page -> KatanaParams.ReadRange(intArrayOf(0x20, 0x01, page, 0x00), 1) }

    private fun addrOf(flat: Int) = intArrayOf(
        (flat shr 21) and 0x7F, (flat shr 14) and 0x7F, (flat shr 7) and 0x7F, flat and 0x7F,
    )

    /**
     * Second pass of a capture: every 16-byte piece of every page the amp has
     * shown data in, where we hold fewer than 16 bytes. That re-asks pieces
     * whose reply was lost (Bluetooth drops them under load) and reads in full
     * the pages the probe found. A piece that is legitimately short (end of a
     * section) is asked once more and simply comes back short again.
     */
    fun retryRanges(image: Map<Int, Int>): List<KatanaParams.ReadRange> {
        val pages = image.keys.map { it shr 7 }.toSortedSet()
        val out = ArrayList<KatanaParams.ReadRange>()
        for (page in pages) {
            for (off in 0 until 128 step CHUNK) {
                val base = (page shl 7) + off
                val have = (0 until CHUNK).count { (base + it) in image }
                if (have < CHUNK) out += KatanaParams.ReadRange(addrOf(base), CHUNK)
            }
        }
        return out
    }

    /** A tone's bytes as flat address -> value (temporary-patch area only). */
    fun expected(blocks: Map<String, List<Int>>): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        for ((key, data) in RawPatch.liveAreaOnly(blocks)) {
            val a = key.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16) }
            if (a.size != 4) continue
            val base = RawPatch.flat(a[0], a[1], a[2], a[3])
            data.forEachIndexed { i, b -> out[base + i] = b and 0x7F }
        }
        return out
    }

    /** Read-back requests covering exactly [bytes] (≤ 64 bytes each, page-bounded). */
    fun readBack(bytes: Map<Int, Int>): List<KatanaParams.ReadRange> =
        RawPatch.fromImage(bytes).map { (key, data) ->
            val a = key.split(" ").map { it.toInt(16) }.toIntArray()
            KatanaParams.ReadRange(a, data.size)
        }

    /** Addresses whose value on the amp differs from [expected], or never came back. */
    fun mismatches(expected: Map<Int, Int>, actual: Map<Int, Int>): Set<Int> =
        expected.filter { (a, v) -> actual[a] != v }.keys

    /** Write blocks that put back only [addrs] (as runs of contiguous bytes). */
    fun repairBlocks(expected: Map<Int, Int>, addrs: Set<Int>): Map<String, List<Int>> =
        RawPatch.fromImage(expected.filterKeys { it in addrs })
}
