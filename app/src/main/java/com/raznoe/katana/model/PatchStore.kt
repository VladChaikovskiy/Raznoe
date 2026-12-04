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
        delete(patch.name)
        runCatching {
            File(dir, "${fileName(patch.name)}.json").writeText(json.encodeToString(Patch.serializer(), patch))
        }
    }

    /**
     * Delete by the name stored inside the file, not by file name: older
     * versions turned every Cyrillic letter into "_", so «Чистый» and «Соло»
     * shared one file and could not be told apart by name alone.
     */
    fun delete(name: String) {
        dir.listFiles { f -> f.extension == "json" }?.forEach { f ->
            val n = runCatching { json.decodeFromString<Patch>(f.readText()).name }.getOrNull()
            if (n == name) runCatching { f.delete() }
        }
    }

    /** Keep letters of any alphabet; drop only what a file name cannot hold. */
    private fun fileName(name: String): String =
        name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifBlank { "patch" }

    // Built-in presets the user removed from the list (restorable).
    fun hiddenFactory(): Set<String> =
        prefs.getStringSet(KEY_HIDDEN, emptySet())?.toSet() ?: emptySet()

    fun hideFactory(name: String) =
        prefs.edit().putStringSet(KEY_HIDDEN, hiddenFactory() + name).apply()

    fun unhideAllFactory() = prefs.edit().remove(KEY_HIDDEN).apply()

    private companion object { const val KEY_HIDDEN = "hidden_factory" }
}
