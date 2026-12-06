package io.github.kid141252010.fantastic

import android.app.Application
import android.app.Activity
import android.os.Bundle
import android.content.res.Configuration
import io.github.kid141252010.fantastic.localization.AppText
import io.github.kid141252010.fantastic.localization.AppLanguages
import io.github.kid141252010.fantastic.data.AppleCatalogApi
import io.github.kid141252010.fantastic.data.AppleRegions
import io.github.kid141252010.fantastic.data.FantasticApi
import io.github.kid141252010.fantastic.data.MusicLibrary
import io.github.kid141252010.fantastic.data.MusicProvider
import io.github.kid141252010.fantastic.data.ProviderAccountClient
import io.github.kid141252010.fantastic.data.ProviderAccountStore
import io.github.kid141252010.fantastic.data.QqAccountClient
import io.github.kid141252010.fantastic.data.NeteaseAccountClient
import io.github.kid141252010.fantastic.data.NeteaseApi
import io.github.kid141252010.fantastic.data.Prefs
import io.github.kid141252010.fantastic.data.QqApi
import io.github.kid141252010.fantastic.data.LyricPhraseDictionary
import io.github.kid141252010.fantastic.lyrics.LyricsController
import io.github.kid141252010.fantastic.fonts.FontRepository
import io.github.kid141252010.fantastic.playback.AudioFileTransfer
import io.github.kid141252010.fantastic.playback.NativeAudioHttp
import io.github.kid141252010.fantastic.playback.OfflineDownloads
import io.github.kid141252010.fantastic.playback.PlaybackCache
import io.github.kid141252010.fantastic.playback.PlayerConnection
import io.github.kid141252010.fantastic.playback.createMotionArtworkDataSource
import okhttp3.Dispatcher
import java.io.File

/** 手动依赖注入：整个进程共用一份设置、API 客户端和播放器连接。 */
class FantasticApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var api: FantasticApi
        private set
    internal lateinit var fonts: FontRepository
        private set
    val player: PlayerConnection by lazy { PlayerConnection(this) }
    internal val appleMediaClient by lazy {
        api.client.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 16
        }).build()
    }
    internal val audioHttp by lazy { NativeAudioHttp(api.client) }
    private val audioTransfer by lazy { AudioFileTransfer(this, api, appleMediaClient, audioHttp, netease) }
    internal val downloads by lazy { OfflineDownloads(this, prefs, audioTransfer) }
    internal val playbackCache by lazy { PlaybackCache(this, prefs, audioTransfer) }
    val apple by lazy { AppleCatalogApi(api, prefs, File(cacheDir, "apple-motion-artwork.json")) }
    internal val appleRegions by lazy { AppleRegions(this, apple, api.client) }
    internal val motionArtworkDataSource by lazy { createMotionArtworkDataSource(this) }
    val netease by lazy { NeteaseApi(api, prefs) }
    internal val providerAccounts by lazy { ProviderAccountStore(this) }
    internal val qqAccount by lazy { QqAccountClient(providerAccounts) }
    internal val neteaseAccount by lazy { NeteaseAccountClient(providerAccounts) }
    val qq by lazy { QqApi(api) }
    val library by lazy { MusicLibrary(this) }
    internal val lyricPhraseDictionary by lazy { LyricPhraseDictionary(this, prefs) }
    private val lyricsDelegate = lazy { LyricsController(this, api, apple, netease, player, prefs) }
    val lyrics by lyricsDelegate

    internal fun onAppLanguageChanged() {
        if (lyricsDelegate.isInitialized()) lyrics.onAppLanguageChanged()
        fonts.onAppLanguageChanged()
    }

    internal fun providerClient(provider: MusicProvider): ProviderAccountClient = when (provider) {
        MusicProvider.QQ -> qqAccount
        MusicProvider.Netease -> neteaseAccount
    }

    override fun onCreate() {
        super.onCreate()
        AppLanguages.initialize(this)
        AppText.refresh(this)
        prefs = Prefs(this)
        api = FantasticApi(prefs)
        fonts = FontRepository(this, prefs)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                if (++started == 1) fonts.foregroundChanged(true)
            }
            override fun onActivityStopped(activity: Activity) {
                if (--started == 0 && !activity.isChangingConfigurations) fonts.foregroundChanged(false)
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        appleRegions.start(prefs.baseUrl)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AppText.refresh(this)
        onAppLanguageChanged()
    }
}
