package com.zmusic.app.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.zmusic.app.data.model.Song
import com.zmusic.app.data.provider.DirectStreamResolver
import com.zmusic.app.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
object AudioCacheManager {
    private const val TAG = "AudioCacheManager"
    const val MAX_CACHE_SIZE_BYTES = 1024L * 1024 * 1024 // 1 GB local audio cache
    private const val WIFI_PRECACHE_BYTES = 3L * 1024 * 1024 // 3 MB per track on Wi-Fi
    private const val CELLULAR_PRECACHE_BYTES = 1536L * 1024 // 1.5 MB per track on 4G/5G
    private const val DATA_SAVER_PRECACHE_BYTES = 768L * 1024 // 768 KB in Data Saver mode

    private var simpleCache: SimpleCache? = null
    private var databaseProvider: StandaloneDatabaseProvider? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activePrecacheKeys = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun getCacheOrNull(context: Context): SimpleCache? {
        if (simpleCache != null) return simpleCache
        return try {
            val cacheDir = File(context.cacheDir, "zmusic_audio_cache")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_SIZE_BYTES)
            databaseProvider = StandaloneDatabaseProvider(context.applicationContext)
            simpleCache = SimpleCache(cacheDir, evictor, databaseProvider!!)
            simpleCache
        } catch (t: Throwable) {
            Log.e(TAG, "SimpleCache init failed, falling back to uncached stream: ${t.message}", t)
            null
        }
    }

    suspend fun getCacheUsageBytes(context: Context): Long = withContext(Dispatchers.IO) {
        try {
            getCacheOrNull(context)?.cacheSpace?.coerceAtLeast(0L) ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    suspend fun clearCache(context: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val cache = getCacheOrNull(context)
            if (cache != null) {
                for (key in cache.keys.toList()) {
                    runCatching { cache.removeResource(key) }
                }
            }
            DirectStreamResolver.clearStreamCache()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear audio cache: ${e.message}", e)
            false
        }
    }

    private fun isUnmeteredNetwork(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun createHttpDataSourceFactory(): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(15000)
            .setUserAgent("Z-Music/1.0")
    }

    private fun createResolvingUpstreamFactory(context: Context): DataSource.Factory {
        val baseUpstream = DefaultDataSource.Factory(context, createHttpDataSourceFactory())
        return ResolvingDataSource.Factory(baseUpstream, object : ResolvingDataSource.Resolver {
            override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                val vid = DirectStreamResolver.extractVideoId(dataSpec.uri) ?: return dataSpec
                val preferSec = dataSpec.uri.getQueryParameter("fallback") == "1"
                val realUrl = DirectStreamResolver.resolveStreamUrlBlocking(vid, preferSecondary = preferSec)
                return dataSpec.buildUpon()
                    .setUri(Uri.parse(realUrl))
                    .setKey(dataSpec.key ?: DirectStreamResolver.cacheKey(vid))
                    .build()
            }
        })
    }

    fun getCacheDataSourceFactory(context: Context): DataSource.Factory {
        val upstreamFactory = createResolvingUpstreamFactory(context)
        val cache = getCacheOrNull(context) ?: return upstreamFactory

        val cacheSink = CacheDataSink.Factory()
            .setCache(cache)

        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheSink)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Network-aware smart pre-caching into 1 GB disk cache:
     * - Data Saver ON: next 1 track, 768 KB
     * - Mobile 4G/5G: next 1 track, 1.5 MB
     * - Wi-Fi / Unmetered: next 4 tracks concurrently, 3 MB each
     */
    fun preCacheNextSongs(context: Context, queue: List<Song>, currentIndex: Int) {
        if (queue.isEmpty()) return
        scope.launch {
            val isDataSaver = AppSettings.getInstance(context).dataSaverMode.value
            val isWifi = isUnmeteredNetwork(context)

            val (maxSongs, precacheBytes) = when {
                isDataSaver -> 1 to DATA_SAVER_PRECACHE_BYTES
                isWifi -> 4 to WIFI_PRECACHE_BYTES
                else -> 1 to CELLULAR_PRECACHE_BYTES
            }

            val nextSongs = queue.drop(currentIndex + 1).take(maxSongs)
            if (nextSongs.isEmpty()) return@launch
            val cache = getCacheOrNull(context) ?: return@launch
            val resolvingFactory = createResolvingUpstreamFactory(context)

            nextSongs.map { song ->
                async(Dispatchers.IO) {
                    val vid = song.videoId
                    val uriString = song.streamUri ?: song.contentUri
                    if (!uriString.startsWith("http://") && !uriString.startsWith("https://")) {
                        return@async
                    }
                    val key = if (!vid.isNullOrBlank()) DirectStreamResolver.cacheKey(vid) else uriString
                    if (!activePrecacheKeys.add(key)) return@async

                    try {
                        val alreadyCached = cache.getCachedBytes(key, 0, precacheBytes)
                        if (alreadyCached >= (precacheBytes / 2).coerceAtLeast(384L * 1024L)) {
                            return@async
                        }

                        val uri = if (!vid.isNullOrBlank()) {
                            Uri.parse(DirectStreamResolver.virtualUri(vid))
                        } else {
                            Uri.parse(uriString)
                        }

                        val dataSpec = DataSpec.Builder()
                            .setUri(uri)
                            .setKey(key)
                            .setLength(precacheBytes)
                            .build()

                        val cacheWriter = CacheWriter(
                            CacheDataSource.Factory()
                                .setCache(cache)
                                .setUpstreamDataSourceFactory(resolvingFactory)
                                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                                .createDataSource(),
                            dataSpec,
                            null,
                            null
                        )
                        cacheWriter.cache()
                        Log.d(TAG, "Pre-cached '${song.title}' (${precacheBytes / 1024}KB, wifi=$isWifi, saver=$isDataSaver)")
                    } catch (e: Exception) {
                        Log.d(TAG, "Pre-cache skipped for '${song.title}': ${e.message}")
                    } finally {
                        activePrecacheKeys.remove(key)
                    }
                }
            }.awaitAll()
        }
    }
}
