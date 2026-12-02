package com.zmusic.app

import android.app.Application
import com.zmusic.app.data.provider.DirectStreamResolver
import com.zmusic.app.data.repository.MusicRepository
import com.zmusic.app.player.MusicPlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ZMusicApp : Application() {

    lateinit var repository: MusicRepository
        private set

    lateinit var playerController: MusicPlayerController
        private set

    private val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        instance = this
        repository = MusicRepository(this)
        playerController = MusicPlayerController.getInstance(this)

        // Warm up YouTube visitorData, pre-fetch Home sections, and keep backend awake in parallel during splash
        appScope.launch {
            DirectStreamResolver.warmUp()
        }
        appScope.launch {
            runCatching { repository.getOnlineDiscover(allowLong = false) }
        }
        appScope.launch {
            runCatching { repository.getOnlineTrending(allowLong = false) }
        }
        appScope.launch {
            com.zmusic.app.data.api.ApiConfig.triggerEagerWakeup()
            com.zmusic.app.data.api.ApiConfig.autoDetectFastestServer(this@ZMusicApp)
        }
    }

    companion object {
        lateinit var instance: ZMusicApp
            private set
    }
}
