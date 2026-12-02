package com.zmusic.app.data.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AppSettings private constructor(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("zmusic_app_settings", Context.MODE_PRIVATE)

    private val _allowLongTracks = MutableStateFlow(prefs.getBoolean(KEY_ALLOW_LONG, false))
    val allowLongTracks: StateFlow<Boolean> = _allowLongTracks.asStateFlow()

    private val _dataSaverMode = MutableStateFlow(prefs.getBoolean(KEY_DATA_SAVER, false))
    val dataSaverMode: StateFlow<Boolean> = _dataSaverMode.asStateFlow()

    fun setAllowLongTracks(allowed: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_LONG, allowed).apply()
        _allowLongTracks.value = allowed
    }

    fun setDataSaverMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DATA_SAVER, enabled).apply()
        _dataSaverMode.value = enabled
    }

    companion object {
        private const val KEY_ALLOW_LONG = "allow_long_tracks"
        private const val KEY_DATA_SAVER = "data_saver_mode"

        @Volatile
        private var instance: AppSettings? = null

        fun getInstance(context: Context): AppSettings {
            return instance ?: synchronized(this) {
                instance ?: AppSettings(context.applicationContext).also { instance = it }
            }
        }
    }
}
