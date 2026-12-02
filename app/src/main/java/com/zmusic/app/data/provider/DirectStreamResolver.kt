package com.zmusic.app.data.provider

import android.net.Uri
import android.util.Log
import com.zmusic.app.data.api.ApiConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Ultra-fast On-Device YouTube Audio Stream Resolver.
 *
 * Uses YouTube's VISIONOS InnerTube API directly from the phone's IP (~180-250ms),
 * eliminating slow cloud/Render hops and datacenter HTTP 403 blocks.
 * Falls back transparently to yt.chocolatemoo53.com or active backend if needed.
 */
object DirectStreamResolver {
    private const val TAG = "DirectStreamResolver"
    const val VIRTUAL_STREAM_HOST = "zmusic.stream"

    private const val STREAM_CACHE_TTL_MS = 4 * 60 * 60 * 1000L + 30 * 60 * 1000L // 4.5 hours
    private const val VISITOR_CACHE_TTL_MS = 6 * 60 * 60 * 1000L // 6 hours

    private const val CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    private const val VISIONOS_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    /**
     * Connection-pooled HTTP client shared across YouTube search and stream resolution
     * so TLS/HTTP2 sockets stay warm and zero time is wasted on repeated handshakes.
     */
    val sharedClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class CachedStream(val url: String, val timestampMs: Long)

    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val inFlightLocks = ConcurrentHashMap<String, Any>()
    private val bgScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var cachedVisitorData: String? = null

    @Volatile
    private var visitorFetchedAt: Long = 0L

    private val visitorLock = Any()

    fun virtualUri(videoId: String): String = "https://$VIRTUAL_STREAM_HOST/audio/$videoId"

    fun cacheKey(videoId: String): String = "yt_audio_$videoId"

    fun extractVideoId(uri: Uri?): String? {
        if (uri == null || uri.host != VIRTUAL_STREAM_HOST) return null
        val segs = uri.pathSegments
        return if (segs.size >= 2 && segs[0] == "audio") segs[1].takeIf { it.isNotBlank() } else null
    }

    fun invalidate(videoId: String) {
        streamCache.remove(videoId)
    }

    /** Pre-fetches YouTube visitorData at app startup so the first song tap is instant. */
    fun warmUp() {
        bgScope.launch {
            getVisitorDataBlocking()
        }
    }

    /** Pre-resolves top videoIds in parallel so tapping play has 0ms URL lookup delay. */
    fun preResolve(videoIds: List<String>) {
        if (videoIds.isEmpty()) return
        bgScope.launch {
            getVisitorDataBlocking()
            for (vid in videoIds.take(4)) {
                val existing = streamCache[vid]
                if (existing == null || System.currentTimeMillis() - existing.timestampMs >= STREAM_CACHE_TTL_MS) {
                    launch {
                        runCatching { resolveStreamUrlBlocking(vid) }
                    }
                }
            }
        }
    }

    private fun getVisitorDataBlocking(): String? {
        val now = System.currentTimeMillis()
        val existing = cachedVisitorData
        if (!existing.isNullOrBlank() && (now - visitorFetchedAt) < VISITOR_CACHE_TTL_MS) {
            return existing
        }
        synchronized(visitorLock) {
            val again = cachedVisitorData
            if (!again.isNullOrBlank() && (System.currentTimeMillis() - visitorFetchedAt) < VISITOR_CACHE_TTL_MS) {
                return again
            }
            return try {
                val req = Request.Builder()
                    .url("https://www.youtube.com/sw.js_data")
                    .header("User-Agent", CHROME_UA)
                    .header("Accept", "*/*")
                    .build()
                sharedClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    val raw = resp.body?.string() ?: return null
                    val cleaned = raw.replace(Regex("""^\)\]\}'\s*"""), "")
                    val arr = JSONArray(cleaned)
                    val visitor = arr.optJSONArray(0)
                        ?.optJSONArray(2)
                        ?.optJSONArray(0)
                        ?.optJSONArray(0)
                        ?.optString(13)
                        ?.takeIf { it.isNotBlank() }
                    if (visitor != null) {
                        cachedVisitorData = visitor
                        visitorFetchedAt = System.currentTimeMillis()
                        Log.d(TAG, "Cached YouTube visitorData (${visitor.length} chars)")
                    }
                    visitor
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to fetch visitorData: ${e.message}")
                null
            }
        }
    }

