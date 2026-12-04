package com.zmusic.app.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

class AppSettings private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("zmusic_app_settings", Context.MODE_PRIVATE)

    private val _allowLongTracks = MutableStateFlow(prefs.getBoolean(KEY_ALLOW_LONG, false))
    val allowLongTracks: StateFlow<Boolean> = _allowLongTracks.asStateFlow()

    private val _dataSaverMode = MutableStateFlow(prefs.getBoolean(KEY_DATA_SAVER, false))
    val dataSaverMode: StateFlow<Boolean> = _dataSaverMode.asStateFlow()

    private val _searchHistory = MutableStateFlow(loadSearchHistory())
    val searchHistory: StateFlow<List<String>> = _searchHistory.asStateFlow()

    fun setAllowLongTracks(allowed: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_LONG, allowed).apply()
        _allowLongTracks.value = allowed
    }

    fun setDataSaverMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DATA_SAVER, enabled).apply()
        _dataSaverMode.value = enabled
    }

    fun addSearchHistory(rawQuery: String) {
        val clean = rawQuery.trim()
        if (clean.length < 2) return
        val updated = buildList {
            add(clean)
            _searchHistory.value.forEach { existing ->
                if (!existing.equals(clean, ignoreCase = true) && size < MAX_HISTORY_ITEMS) {
                    add(existing)
                }
            }
        }
        saveSearchHistory(updated)
    }

    fun removeSearchHistoryItem(item: String) {
        val updated = _searchHistory.value.filterNot { it.equals(item, ignoreCase = true) }
        saveSearchHistory(updated)
    }

    fun clearSearchHistory() {
        saveSearchHistory(emptyList())
    }

    private fun loadSearchHistory(): List<String> {
        val raw = prefs.getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i -> arr.optString(i) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveSearchHistory(items: List<String>) {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        prefs.edit().putString(KEY_SEARCH_HISTORY, arr.toString()).apply()
        _searchHistory.value = items
    }

    companion object {
        private const val KEY_ALLOW_LONG = "allow_long_tracks"
        private const val KEY_DATA_SAVER = "data_saver_mode"
        private const val KEY_SEARCH_HISTORY = "search_history_list"
        private const val MAX_HISTORY_ITEMS = 15

        @Volatile
        private var instance: AppSettings? = null

        fun getInstance(context: Context): AppSettings {
            return instance ?: synchronized(this) {
                instance ?: AppSettings(context.applicationContext).also { instance = it }
            }
        }
    }
}
