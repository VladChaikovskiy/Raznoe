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
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()

    fun save(patch: Patch) {
        val safe = patch.name.replace(Regex("[^A-Za-z0-9 _-]"), "_").ifBlank { "patch" }
        File(dir, "$safe.json").writeText(json.encodeToString(Patch.serializer(), patch))
    }

    fun delete(name: String) {
        val safe = name.replace(Regex("[^A-Za-z0-9 _-]"), "_")
        File(dir, "$safe.json").delete()
    }

    // Built-in presets the user removed from the list (restorable).
    fun hiddenFactory(): Set<String> =
        prefs.getStringSet(KEY_HIDDEN, emptySet())?.toSet() ?: emptySet()

    fun hideFactory(name: String) =
        prefs.edit().putStringSet(KEY_HIDDEN, hiddenFactory() + name).apply()

    fun unhideAllFactory() = prefs.edit().remove(KEY_HIDDEN).apply()

    private companion object { const val KEY_HIDDEN = "hidden_factory" }
}
