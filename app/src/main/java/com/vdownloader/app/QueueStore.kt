package com.vdownloader.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume

/** Saves the download queue to the phone so it survives the app being closed or the phone restarting. */
object QueueStore {
    private fun file(ctx: Context) = File(ctx.filesDir, "queue.json")

    fun save(ctx: Context, tasks: List<Task>) {
        try {
            val arr = JSONArray()
            for (t in tasks) arr.put(JSONObject().apply {
                put("url", t.url); put("mode", t.mode.name); put("id", t.id)
                put("referer", t.referer); put("ua", t.ua)
                t.items?.let { put("items", it) }; put("count", t.count)
                put("held", t.held); put("progress", t.progress.toDouble()); put("nextImage", t.nextImage)
                t.images?.let { imgs ->
                    put("images", JSONArray().apply {
                        imgs.forEach { i -> put(JSONObject().apply {
                            put("thumb", i.thumb); put("w", i.w); put("h", i.h)
                            put("c", JSONArray(i.candidates))
                        }) }
                    })
                }
            })
            val tmp = File(ctx.filesDir, "queue.json.tmp")
            tmp.writeText(arr.toString()); tmp.renameTo(file(ctx))
        } catch (_: Throwable) {}
    }

    fun load(ctx: Context): List<Task> = try {
        val f = file(ctx)
        if (!f.exists()) emptyList() else {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val imgs = o.optJSONArray("images")?.let { a ->
                    (0 until a.length()).map { k ->
                        val io = a.getJSONObject(k); val c = io.getJSONArray("c")
                        Img(io.getString("thumb"), (0 until c.length()).map { c.getString(it) }, io.optInt("w"), io.optInt("h"))
                    }
                }
                Task(o.getString("url"), runCatching { Mode.valueOf(o.getString("mode")) }.getOrDefault(Mode.HD),
                    imgs, o.optString("referer"), o.optString("ua"),
                    if (o.has("items")) o.getString("items") else null, o.optInt("count", 1), o.getLong("id")).apply {
                    held = o.optBoolean("held"); progress = o.optDouble("progress", -1.0).toFloat()
                    nextImage = o.optInt("nextImage")
                }
            }
        }
    } catch (_: Throwable) { emptyList() }
}

/** Internet on/off checks and waiting for the connection to come back. */
object Net {
    fun isOnline(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** Suspends until the phone is online again (checks every 15 s as a backup). */
    suspend fun awaitOnline(ctx: Context) {
        while (!isOnline(ctx)) {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            withTimeoutOrNull(15_000) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) { if (cont.isActive) cont.resume(Unit) }
                    }
                    try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) { if (cont.isActive) cont.resume(Unit) }
                    cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(cb) } }
                }
            }
            delay(2000)   // let the connection settle
        }
    }
}
