package com.raznoe.katana.model

import android.content.Context
import kotlinx.serialization.json.Json
import java.io.File

/** Persists patches as individual JSON files under the app's files dir. */
class PatchStore(context: Context) {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val dir = File(context.filesDir, "patches").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("presets", Context.MODE_PRIVATE)

    fun list(): List<Patch> =
        dir.listFiles { f -> f.extension == "json" }
            ?.mapNotNull { runCatching { json.decodeFromString<Patch>(it.readText()) }.getOrNull() }
            ?.distinctBy { it.name }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()

    fun exists(name: String): Boolean = list().any { it.name == name }

    fun save(patch: Patch) {
        delete(patch.name) // replace any older copy under either file-name scheme
        File(dir, fileName(patch.name)).writeText(json.encodeToString(Patch.serializer(), patch))
    }

    fun delete(name: String) {
        File(dir, fileName(name)).delete()
        File(dir, legacyFileName(name)).takeIf { legacyMatches(it, name) }?.delete()
    }

    // --- built-in presets the user removed from the list -------------------
    fun hiddenFactory(): Set<String> = prefs.getStringSet(KEY_HIDDEN, emptySet())?.toSet() ?: emptySet()

    fun hideFactory(name: String) =
        prefs.edit().putStringSet(KEY_HIDDEN, hiddenFactory() + name).apply()

    fun unhideAllFactory() = prefs.edit().remove(KEY_HIDDEN).apply()

    /**
     * Cyrillic and other non-Latin names used to collapse to "_____", so two
     * different presets overwrote each other. The hash suffix keeps them apart.
     */
    private fun fileName(name: String): String {
        val safe = name.replace(Regex("[^A-Za-z0-9 _-]"), "_").take(40).ifBlank { "patch" }
        return "%s_%08x.json".format(safe, name.hashCode())
    }

    private fun legacyFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9 _-]"), "_").ifBlank { "patch" } + ".json"

    /** Only delete an old-scheme file if it really holds this preset. */
    private fun legacyMatches(f: File, name: String): Boolean =
        f.exists() && runCatching { json.decodeFromString<Patch>(f.readText()).name == name }
            .getOrDefault(false)

    private companion object { const val KEY_HIDDEN = "hidden_factory" }
}
