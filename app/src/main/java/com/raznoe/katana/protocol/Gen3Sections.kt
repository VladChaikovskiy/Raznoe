package com.raznoe.katana.protocol

/**
 * Gen 3 patch sections as BOSS names them (in .tsl files and the Katana
 * Librarian `m` enum) -> section base. Byte i of a section lives at
 * KatanaSysEx.gen3AddrFromBase(base, i); AMP (1536) starts at 20 00 06 00.
 *
 * Only bases decoded from the Katana Librarian are listed (they match the
 * *_SLOTS tables in [KatanaParams]). A section a .tsl carries that is not here
 * is skipped and reported — never written to a guessed address.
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

    /**
     * Turn whole sections into address-keyed blocks for [com.raznoe.katana.model.RawPatch]
     * ("20 00 06 00" -> bytes). Blocks are at most [CHUNK] bytes and start on a
     * multiple of it, so none crosses a 128-byte address page. Unknown sections
     * are dropped.
     */
    fun toBlocks(sections: Map<String, List<Int>>): Map<String, List<Int>> {
        val out = LinkedHashMap<String, List<Int>>()
        for ((name, bytes) in sections) {
            val base = BASES[name] ?: continue
            var off = 0
            while (off < bytes.size) {
                val end = minOf(off + CHUNK, bytes.size)
                val a = KatanaSysEx.gen3AddrFromBase(base, off)
                out[a.joinToString(" ") { "%02X".format(it and 0x7F) }] =
                    bytes.subList(off, end).map { it and 0x7F }
                off = end
            }
        }
        return out
    }

    private const val CHUNK = 32
}
