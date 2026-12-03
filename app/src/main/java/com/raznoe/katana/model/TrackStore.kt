package com.raznoe.katana.model

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/** Persists the jam-track list (URIs + names) as a single JSON file. */
class TrackStore(context: Context) {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val file = File(context.filesDir, "tracks.json")
    private val prefs = context.getSharedPreferences("tracks", Context.MODE_PRIVATE)

    fun list(): List<Track> =
        if (file.exists())
            runCatching { json.decodeFromString(ListSerializer(Track.serializer()), file.readText()) }
                .getOrDefault(emptyList())
        else emptyList()

    fun saveAll(tracks: List<Track>) {
        file.writeText(json.encodeToString(ListSerializer(Track.serializer()), tracks))
    }

    // Phone-library tracks the user removed from the Jam list. The file stays
    // on the phone; it just no longer shows up after a rescan.
    fun hidden(): Set<String> = prefs.getStringSet(KEY_HIDDEN, emptySet())?.toSet() ?: emptySet()

    fun hide(uri: String) = prefs.edit().putStringSet(KEY_HIDDEN, hidden() + uri).apply()

    fun unhideAll() = prefs.edit().remove(KEY_HIDDEN).apply()

    private companion object { const val KEY_HIDDEN = "hidden_library" }
}
