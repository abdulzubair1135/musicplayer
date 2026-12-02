package com.zmusic.app.player

import android.content.Context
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
object AudioCacheManager {
    private const val TAG = "AudioCacheManager"
    private const val CACHE_SIZE = 1024L * 1024 * 1024 // 1 GB local audio cache
    private const val PRECACHE_BYTES = 3L * 1024 * 1024 // 3 MB per upcoming track for instant playback

    private var simpleCache: SimpleCache? = null
    private var databaseProvider: StandaloneDatabaseProvider? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activePrecacheKeys = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun getCache(context: Context): SimpleCache {
        if (simpleCache == null) {
            val cacheDir = File(context.cacheDir, "zmusic_audio_cache")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val evictor = LeastRecentlyUsedCacheEvictor(CACHE_SIZE)
            databaseProvider = StandaloneDatabaseProvider(context)
            simpleCache = SimpleCache(cacheDir, evictor, databaseProvider!!)
        }
        return simpleCache!!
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
                val realUrl = DirectStreamResolver.resolveStreamUrlBlocking(vid)
                return dataSpec.buildUpon()
                    .setUri(Uri.parse(realUrl))
                    .setKey(dataSpec.key ?: DirectStreamResolver.cacheKey(vid))
                    .build()
            }
        })
    }

    fun getCacheDataSourceFactory(context: Context): DataSource.Factory {
        val cache = getCache(context)
        val upstreamFactory = createResolvingUpstreamFactory(context)

        val cacheSink = CacheDataSink.Factory()
            .setCache(cache)

        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(cacheSink)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Pre-buffers the next 4 songs concurrently into the 1 GB local disk cache
     * using stable cache keys so skips start with zero network latency.
     */
    fun preCacheNextSongs(context: Context, queue: List<Song>, currentIndex: Int) {
        if (queue.isEmpty()) return
        scope.launch {
            val nextSongs = queue.drop(currentIndex + 1).take(4)
            if (nextSongs.isEmpty()) return@launch
            val cache = getCache(context)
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
                        // Skip if already sufficiently cached (>= 512 KB on disk)
                        val alreadyCached = cache.getCachedBytes(key, 0, PRECACHE_BYTES)
                        if (alreadyCached >= 512L * 1024L) {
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
                            .setLength(PRECACHE_BYTES)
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
                        Log.d(TAG, "Pre-cached track '${song.title}' ($key)")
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
