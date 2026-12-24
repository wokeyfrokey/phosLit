package com.phoslit.app.core

/**
 * What one shutter tap writes to storage. Cycled live by tapping the format
 * badge in the telemetry bar; persisted across restarts in SharedPreferences.
 */
enum class CaptureMode(val badgeText: String) {
    /** Untouched 12-bit .dng + .json recipe sidecar AND the baked film .jpg. */
    RAW_PLUS_FILM("RAW + FILM"),

    /** Fast casual mode: only the offscreen-GPU baked film .jpg. */
    FILM_ONLY("FILM JPG"),

    /** Pure cinema-monitor mode: only .dng + .json, no GPU bake. */
    RAW_ONLY("RAW ONLY");

    fun next(): CaptureMode = when (this) {
        RAW_PLUS_FILM -> FILM_ONLY
        FILM_ONLY -> RAW_ONLY
        RAW_ONLY -> RAW_PLUS_FILM
    }

    companion object {
        fun fromName(name: String?): CaptureMode =
            entries.firstOrNull { it.name == name } ?: RAW_PLUS_FILM
    }
}
