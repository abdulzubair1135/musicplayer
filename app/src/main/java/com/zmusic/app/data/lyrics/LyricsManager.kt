package com.zmusic.app.data.lyrics

import com.zmusic.app.data.api.ZMusicApiService
import com.zmusic.app.data.provider.DirectStreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.roundToLong

data class LyricLine(
    val timestampMs: Long,
    val text: String
)

object LyricsManager {
    private val api = ZMusicApiService.getInstance()
    private val cache = mutableMapOf<String, List<LyricLine>>()

    suspend fun getLyrics(title: String, artist: String?, duration: Long): List<LyricLine> = withContext(Dispatchers.IO) {
        val cacheKey = "$title - $artist"
        cache[cacheKey]?.let { return@withContext it }

        // 1. Direct fast lookup from LRCLIB (~200ms, no Render cold-start)
        val directLines = fetchDirectFromLrclib(title, artist, duration)
        val lines = directLines.ifEmpty {
            // 2. Fallback to backend route if needed
            try {
                val resp = api.getLyrics(title = title, artist = artist, duration = duration)
                if (resp.isSuccessful && resp.body()?.syncedLyrics != null) {
                    parseLrc(resp.body()!!.syncedLyrics!!)
                } else if (resp.isSuccessful && resp.body()?.plainLyrics != null) {
                    resp.body()!!.plainLyrics!!.lines().mapIndexed { index, line ->
                        LyricLine(index * 3500L, line)
                    }
                } else {
                    emptyList()
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        if (lines.isNotEmpty()) {
            cache[cacheKey] = lines
        }
        lines
    }

    private fun fetchDirectFromLrclib(title: String, artist: String?, durationMs: Long): List<LyricLine> {
        val cleanTitle = title
            .replace(Regex("""\(.*?\)|\[.*?\]"""), "")
            .replace(Regex("""official|music|video|audio|lyrics|feat\..*|ft\..*""", RegexOption.IGNORE_CASE), "")
            .trim()
        val cleanArtist = (artist ?: "")
            .replace(Regex("""\(.*?\)|\[.*?\]"""), "")
            .replace(Regex("""vevo|topic|records""", RegexOption.IGNORE_CASE), "")
            .trim()

        if (cleanTitle.isBlank()) return emptyList()

        return try {
            val sb = StringBuilder("https://lrclib.net/api/get?track_name=${URLEncoder.encode(cleanTitle, "UTF-8")}")
            if (cleanArtist.isNotBlank() && !cleanArtist.equals("Unknown", ignoreCase = true) && !cleanArtist.equals("YouTube", ignoreCase = true)) {
                sb.append("&artist_name=${URLEncoder.encode(cleanArtist, "UTF-8")}")
            }
            if (durationMs > 0) {
                sb.append("&duration=${(durationMs / 1000.0).roundToLong()}")
            }

            val req = Request.Builder()
                .url(sb.toString())
                .header("User-Agent", "Z-Music/1.0 (https://github.com/abdulzubair1135/musicplayer)")
                .build()

            DirectStreamResolver.sharedClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val data = JSONObject(resp.body?.string() ?: "{}")
                    val synced = data.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" }
                    if (synced != null) return parseLrc(synced)
                    val plain = data.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" }
                    if (plain != null) return plain.lines().mapIndexed { i, l -> LyricLine(i * 3500L, l) }
                }
            }

            val q = URLEncoder.encode("$cleanTitle $cleanArtist".trim(), "UTF-8")
            val searchReq = Request.Builder()
                .url("https://lrclib.net/api/search?q=$q")
                .header("User-Agent", "Z-Music/1.0 (https://github.com/abdulzubair1135/musicplayer)")
                .build()

            DirectStreamResolver.sharedClient.newCall(searchReq).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONArray(resp.body?.string() ?: "[]")
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val synced = item.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" }
                    if (synced != null) return parseLrc(synced)
                }
                val first = arr.optJSONObject(0) ?: return emptyList()
                val plain = first.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" }
                if (plain != null) return plain.lines().mapIndexed { i, l -> LyricLine(i * 3500L, l) }
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseLrc(lrcText: String): List<LyricLine> {
        val regex = Regex("""\[(\d{2}):(\d{2})\.(\d{2,3})\](.*)""")
        val result = mutableListOf<LyricLine>()

        for (line in lrcText.lines()) {
            val match = regex.find(line.trim())
            if (match != null) {
                val min = match.groupValues[1].toLongOrNull() ?: 0L
                val sec = match.groupValues[2].toLongOrNull() ?: 0L
                val msStr = match.groupValues[3].padEnd(3, '0').take(3)
                val ms = msStr.toLongOrNull() ?: 0L
                val text = match.groupValues[4].trim()

                val timestamp = (min * 60 + sec) * 1000L + ms
                if (text.isNotBlank()) {
                    result.add(LyricLine(timestamp, text))
                }
            }
        }
        return result.sortedBy { it.timestampMs }
    }
}
