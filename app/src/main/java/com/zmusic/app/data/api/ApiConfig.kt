package com.zmusic.app.data.api

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

object ApiConfig {
    const val LOCAL_URL = "http://127.0.0.1:3000/"
    const val WIFI_URL  = "http://10.217.198.31:3000/"
    const val DEFAULT_CLOUD_URL = "https://musicplayer-blyl.onrender.com/"

    @Volatile
    var activeUrl: String = DEFAULT_CLOUD_URL

    val BASE_URL: String
        get() = activeUrl

    const val CONNECT_TIMEOUT_SECONDS = 12L
    const val READ_TIMEOUT_SECONDS    = 20L
    const val WRITE_TIMEOUT_SECONDS   = 15L

    private const val PREFS_NAME = "zmusic_api_prefs"
    private const val KEY_CUSTOM_URL = "custom_server_url"

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(700, TimeUnit.MILLISECONDS)
        .readTimeout(700, TimeUnit.MILLISECONDS)
        .build()

    private val wakeupClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun isLocalOrCustomActive(): Boolean = activeUrl != DEFAULT_CLOUD_URL

    fun getSavedServerUrl(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_CUSTOM_URL, null)?.takeIf { it.isNotBlank() }
    }

    fun saveServerUrl(context: Context, url: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val clean = if (url.endsWith("/")) url else "$url/"
        prefs.edit().putString(KEY_CUSTOM_URL, clean).apply()
        activeUrl = clean
    }

    fun triggerEagerWakeup() {
        // Always keep Render container awake even while on local Wi-Fi/USB
        val target = DEFAULT_CLOUD_URL.trimEnd('/') + "/api/health"
        val req = Request.Builder().url(target).build()
        wakeupClient.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                response.close()
            }
        })
    }

    suspend fun checkServerHealth(url: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val target = url.trimEnd('/') + "/api/health"
            val req = Request.Builder().url(target).build()
            probeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful && (resp.body?.string()?.contains("ok") == true)
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun autoDetectFastestServer(context: Context? = null) = withContext(Dispatchers.IO) {
        coroutineScope {
            val saved = context?.let { getSavedServerUrl(it) }
            val savedCheck = async { if (!saved.isNullOrBlank()) checkServerHealth(saved) else false }
            val localCheck = async { checkServerHealth(LOCAL_URL) }
            val wifiCheck  = async { checkServerHealth(WIFI_URL) }

            when {
                !saved.isNullOrBlank() && savedCheck.await() -> activeUrl = saved
                localCheck.await() -> activeUrl = LOCAL_URL
                wifiCheck.await() -> activeUrl = WIFI_URL
                else -> activeUrl = DEFAULT_CLOUD_URL
            }
        }
    }
}
