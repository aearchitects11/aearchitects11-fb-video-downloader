package com.vdownloader.app

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File

/** One video inside a multi-video link (post with several videos, carousel, playlist). */
data class Entry(val index: Int, val title: String, val thumb: String?, val durationSec: Int)

/** Hands entries from the main screen to the picker. */
object VideoPick {
    var url = ""
    var mode = Mode.HD
    var entries: List<Entry> = emptyList()
}

object VideoProbe {
    /** Returns the list of videos in the link (one entry for a normal single video). */
    fun list(url: String, cacheDir: File): List<Entry> {
        val req = YoutubeDLRequest(url).apply {
            addOption("-J")
            addOption("--flat-playlist")
            addOption("--yes-playlist")
            addOption("--playlist-end", "300")
            Cookies.export(File(cacheDir, "auth").apply { mkdirs() })?.let { addOption("--cookies", it.absolutePath) }
        }
        val out = YoutubeDL.getInstance().execute(req, "probe").out
        val json = JSONObject(out.substring(out.indexOf('{')))
        val entries = json.optJSONArray("entries") ?: return listOf(single(json, 1))
        return (0 until entries.length()).mapNotNull { i ->
            entries.optJSONObject(i)?.let { single(it, i + 1) }
        }
    }

    private fun single(o: JSONObject, index: Int): Entry {
        var thumb = o.optString("thumbnail").ifEmpty { null }
        if (thumb == null) o.optJSONArray("thumbnails")?.let { a ->
            if (a.length() > 0) thumb = a.optJSONObject(a.length() - 1)?.optString("url")
        }
        val title = o.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: "Video $index"
        return Entry(index, title, thumb, o.optDouble("duration", 0.0).toInt())
    }
}
