package com.raznoe.katana.model

import kotlinx.serialization.Serializable

/**
 * A saved tone. This is the "librarian" unit.
 *
 * [values] — param id -> value for the params the app knows (UI + fallback load).
 * [raw]    — for presets imported from a BOSS .tsl file: the untouched section
 *            bytes from the file, keyed by normalized section name (e.g. "AMP",
 *            "BOOSTER(1)"). When present and the amp is Gen 3, the preset is
 *            loaded by writing these bytes as-is, so the tone is identical to
 *            what BOSS Tone Studio would send — not an approximation.
 */
@Serializable
data class Patch(
    val name: String,
    val values: Map<String, Int>,
    val note: String = "",
    val raw: Map<String, List<Int>> = emptyMap(),
    val device: String = "",
)
