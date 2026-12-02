package com.zmusic.app.data.provider

import android.util.Log
import com.zmusic.app.data.api.ZMusicApiService
import com.zmusic.app.data.model.Song
import com.zmusic.app.data.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Ultra-fast On-Device YouTube Search Engine.
 * - Checks 10-minute in-memory cache first (0ms hit)
 * - Uses YouTube InnerTube JSON API (/youtubei/v1/search) over shared pooled HTTP/2 client (~350-650ms)
 * - Falls back to HTML ytInitialData parsing if needed
 * - Automatically pre-resolves top result stream URLs in background
 */
object YouTubeDirectSearch {
    private const val TAG = "YouTubeDirectSearch"
    private const val CACHE_TTL_MS = 10 * 60 * 1000L // 10 minutes
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    private data class CachedSearch(val songs: List<Song>, val timestampMs: Long)
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()

    suspend fun searchDirect(query: String, allowLong: Boolean = false): List<Song> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext emptyList()

        val cacheKey = "${cleanQuery.lowercase()}|$allowLong"
        searchCache[cacheKey]?.let { cached ->
            if (System.currentTimeMillis() - cached.timestampMs < CACHE_TTL_MS && cached.songs.isNotEmpty()) {
                DirectStreamResolver.preResolve(cached.songs.mapNotNull { it.videoId })
                return@withContext cached.songs
            }
        }

        val t0 = System.currentTimeMillis()

        // 1. Fast structured InnerTube JSON search (no 1.4MB HTML + regex overhead)
        var songs = searchViaInnerTubeJson(cleanQuery, allowLong)

        // 2. Fallback to web HTML search only if InnerTube JSON returned empty
        if (songs.isEmpty()) {
            songs = searchViaWebHtml(cleanQuery, allowLong)
        }

        if (songs.isNotEmpty()) {
            if (searchCache.size > 120) {
                searchCache.clear()
            }
            searchCache[cacheKey] = CachedSearch(songs, System.currentTimeMillis())
            DirectStreamResolver.preResolve(songs.mapNotNull { it.videoId })
            Log.i(TAG, "Search '$cleanQuery' returned ${songs.size} songs in ${System.currentTimeMillis() - t0}ms")
        }

        songs
    }

    private fun searchViaInnerTubeJson(query: String, allowLong: Boolean): List<Song> {
        return try {
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", DirectStreamResolver.activeProfile.searchClientVersion)
                        put("hl", "en")
                        put("gl", "IN")
                    })
                })
                put("query", query)
            }

            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            DirectStreamResolver.sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "InnerTube search HTTP ${resp.code}")
                    return emptyList()
                }
                val body = resp.body?.string() ?: return emptyList()
                val root = JSONObject(body)
                val sectionList = root.optJSONObject("contents")
                    ?.optJSONObject("twoColumnSearchResultsRenderer")
                    ?.optJSONObject("primaryContents")
                    ?.optJSONObject("sectionListRenderer")
                    ?.optJSONArray("contents")
                parseSectionList(sectionList, allowLong)
            }
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube search failed: ${e.message}")
            emptyList()
        }
    }

    private fun searchViaWebHtml(query: String, allowLong: Boolean): List<Song> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://www.youtube.com/results?search_query=$encoded"

            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36")
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()

            DirectStreamResolver.sharedClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val html = response.body?.string() ?: return emptyList()

                val match = Regex("""var\s+ytInitialData\s*=\s*(\{.+?\});\s*</script>""").find(html)
                    ?: Regex("""ytInitialData\s*=\s*(\{.+?\});""").find(html)
                    ?: return emptyList()

                val root = JSONObject(match.groupValues[1])
                val sectionList = root.optJSONObject("contents")
                    ?.optJSONObject("twoColumnSearchResultsRenderer")
                    ?.optJSONObject("primaryContents")
                    ?.optJSONObject("sectionListRenderer")
                    ?.optJSONArray("contents")

                parseSectionList(sectionList, allowLong)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Web HTML fallback failed: ${e.message}", e)
            emptyList()
        }
    }

    private fun parseSectionList(sectionList: JSONArray?, allowLong: Boolean): List<Song> {
        if (sectionList == null) return emptyList()
        val songs = mutableListOf<Song>()
        val seenIds = mutableSetOf<String>()

        for (s in 0 until sectionList.length()) {
            val itemSection = sectionList.optJSONObject(s)?.optJSONObject("itemSectionRenderer") ?: continue
            val items = itemSection.optJSONArray("contents") ?: continue

            for (i in 0 until items.length()) {
                val video = items.optJSONObject(i)?.optJSONObject("videoRenderer") ?: continue
                val videoId = video.optString("videoId").takeIf { it.isNotBlank() } ?: continue

                if (!seenIds.add(videoId)) continue

                val title = video.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                    ?: video.optJSONObject("title")?.optString("simpleText") ?: "Song"

                val artist = video.optJSONObject("ownerText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                    ?: video.optJSONObject("shortBylineText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                    ?: "YouTube"

                val lengthText = video.optJSONObject("lengthText")?.optString("simpleText") ?: "3:30"
                val durSec = parseDurationToSeconds(lengthText)

                if (!allowLong && durSec > 300) continue
                if (durSec < 30) continue

                val thumbs = video.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                    thumbs.optJSONObject(thumbs.length() - 1)?.optString("url") ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                } else {
                    "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                }

                val streamUrl = ZMusicApiService.streamUrl(videoId)
                val stableId = (videoId.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL) + 800_000L

                songs.add(
                    Song(
                        id = stableId,
                        title = title,
                        artist = artist,
                        album = "YouTube",
                        duration = durSec * 1000L,
                        contentUri = streamUrl,
                        streamUri = streamUrl,
                        artworkUri = thumbUrl,
                        genre = "Online",
                        sourceType = SourceType.ONLINE,
                        videoId = videoId
                    )
                )
            }
        }
        return songs
    }

    private fun parseDurationToSeconds(lengthText: String): Long {
        return try {
            val parts = lengthText.trim().split(":")
            when (parts.size) {
                3 -> (parts[0].toLongOrNull() ?: 0L) * 3600 + (parts[1].toLongOrNull() ?: 0L) * 60 + (parts[2].toLongOrNull() ?: 0L)
                2 -> (parts[0].toLongOrNull() ?: 0L) * 60 + (parts[1].toLongOrNull() ?: 0L)
                1 -> parts[0].toLongOrNull() ?: 210L
                else -> 210L
            }
        } catch (_: Exception) {
            210L
        }
    }
}
