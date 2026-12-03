package com.raznoe.katana.protocol

/**
 * Gen 3 patch sections: section name (as BOSS names them in .tsl files and in
 * the Katana Librarian `m` enum) -> section base. Wire address of byte i in a
 * section = KatanaSysEx.gen3AddrFromBase(base, i), e.g. AMP (1536) -> 20 00 06 00.
 *
 * Only sections whose base was decoded from the Katana Librarian are listed.
 * Sections a .tsl carries that are NOT here are skipped (and reported), never
 * written to a guessed address.
 */
object Gen3Sections {

    val BASES: Map<String, Int> = buildMap {
        put("COLOR", 0x0400)
        put("AMP", 0x0600)
        put("SW", 0x0800)
        for (i in 0 until 3) put("BOOSTER(${i + 1})", 0x0A00 + i * 0x200)
        for (i in 0 until 6) put("FX(${i + 1})", 0x1000 + i * 0x200)
        for (i in 0 until 3) put("DELAY(${i + 1})", 0x2800 + i * 0x200)
        for (i in 0 until 3) put("REVERB(${i + 1})", 0x3400 + i * 0x200)
        put("NS", 0x5800)
    }

    private val NAME_BY_BASE: Map<Int, String> = BASES.entries.associate { it.value to it.key }

    private val ALIASES = mapOf(
        "BOOSTER" to "BOOSTER(1)", "DELAY" to "DELAY(1)", "REVERB" to "REVERB(1)",
        "NOISESUPPRESSOR" to "NS", "NOISE_SUPPRESSOR" to "NS",
    )

    /** "UserPatch%Booster(1)" -> "BOOSTER(1)". */
    fun normalize(key: String): String {
        val n = key.substringAfterLast('%').trim().uppercase().replace(" ", "")
        return ALIASES[n] ?: n
    }

    fun isKnown(name: String) = name in BASES

    /** Section + index holding a param's value in a Gen 3 patch, or null. */
    fun locate(p: KatanaParam, color: List<Int>?): Pair<String, Int>? {
        val slots = p.gen3Slots
        if (slots != null) {
            val sel = color?.getOrNull(p.gen3Sel)?.coerceIn(0, slots.size - 1) ?: 0
            val name = NAME_BY_BASE[slots[sel]] ?: return null
            return name to p.gen3Index
        }
        val a = p.addrGen3 ?: return null
        val name = NAME_BY_BASE[(a[2] and 0x7F) * 256] ?: return null
        return name to (a[3] and 0x7F)
    }

    /** Decode the app's known params out of raw Gen 3 sections (for the UI). */
    fun decodeValues(raw: Map<String, List<Int>>): Map<String, Int> {
        val color = raw["COLOR"]
        val out = LinkedHashMap<String, Int>()
        for (p in KatanaParams.ALL) {
            val (sec, i) = locate(p, color) ?: continue
            val bytes = raw[sec] ?: continue
            if (p.word) {
                val hi = bytes.getOrNull(i) ?: continue
                val lo = bytes.getOrNull(i + 1) ?: continue
                out[p.id] = ((hi and 0x7F) shl 7) or (lo and 0x7F)
            } else {
                out[p.id] = (bytes.getOrNull(i) ?: continue) and 0x7F
            }
        }
        return out
    }

    /**
     * DT1 writes that put every known section of [raw] into the amp's edit
     * buffer byte-for-byte. Chunks of 32 bytes never cross a 128-byte address
     * page. Effect slots first, then COLOR (slot routing) and SW (on/off) last,
     * so the amp switches to the new routing only once the slots hold new data.
     */
    fun writePlan(raw: Map<String, List<Int>>): List<Pair<IntArray, IntArray>> {
        val order = raw.keys.filter { isKnown(it) }
            .sortedBy { when (it) { "COLOR" -> 1; "SW" -> 2; else -> 0 } }
        val plan = ArrayList<Pair<IntArray, IntArray>>()
        for (name in order) {
            val base = BASES.getValue(name)
            val bytes = raw.getValue(name)
            var off = 0
            while (off < bytes.size) {
                val end = minOf(off + CHUNK, bytes.size)
                val data = IntArray(end - off) { bytes[off + it] and 0x7F }
                plan += KatanaSysEx.gen3AddrFromBase(base, off) to data
                off = end
            }
        }
        return plan
    }

    private const val CHUNK = 32
}
