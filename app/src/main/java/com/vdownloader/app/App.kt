package com.vdownloader.app

import android.app.Application
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class App : Application() {

    companion object {
        /** Completes with null when ready, or with an error message. */
        val engineReady = CompletableDeferred<String?>()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        try { Cookies.init(this) } catch (e: Throwable) { CrashLog.save(this, e, "cookies init") }
        try { DownloadService.loadSaved(this) } catch (e: Throwable) { CrashLog.save(this, e, "queue load") }
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(this@App)
                FFmpeg.getInstance().init(this@App)
            } catch (e: Exception) {
                Log.e("VD", "init failed", e)
                engineReady.complete(e.message ?: "Engine failed to start")
                return@launch
            }
            // Sites change often; get the newest yt-dlp before the first download
            // (wait up to 30 s, then carry on with what we have).
            val update = appScope.async {
                try { YoutubeDL.getInstance().updateYoutubeDL(this@App, YoutubeDL.UpdateChannel.NIGHTLY) }
                catch (e: Exception) { Log.w("VD", "yt-dlp update skipped: ${e.message}") }
            }
            withTimeoutOrNull(30_000) { update.await() }
            engineReady.complete(null)
        }
    }
}
