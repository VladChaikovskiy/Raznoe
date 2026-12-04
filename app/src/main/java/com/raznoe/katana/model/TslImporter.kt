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
 *   { "name": …, "device": …, "data": [[ { "paramSet": { "UserPatch%Amp": ["1F","40",…], … } }, … ]] }
 *
 * Each Gen 3 preset becomes a [RawPatch]: the file's section bytes, untouched,
 * keyed by the amp address they belong at. Loading one is then the same
 * byte-for-byte write as "Снять тон с комбика" — the tone BOSS Tone Studio
 * would send, with no re-voicing and no rounding through our parameter map.
 */
object TslImporter {

    /**
     * GEN3 — section bytes, loaded 1:1. NAMED — BOSS Tone Studio for Katana
     * MkI/MkII ("patchList" with named parameters), converted like the ★
     * presets. OLDER — another layout we cannot read.
     */
    enum class Format { GEN3, NAMED, OLDER }

    data class Result(
        val patches: List<RawPatch>,
        val format: Format,
        val liveset: String,
        /** Section names present in the file that we do not write (unknown address). */
        val skippedSections: Set<String>,
        /** NAMED files: app presets (approximate, like the ★ ones). */
        val appPatches: List<Patch> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(text: String): Result {
        val root = json.parseToJsonElement(text.trim().removePrefix("﻿")) as? JsonObject
            ?: error("это не файл .tsl")
        val device = root.str("device")
        val liveset = root.str("name").ifBlank {
            ((root["liveSetData"] as? JsonObject)?.str("name")).orEmpty().ifBlank { "Liveset" }
        }
        (root["patchList"] as? JsonArray)?.let { return parseNamed(it, liveset) }
        val paramSets = ArrayList<JsonObject>()
        collectParamSets(root["data"] ?: error("в файле нет раздела data"), paramSets)
        if (paramSets.isEmpty()) error("в файле нет пресетов")

        val parsed = paramSets.mapIndexed { idx, ps ->
            val sections = LinkedHashMap<String, List<Int>>()
            var name = ""
            for ((key, v) in ps) {
                val arr = v as? JsonArray ?: continue
                val bytes = arr.mapNotNull { hexByte(it) }
                val sec = Gen3Sections.normalize(key)
                if (sec.contains("NAME") && name.isBlank()) name = ascii(bytes)
                sections[sec] = bytes
            }
            Triple(name.ifBlank { "$liveset ${idx + 1}" }, sections, idx)
        }
        val gen3 = parsed.all { (_, s, _) -> s.keys.count { Gen3Sections.isKnown(it) } >= 2 }
        if (!gen3) return Result(emptyList(), Format.OLDER, liveset, emptySet())

        val skipped = LinkedHashSet<String>()
        val seen = HashMap<String, Int>()
        val patches = parsed.map { (rawName, sections, _) ->
            sections.keys.filterNot { Gen3Sections.isKnown(it) || it.contains("NAME") }
                .forEach { skipped += it }
            val n = seen.merge(rawName, 1) { a, b -> a + b }!!
            val blocks = Gen3Sections.toBlocks(sections)
            RawPatch(
                name = if (n == 1) rawName else "$rawName ($n)",
                blocks = blocks,
                note = "Из $liveset.tsl" + (if (device.isNotBlank()) " ($device)" else "") +
                    " · 1:1, ${blocks.values.sumOf { it.size }} байт",
            )
        }
        return Result(patches, Format.GEN3, liveset, skipped)
    }

    private fun parseNamed(list: JsonArray, liveset: String): Result {
        val seen = HashMap<String, Int>()
        val out = list.mapIndexedNotNull { idx, e ->
            val o = e as? JsonObject ?: return@mapIndexedNotNull null
            val params = (o["params"] as? JsonObject)?.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.let { k to it }
            }?.toMap() ?: return@mapIndexedNotNull null
            val base = o.str("name").ifBlank { "$liveset ${idx + 1}" }
            val n = seen.merge(base, 1) { a, b -> a + b }!!
            FactoryPresets.fromNamedParams(
                if (n == 1) base else "$base ($n)", params,
                "≈ из $liveset.tsl (Katana MkI/MkII)",
            )
        }
        if (out.isEmpty()) error("в файле нет пресетов")
        return Result(emptyList(), Format.NAMED, liveset, emptySet(), out)
    }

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

    private fun hexByte(e: JsonElement): Int? =
        (e as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull(16)?.and(0x7F)

    private fun ascii(bytes: List<Int>): String =
        bytes.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim()

    private fun JsonObject.str(k: String): String =
        (this[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
}
