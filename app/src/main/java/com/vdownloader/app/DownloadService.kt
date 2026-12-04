package com.vdownloader.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

enum class Mode { HD, SD, AUDIO }

/** One queued job: a video link, or a batch of images. */
data class Task(val url: String, val mode: Mode, val images: List<Img>? = null,
                val referer: String = "", val ua: String = "",
                val items: String? = null, val count: Int = 1)   // items = "1,3,4" for multi-video links
enum class Phase { IDLE, BUSY, DONE, FAILED, CANCELLED }

data class DlState(
    val phase: Phase = Phase.IDLE,
    val text: String = "",
    val progress: Float = -1f,      // -1 = indeterminate
    val site: Site? = null,
    val loginSite: Site? = null,    // set when the failure needs a login
    val lastUrl: String? = null,
    val lastMode: Mode = Mode.HD,
    val savedUri: Uri? = null,
    val savedMime: String = "video/mp4",
    val queued: Int = 0,
)

/**
 * Downloads run here, as a foreground service with a notification,
 * so they keep going when the app is in the background or the screen is off.
 */
class DownloadService : Service() {

    companion object {
        const val FOLDER = "Video Downloader"
        private const val CH_PROGRESS = "progress"
        private const val CH_DONE = "done"
        private const val NOTIF_ID = 1
        private const val ACTION_START = "start"
        private const val ACTION_CANCEL = "cancel"
        private const val ACTION_IMAGES = "images"
        private const val PROCESS_ID = "vd"

        private val _state = MutableStateFlow(DlState())
        val state: StateFlow<DlState> = _state

        fun start(ctx: Context, url: String, mode: Mode, items: String? = null, count: Int = 1) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)
                .setAction(ACTION_START).putExtra("url", url).putExtra("mode", mode.name)
                .putExtra("items", items).putExtra("count", count))
        }

        private var pendingImages: Task? = null

        fun startImages(ctx: Context, imgs: List<Img>, referer: String, ua: String) {
            pendingImages = Task(referer, Mode.HD, imgs, referer, ua)
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)
                .setAction(ACTION_IMAGES))
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL))
        }

        fun clearMessage() {
            if (_state.value.phase != Phase.BUSY) _state.value = DlState()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ArrayDeque<Task>()
    private var worker: Job? = null
    @Volatile private var cancelled = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Downloading", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Download complete", NotificationManager.IMPORTANCE_DEFAULT))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vd:download").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> { cancelAll(); return START_NOT_STICKY }
            ACTION_START -> {
                val url = intent.getStringExtra("url") ?: return START_NOT_STICKY
                val mode = Mode.valueOf(intent.getStringExtra("mode") ?: Mode.HD.name)
                goForeground(progressNotif("Starting…", -1f))
                enqueue(Task(url, mode, items = intent.getStringExtra("items"),
                    count = intent.getIntExtra("count", 1)))
            }
            ACTION_IMAGES -> {
                val t = pendingImages ?: return START_NOT_STICKY
                pendingImages = null
                goForeground(progressNotif("Starting…", -1f))
                enqueue(t)
            }
        }
        return START_NOT_STICKY
    }

    private fun enqueue(t: Task) {
        synchronized(queue) { queue.addLast(t) }
        if (worker?.isActive == true) {
            _state.value = _state.value.copy(queued = queue.size)
        } else {
            worker = scope.launch { runQueue() }
        }
    }

    private fun goForeground(n: android.app.Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    private suspend fun runQueue() {
        wakeLock?.acquire(3 * 60 * 60 * 1000L)
        try {
            while (true) {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                cancelled = false
                if (next.images != null) runImages(next) else runOne(next.url, next.mode, next.items, next.count)
            }
        } finally {
            wakeLock?.let { if (it.isHeld) it.release() }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun runOne(url: String, mode: Mode, items: String? = null, count: Int = 1) {
        val site = Site.fromUrl(url)          // null = any other website
        val label = site?.label ?: Errors.hostLabel(url)
        fun busy(text: String, p: Float = -1f) {
            _state.value = DlState(Phase.BUSY, text, p, site, null, url, mode, queued = queue.size)
            val now = System.currentTimeMillis()
            if (now - lastNotify > 700 || p < 0) {
                lastNotify = now
                nm.notify(NOTIF_ID, progressNotif(text, p))
            }
        }

        busy("Getting ready…")
        val initError = App.engineReady.await()
        if (initError != null) {
            finishFailed(url, mode, site, label, "Downloader failed to start: $initError", null); return
        }

        busy(if (count > 1) "Finding $count $label videos…" else "Finding $label video…")
        var cur = 1
        val result = runCatching { download(url, mode, items, onItem = { cur = it }) { p, eta ->
            val which = if (count > 1) "Video $cur of $count  •  " else ""
            if (p >= 0) busy("${which}Downloading… ${p.toInt()}%" +
                (if (eta > 0) "  •  ${eta}s left" else ""), p)
        } }

        if (cancelled) {
            _state.value = DlState(Phase.CANCELLED, "Download cancelled.", lastUrl = url, lastMode = mode)
            return
        }
        result.onSuccess { (uri, names) ->
            Cookies.saveAll()
            val mime = if (mode == Mode.AUDIO) "audio/mpeg" else "video/mp4"
            val where = if (mode == Mode.AUDIO) "Music/$FOLDER" else "Movies/$FOLDER"
            val title = if (names.size > 1) "✓ ${names.size} $label videos saved" else "✓ $label video saved"
            val detail = if (names.size > 1) names.take(5).joinToString("\n") + (if (names.size > 5) "\n…" else "") else names.first()
            _state.value = DlState(Phase.DONE, "$title\n$detail\n($where)",
                100f, site, null, url, mode, uri, mime, queue.size)
            doneNotif(title, if (names.size > 1) "Tap to open" else names.first(), uri, image = names.size > 1)
        }.onFailure { t ->
            val needsLogin = site != null &&
                (Errors.isLoginError(t) || (site == Site.X && Errors.hiddenOnX(t)))
            finishFailed(url, mode, site, label, Errors.friendly(t, label, site != null), if (needsLogin) site else null)
        }
    }

    private fun runImages(t: Task) {
        val imgs = t.images ?: return
        val label = Errors.hostLabel(t.referer)
        var ok = 0
        var lastUri: android.net.Uri? = null
        imgs.forEachIndexed { i, img ->
            if (cancelled) return@forEachIndexed
            val text = "Saving images… ${i + 1} of ${imgs.size}"
            _state.value = DlState(Phase.BUSY, text, i * 100f / imgs.size, null, null, t.url, Mode.HD, queued = queue.size)
            nm.notify(NOTIF_ID, progressNotif(text, i * 100f / imgs.size))
            try { lastUri = Images.downloadOne(this, img, t.referer, t.ua, i); ok++ } catch (_: Exception) { }
        }
        if (cancelled) {
            _state.value = DlState(Phase.CANCELLED, "Cancelled — $ok image(s) saved.")
            return
        }
        val failed = imgs.size - ok
        val msg = "✓ $ok image(s) saved from $label" +
            (if (failed > 0) "\n$failed could not be downloaded" else "") +
            "\n(Pictures/$FOLDER)"
        _state.value = DlState(if (ok > 0) Phase.DONE else Phase.FAILED,
            if (ok > 0) msg else "Couldn't download these images. The site may block downloads.",
            100f, null, null, t.url, Mode.HD, lastUri, "image/*", queue.size)
        if (ok > 0) lastUri?.let { doneNotif("✓ $ok image(s) saved", label, it, image = true) }
    }

    private fun finishFailed(url: String, mode: Mode, site: Site?, label: String, msg: String, loginSite: Site?) {
        _state.value = DlState(Phase.FAILED, msg, -1f, site, loginSite, url, mode, queued = queue.size)
        val open = PendingIntent.getActivity(this, 2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        nm.notify(System.currentTimeMillis().toInt(), NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("$label download failed")
            .setContentText(msg.lines().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(msg))
            .setContentIntent(open).setAutoCancel(true).build())
    }

    private fun cancelAll() {
        cancelled = true
        synchronized(queue) { queue.clear() }
        try { YoutubeDL.getInstance().destroyProcessById(PROCESS_ID) } catch (_: Exception) {}
        _state.value = DlState(Phase.CANCELLED, "Download cancelled.",
            lastUrl = _state.value.lastUrl, lastMode = _state.value.lastMode)
        if (worker?.isActive != true) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---- notifications ----
    private fun progressNotif(text: String, p: Float): android.app.Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val q = queue.size
        return NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(if (q > 0) "Downloading video (+$q in queue)" else "Downloading video")
            .setContentText(text)
            .setProgress(100, if (p < 0) 0 else p.toInt(), p < 0)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun doneNotif(title: String, name: String, uri: Uri, image: Boolean = false) {
        val target = if (image) Intent(this, DownloadsActivity::class.java)
            else Intent(this, PlayerActivity::class.java).setData(uri)
        val play = PendingIntent.getActivity(this, uri.hashCode(), target, PendingIntent.FLAG_IMMUTABLE)
        nm.notify(uri.hashCode(), NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(name)
            .setContentIntent(play).setAutoCancel(true).build())
    }

    // ---- the actual download ----
    private fun download(url: String, mode: Mode, items: String?, onItem: (Int) -> Unit,
                         onProgress: (Float, Long) -> Unit): Pair<Uri, List<String>> {
        val tmp = File(cacheDir, "dl").apply { deleteRecursively(); mkdirs() }
        val req = YoutubeDLRequest(url).apply {
            addOption("-o", "${tmp.absolutePath}/%(title).60B [%(id)s]_%(autonumber)s.%(ext)s")
            addOption("--no-mtime")
            if (items != null) {
                addOption("--yes-playlist")
                addOption("--playlist-items", items)
                addOption("--ignore-errors")          // one bad video shouldn't stop the rest
            } else addOption("--no-playlist")
            addOption("--restrict-filenames")
            Cookies.export(File(cacheDir, "auth").apply { mkdirs() })?.let {
                addOption("--cookies", it.absolutePath)
            }
            when (mode) {
                Mode.HD -> { addOption("-f", "bv*+ba/b"); addOption("--merge-output-format", "mp4") }
                Mode.SD -> { addOption("-f", "b[height<=480]/bv*[height<=480]+ba/sd/b"); addOption("--merge-output-format", "mp4") }
                Mode.AUDIO -> { addOption("-f", "ba/b"); addOption("-x"); addOption("--audio-format", "mp3") }
            }
        }
        val itemRx = Regex("""Downloading item (\d+) of (\d+)""")
        val err = runCatching {
            YoutubeDL.getInstance().execute(req, PROCESS_ID) { p, eta, line ->
                itemRx.find(line)?.let { onItem(it.groupValues[1].toInt()) }
                onProgress(p, eta)
            }
        }.exceptionOrNull()
        if (cancelled) throw InterruptedException("cancelled")

        val files = tmp.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in setOf("mp4", "mkv", "webm", "mp3", "m4a") }
            ?.sortedBy { it.name }
            .orEmpty()
        // With several videos, keep whatever succeeded; otherwise report the real error
        if (files.isEmpty()) throw err ?: IllegalStateException("No file was created")
        var last: Uri? = null
        for (f in files) last = saveToMediaStore(f, mode == Mode.AUDIO)
        tmp.deleteRecursively()
        return last!! to files.map { it.name }
    }

    private fun saveToMediaStore(file: File, audio: Boolean): Uri {
        val mime = when (file.extension.lowercase()) {
            "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"
            "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
        val collection = if (audio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val folder = (if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/$FOLDER"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IllegalStateException("Could not save to Gallery")
        contentResolver.openOutputStream(uri)!!.use { os -> file.inputStream().use { it.copyTo(os) } }
        values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        return uri
    }
}

object Errors {
    fun isLoginError(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return listOf("login", "log in", "cookies", "private", "rate-limit", "rate limit",
            "not available", "cannot parse data", "authentication", "sign in", "age-restricted",
            "nsfw", "protected").any { it in m }
    }

    /** X returns "no video" for 18+/sensitive posts when not logged in. */
    fun hiddenOnX(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return "no video" in m || "nsfw" in m || "sensitive" in m || "age-restricted" in m ||
            "unavailable" in m || "not available" in m || "suspended" in m
    }

    /** "https://www.dailymotion.com/video/x" → "dailymotion.com" */
    fun hostLabel(url: String): String =
        (runCatching { java.net.URI(url).host }.getOrNull() ?: "Website").removePrefix("www.").removePrefix("m.")

    fun friendly(t: Throwable, platform: String, knownSite: Boolean = true): String {
        val msg = (t.message ?: "").lowercase()
        return when {
            !knownSite && ("unsupported url" in msg || "no video" in msg || "no media" in msg) ->
                "No downloadable video found on this page. Open the video itself and share/copy that link, or the site may protect its videos (e.g. Netflix, paid streaming)."
            !knownSite && ("drm" in msg) ->
                "This video is DRM-protected (paid streaming), so it can't be downloaded."
            !knownSite && ("login" in msg || "sign in" in msg || "cookies" in msg || "private" in msg) ->
                "$platform requires you to be signed in to watch this video, so it can't be downloaded."
            platform == "X" && hiddenOnX(t) && !Cookies.isLoggedIn(Site.X) ->
                "X hides this video (18+ / sensitive post). Log in to X with the button below, then it will download."
            platform == "X" && hiddenOnX(t) ->
                "X still won't show this video. In the X app or website, go to Settings → Privacy and safety → Content you see and turn ON \"Display media that may contain sensitive content\", then try again."
            isLoginError(t) ->
                "$platform requires a login. Log in once with the button below, then this video will download."
            "no video" in msg && (platform == "Instagram" || platform == "X") ->
                "This post has no video (only photos or text)."
            "unable to resolve host" in msg || "network" in msg || "timed out" in msg ->
                "Check your internet connection."
            "unsupported url" in msg -> "This link is not supported. Share the direct link to the video."
            "no video formats" in msg || "requested format" in msg ->
                "This quality is not available for this video. Try another option."
            else -> "Download failed.\n" + (t.message ?: "").lines().lastOrNull { it.isNotBlank() }.orEmpty().take(200)
        }
    }
}
