package com.adeelehsan.fbdownloader

import android.app.Application
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {

    companion object {
        /** Completes with null when the engine is ready, or with an error message. */
        val engineReady = CompletableDeferred<String?>()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(this@App)
                FFmpeg.getInstance().init(this@App)
                engineReady.complete(null)
            } catch (e: Exception) {
                Log.e("FBDL", "init failed", e)
                engineReady.complete(e.message ?: "Engine failed to start")
                return@launch
            }
            // Facebook changes often; keep yt-dlp fresh. Silent if offline.
            try {
                YoutubeDL.getInstance().updateYoutubeDL(this@App)
            } catch (e: Exception) {
                Log.w("FBDL", "yt-dlp update skipped: ${e.message}")
            }
        }
    }
}