    /**
     * Resolves a direct GoogleVideo CDN audio stream URL synchronously (for Media3 ResolvingDataSource).
     * Checks in-memory cache first (0ms), then VISIONOS InnerTube (~200ms), then fallbacks.
     */
    fun resolveStreamUrlBlocking(videoId: String): String {
        val now = System.currentTimeMillis()
        streamCache[videoId]?.let { cached ->
            if (now - cached.timestampMs < STREAM_CACHE_TTL_MS) {
                return cached.url
            }
        }

        val lock = inFlightLocks.computeIfAbsent(videoId) { Any() }
        synchronized(lock) {
            // Re-check inside per-videoId lock in case another thread just resolved it
            streamCache[videoId]?.let { cached ->
                if (System.currentTimeMillis() - cached.timestampMs < STREAM_CACHE_TTL_MS) {
                    return cached.url
                }
            }

            // 1. Primary: Direct VISIONOS InnerTube on phone IP (~200ms)
            val visionUrl = fetchViaVisionOS(videoId)
            if (!visionUrl.isNullOrBlank()) {
                if (streamCache.size > 400) {
                    streamCache.clear()
                }
                streamCache[videoId] = CachedStream(visionUrl, System.currentTimeMillis())
                return visionUrl
            }

            // 2. Fallback: Use local/LAN backend if available (fast), else direct CDN mirror
            if (ApiConfig.isLocalOrCustomActive()) {
                val base = ApiConfig.BASE_URL.trimEnd('/')
                return "$base/api/stream/$videoId"
            }

            return "https://yt.chocolatemoo53.com/latest_version?id=$videoId&itag=140"
        }
    }

    private fun fetchViaVisionOS(videoId: String): String? {
        val visitor = getVisitorDataBlocking() ?: return null
        val t0 = System.currentTimeMillis()
        return try {
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "VISIONOS")
                        put("clientVersion", "1.02")
                        put("deviceMake", "Apple")
                        put("deviceModel", "RealityDevice17,1")
                        put("osName", "visionOS")
                        put("osVersion", "26.5.23O471")
                        put("hl", "en")
                        put("gl", "IN")
                        put("visitorData", visitor)
                    })
                })
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }

            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .header("Content-Type", "application/json")
                .header("User-Agent", VISIONOS_UA)
                .header("X-YouTube-Client-Name", "101")
                .header("X-YouTube-Client-Version", "1.02")
                .header("Origin", "https://www.youtube.com")
                .header("X-Goog-Visitor-Id", visitor)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            sharedClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "VISIONOS player HTTP ${resp.code} for $videoId")
                    return null
                }
                val body = resp.body?.string() ?: return null
                val root = JSONObject(body)
                val status = root.optJSONObject("playabilityStatus")?.optString("status")
                if (status != "OK") {
                    Log.w(TAG, "VISIONOS playability $status for $videoId")
                    return null
                }

                val streaming = root.optJSONObject("streamingData") ?: return null
                val adaptive = streaming.optJSONArray("adaptiveFormats")
                val chosenUrl = pickBestAudioUrl(adaptive)
                    ?: pickBestAudioUrl(streaming.optJSONArray("formats"))

                if (!chosenUrl.isNullOrBlank()) {
                    Log.i(TAG, "Resolved $videoId directly via VISIONOS in ${System.currentTimeMillis() - t0}ms")
                }
                chosenUrl
            }
        } catch (e: Exception) {
            Log.w(TAG, "VISIONOS resolve failed for $videoId: ${e.message}")
            null
        }
    }

    private fun pickBestAudioUrl(formats: JSONArray?): String? {
        if (formats == null) return null
        var bestFallbackUrl: String? = null
        var bestFallbackBitrate = -1
        var bestOpusUrl: String? = null
        var bestOpusBitrate = -1

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val url = f.optString("url").takeIf { it.startsWith("http") } ?: continue
            val itag = f.optInt("itag", -1)
            val mime = f.optString("mimeType").lowercase()
            val bitrate = f.optInt("bitrate", 0)

            // itag 140 (128kbps AAC M4A) has universal hardware decoding and instant seek
            if (itag == 140) return url

            if (mime.startsWith("audio/")) {
                if (mime.contains("mp4a")) {
                    if (bitrate > bestFallbackBitrate) {
                        bestFallbackBitrate = bitrate
                        bestFallbackUrl = url
                    }
                } else if (bitrate > bestOpusBitrate) {
                    bestOpusBitrate = bitrate
                    bestOpusUrl = url
                }
            }
        }
        return bestFallbackUrl ?: bestOpusUrl
    }
}
