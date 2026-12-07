package com.raznoe.katana.model

import kotlinx.serialization.Serializable

/**
 * A tone captured from the amp as raw bytes, keyed by the address they came
 * from — not as named parameters.
 *
 * This exists because the Gen 3 address map is only partly confirmed. A named
 * preset can only ever be as right as our guess about which address means
 * "Bass"; a raw capture does not need that guess at all. We read whatever the
 * amp reports, store the bytes, and write those same bytes back to those same
 * addresses. Recall is then faithful by construction, however wrong our labels
 * for the individual bytes may be.
 *
 * So the way to get a Librarian tone into this app is: set it up in Librarian
 * (or on the amp itself), press "снять тон", and it comes back identically.
 */
@Serializable
data class RawPatch(
    val name: String,
    /** Address ("20 00 06 00") -> the bytes the amp reported there. */
    val blocks: Map<String, List<Int>>,
    /** Free-text note, e.g. where the tone came from. */
    val note: String = "",
    /**
     * True once one recall has been read back and matched. From then on a
     * recall only sends what differs from the amp, with no read-back.
     */
    val verified: Boolean = false,
) {
    val byteCount: Int get() = blocks.values.sumOf { it.size }

    companion object {
        /**
         * Keep only the amp's live edit area (20 00 xx xx).
         *
         * The read sequence also touches system and patch-metadata blocks —
         * identity, the 0x2010.. sections, 0x7F00.. — and writing those back is
         * at best pointless and at worst a way to confuse the amp. The live
         * area is what carries the tone, and it is the only thing we replay.
         */
        fun liveAreaOnly(blocks: Map<String, List<Int>>): Map<String, List<Int>> =
            blocks.filterKeys { key ->
                val parts = key.trim().split(Regex("\\s+"))
                parts.size == 4 &&
                    runCatching {
                        parts[0].toInt(16) == 0x20 && parts[1].toInt(16) in 0x00..0x01
                    }.getOrDefault(false)
            }

        /**
         * Write order: lowest address first.
         *
         * The FX-BOX selector block (20 00 04 xx) decides which physical slot
         * each effect occupies, so it has to land before the slot contents it
         * refers to — and sorting by address puts 04 ahead of 06 and the rest
         * for free.
         */
        /** Flat (7-bit-per-byte) address of a 4-byte Roland address. */
        fun flat(a0: Int, a1: Int, a2: Int, a3: Int): Int =
            ((a0 and 0x7F) shl 21) or ((a1 and 0x7F) shl 14) or ((a2 and 0x7F) shl 7) or (a3 and 0x7F)

        private fun addrKey(flat: Int): String =
            listOf((flat shr 21) and 0x7F, (flat shr 14) and 0x7F, (flat shr 7) and 0x7F, flat and 0x7F)
                .joinToString(" ") { "%02X".format(it) }

        /**
         * Turn a byte image (flat address -> value, exactly as the amp reported
         * it) into write blocks: contiguous runs only, never crossing a
         * 128-byte address page, at most [maxBlock] bytes each. Gaps the amp did
         * not answer for are never written, so we only ever send back bytes the
         * amp itself gave us.
         */
        fun fromImage(image: Map<Int, Int>, maxBlock: Int = 64): Map<String, List<Int>> {
            val out = LinkedHashMap<String, List<Int>>()
            var start = -1
            var run = ArrayList<Int>()
            var prev = Int.MIN_VALUE
            fun flush() {
                if (start >= 0 && run.isNotEmpty()) out[addrKey(start)] = run
                start = -1
                run = ArrayList()
            }
            for (a in image.keys.sorted()) {
                val newPage = (a and 0x7F) == 0
                if (a != prev + 1 || newPage || run.size >= maxBlock) flush()
                if (start < 0) start = a
                run.add(image.getValue(a) and 0x7F)
                prev = a
            }
            flush()
            return out
        }

        /** The byte stored for [addr] (4-byte address), or null if the tone has none. */
        fun byteAt(blocks: Map<String, List<Int>>, addr: IntArray): Int? {
            val want = flat(addr[0], addr[1], addr[2], addr[3])
            for ((key, data) in blocks) {
                val a = key.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16) }
                if (a.size != 4) continue
                val off = want - flat(a[0], a[1], a[2], a[3])
                if (off in data.indices) return data[off]
            }
            return null
        }

        /** [blocks] with the byte at [addr] set to [value]; unchanged if it has none. */
        fun withByte(blocks: Map<String, List<Int>>, addr: IntArray, value: Int): Map<String, List<Int>> {
            val want = flat(addr[0], addr[1], addr[2], addr[3])
            return blocks.mapValues { (key, data) ->
                val a = key.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull(16) }
                if (a.size != 4) return@mapValues data
                val off = want - flat(a[0], a[1], a[2], a[3])
                if (off in data.indices) data.toMutableList().also { it[off] = value and 0x7F } else data
            }
        }

        fun writeOrder(blocks: Map<String, List<Int>>): List<Pair<String, List<Int>>> =
            blocks.entries
                .filter { it.value.isNotEmpty() }
                .sortedBy { it.key }
                .map { it.key to it.value }
    }
}
