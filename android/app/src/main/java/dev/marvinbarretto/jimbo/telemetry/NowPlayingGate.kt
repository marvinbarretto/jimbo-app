package dev.marvinbarretto.jimbo.telemetry

/**
 * Decides when a media session's metadata is worth a `media.now_playing` event.
 *
 * `media.session_started` reads the title the instant a session opens, when Audible and
 * Spotify have usually not set it yet (7 of 7 Audible and 162 of 162 Spotify sessions from
 * 19 Nov to 7 Dec 2026 came back untitled). Metadata arrives afterwards through
 * `MediaController.Callback.onMetadataChanged`, which can fire several times for one track
 * (artwork, then duration), so a repeat of the same title is dropped.
 *
 * A package's memory is cleared when its session ends, so playing the same book again
 * later is recorded again: that second play is what "went back to it" counts.
 */
class NowPlayingGate {
    private val last = HashMap<String, String>()

    /** True when [title] is non-blank and differs from the last one recorded for [pkg]. */
    @Synchronized
    fun shouldRecord(pkg: String, title: String?, artist: String?, album: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val key = "$title|${artist.orEmpty()}|${album.orEmpty()}"
        if (last[pkg] == key) return false
        last[pkg] = key
        return true
    }

    @Synchronized
    fun forget(pkg: String) {
        last.remove(pkg)
    }
}

/** The first of [values] that has text in it, or null. */
fun firstNonBlank(vararg values: String?): String? = values.firstOrNull { !it.isNullOrBlank() }
