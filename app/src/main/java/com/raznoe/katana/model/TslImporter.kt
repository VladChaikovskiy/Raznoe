package com.raznoe.katana.model

import com.raznoe.katana.protocol.Gen3Sections
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Reads BOSS Tone Studio liveset files (.tsl). A .tsl is JSON:
 *   { "name": ..., "device": ..., "data": [[ { "paramSet": { "UserPatch%Amp": ["1F","40",…], … } }, … ]] }
 * Every section is kept byte-for-byte in [Patch.raw]; nothing is rounded or
 * re-voiced. Known Gen 3 params are also decoded into [Patch.values] for the UI.
 */
object TslImporter {

    enum class Format { GEN3, OLDER }

    data class Result(
        val patches: List<Patch>,
        val format: Format,
        val liveset: String,
        val skippedSections: Set<String>,
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(text: String): Result {
        val root = json.parseToJsonElement(text.trim().removePrefix("﻿")) as? JsonObject
            ?: error("Это не файл .tsl (ожидался JSON-объект)")
        val device = root.str("device")
        val liveset = root.str("name").ifBlank { "Liveset" }
        val paramSets = ArrayList<JsonObject>()
        collectParamSets(root["data"] ?: error("В файле нет раздела data"), paramSets)
        if (paramSets.isEmpty()) error("В файле не найдено ни одного пресета")

        val skipped = LinkedHashSet<String>()
        var gen3 = 0
        val patches = paramSets.mapIndexed { idx, ps ->
            val raw = LinkedHashMap<String, List<Int>>()
            var name = ""
            for ((key, v) in ps) {
                val bytes = (v as? JsonArray)?.mapNotNull { hexByte(it) } ?: continue
                val sec = Gen3Sections.normalize(key)
                if (sec.contains("NAME") && name.isBlank()) name = ascii(bytes)
                raw[sec] = bytes
            }
            val known = raw.keys.count { Gen3Sections.isKnown(it) }
            if (known >= 2) gen3++
            raw.keys.filterNot { Gen3Sections.isKnown(it) || it.contains("NAME") }.forEach { skipped += it }
            val values = if (known >= 2) Gen3Sections.decodeValues(raw) else emptyMap()
            Patch(
                name = name.ifBlank { "$liveset ${idx + 1}" },
                values = values,
                note = "Импорт из $liveset.tsl" + if (device.isNotBlank()) " ($device)" else "",
                raw = raw,
                device = device,
            )
        }
        val format = if (gen3 == patches.size) Format.GEN3 else Format.OLDER
        return Result(uniqueNames(patches), format, liveset, if (format == Format.GEN3) skipped else emptySet())
    }

    /** True when a patch can be written to a Gen 3 amp byte-for-byte. */
    fun isExactGen3(p: Patch): Boolean = p.raw.keys.count { Gen3Sections.isKnown(it) } >= 2

    private fun collectParamSets(e: JsonElement, out: MutableList<JsonObject>) {
        when (e) {
            is JsonArray -> e.forEach { collectParamSets(it, out) }
            is JsonObject -> {
                val ps = e["paramSet"]
                if (ps is JsonObject) out += ps else e.values.forEach { collectParamSets(it, out) }
            }
            else -> Unit
        }
    }

    private fun hexByte(e: JsonElement): Int? {
        val s = (e as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        return s.toIntOrNull(16)?.and(0x7F)
    }

    private fun ascii(bytes: List<Int>): String =
        bytes.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim()

    private fun JsonObject.str(k: String): String =
        (this[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun uniqueNames(list: List<Patch>): List<Patch> {
        val seen = HashMap<String, Int>()
        return list.map { p ->
            val n = seen.merge(p.name, 1) { a, b -> a + b }!!
            if (n == 1) p else p.copy(name = "${p.name} ($n)")
        }
    }
}
