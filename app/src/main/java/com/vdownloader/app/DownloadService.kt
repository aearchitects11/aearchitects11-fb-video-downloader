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
                val items: String? = null, val count: Int = 1,   // items = "1,3,4" for multi-video links
                val id: Long = System.nanoTime()) {
    @Volatile var held = false
    @Volatile var progress = -1f
    @Volatile var status = ""
    @Volatile var nextImage = 0
    @Volatile var retries = 0   // images already saved, so a held batch doesn't repeat them
    val title: String get() {
        val host = Errors.hostLabel(url)
        return when {
            images != null -> "${images.size} images  •  $host"
            count > 1 -> "$count videos  •  $host"
            else -> host + "  •  " + url.substringAfter("://").substringAfter('/').take(40)
        } + when (mode) { Mode.SD -> "  (Small)"; Mode.AUDIO -> "  (MP3)"; else -> "" }
    }
}

/** What the queue screen shows for each job. */
data class QView(val id: Long, val title: String, val status: String, val progress: Float,
                 val held: Boolean, val running: Boolean)

enum class Stop { CANCEL, HOLD }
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
        private const val ACTION_KICK = "kick"
        private const val ACTION_WARM = "warm"
        private const val PROCESS_ID = "vd"

        private val _state = MutableStateFlow(DlState())
        val state: StateFlow<DlState> = _state

        @Volatile private var instance: DownloadService? = null
        private val main = android.os.Handler(android.os.Looper.getMainLooper())

        /** Adds a job. If the service is already running we hand it over directly (works from background too). */
        fun start(ctx: Context, url: String, mode: Mode, items: String? = null, count: Int = 1) {
            val t = Task(url, mode, items = items, count = count)
            instance?.let { svc -> main.post { svc.enqueue(t) }; return }
            synchronized(lock) { waiting.add(t) }; publish(); persist()
            launch(ctx, ACTION_KICK)
        }

        /** Called while the app is on screen, before slow work (checking a link), so the service is
         *  already running if the user leaves the app before the download is added. */
        fun warmUp(ctx: Context) {
            if (instance == null) launch(ctx, ACTION_WARM)
        }

        private fun launch(ctx: Context, action: String) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java).setAction(action))
            } catch (e: Exception) {
                // Android refuses to start background work while the app isn't visible.
                // The job stays in the queue and starts next time the app is opened.
                _state.value = DlState(Phase.FAILED,
                    "Couldn't start the download in the background. Open the app and it will continue from the queue.")
                publish()
            }
        }

        /** Restart anything still waiting (e.g. after the system stopped the service). */
        fun resumePending(ctx: Context) {
            if (instance == null && waitingCount() > 0) launch(ctx, ACTION_KICK)
        }

        fun startImages(ctx: Context, imgs: List<Img>, referer: String, ua: String) {
            val t = Task(referer, Mode.HD, imgs, referer, ua)
            instance?.let { svc -> main.post { svc.enqueue(t) }; return }
            synchronized(lock) { waiting.add(t) }; publish(); persist()
            launch(ctx, ACTION_KICK)
        }

        /** Cancels only the video downloading right now; the queue carries on. */
        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL))
        }

        // ---- queue (lives here so held jobs survive while the service is stopped) ----
        private val lock = Any()
        internal val waiting = ArrayList<Task>()
        @Volatile internal var running: Task? = null
        @Volatile internal var stop: Stop? = null
        private val _queue = MutableStateFlow<List<QView>>(emptyList())
        val queue: StateFlow<List<QView>> = _queue

        internal fun publish() {
            val list = ArrayList<QView>()
            running?.let { list += QView(it.id, it.title, it.status.ifEmpty { "Starting…" }, it.progress, false, true) }
            synchronized(lock) {
                var n = 0
                for (t in waiting) {
                    val st = if (t.held) "On hold" + (if (t.progress > 0) "  •  ${t.progress.toInt()}% done" else "")
                             else if (it_offline(t)) "Waiting for internet  •  #${++n} in line"
                             else "Waiting  •  #${++n} in line"
                    list += QView(t.id, t.title, st, t.progress, t.held, false)
                }
            }
            _queue.value = list
        }

        private fun it_offline(t: Task) = t.status.startsWith("Waiting for internet")

        internal fun waitingCount() = synchronized(lock) { waiting.count { !it.held } }

        @Volatile private var appCtx: Context? = null

        /** Writes the queue (running job first) to the phone. */
        internal fun persist() {
            val ctx = appCtx ?: return
            val list = synchronized(lock) { listOfNotNull(running) + waiting }
            QueueStore.save(ctx, list)
        }

        /** Called at app start: bring back the queue saved last time. */
        fun loadSaved(ctx: Context) {
            appCtx = ctx.applicationContext
            synchronized(lock) {
                if (waiting.isEmpty() && running == null) waiting.addAll(QueueStore.load(ctx))
            }
            publish()
        }

        fun hold(id: Long) {
            if (running?.id == id) { stop = Stop.HOLD; killProcess(); return }
            synchronized(lock) { waiting.find { it.id == id }?.held = true }
            publish(); persist()
        }

        fun resume(ctx: Context, id: Long) {
            synchronized(lock) { waiting.find { it.id == id }?.held = false }
            publish(); persist()
            instance?.let { svc -> main.post { svc.kick() }; return }
            launch(ctx, ACTION_KICK)
        }

        fun remove(ctx: Context, id: Long) {
            if (running?.id == id) { stop = Stop.CANCEL; killProcess(); return }
            synchronized(lock) { waiting.removeAll { it.id == id } }
            File(ctx.cacheDir, "dl/$id").deleteRecursively()
            publish(); persist()
        }

        /** delta -1 = up, +1 = down */
        fun move(id: Long, delta: Int) {
            synchronized(lock) {
                val i = waiting.indexOfFirst { it.id == id }
                val j = i + delta
                if (i < 0 || j !in waiting.indices) return
                java.util.Collections.swap(waiting, i, j)
            }
            publish(); persist()
        }

        fun moveTo(from: Int, to: Int) {
            synchronized(lock) {
                if (from !in waiting.indices || to !in waiting.indices) return
                waiting.add(to, waiting.removeAt(from))
            }
            publish(); persist()
        }

        fun clearAll(ctx: Context) {
            synchronized(lock) { waiting.clear() }
            File(ctx.cacheDir, "dl").deleteRecursively()
            if (running != null) { stop = Stop.CANCEL; killProcess() }
            publish(); persist()
        }

        private fun killProcess() {
            try { YoutubeDL.getInstance().destroyProcessById(PROCESS_ID) } catch (_: Exception) {}
        }

        fun clearMessage() {
            if (_state.value.phase != Phase.BUSY) _state.value = DlState()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var worker: Job? = null
    private val cancelled get() = stop != null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L
    private lateinit var nm: NotificationManager
    @Volatile private var curId = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Downloading", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Download complete", NotificationManager.IMPORTANCE_DEFAULT))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vd:download").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every start via startForegroundService must call startForeground quickly, or Android kills the app.
        if (intent?.action != ACTION_CANCEL) {
            try { goForeground(progressNotif(if (intent?.action == ACTION_WARM) "Checking link…" else "Starting…", -1f)) }
            catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        }
        when (intent?.action) {
            ACTION_WARM -> {
                // Stay alive briefly while the app checks the link; stop if nothing arrives.
                main.postDelayed({ if (worker?.isActive != true && waitingCount() == 0) shutdown() }, 90_000)
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> { running?.let { remove(this, it.id) }; return START_NOT_STICKY }
            ACTION_KICK -> kick()
            null -> kick()
            ACTION_START -> {
                val url = intent.getStringExtra("url")
                if (url == null) kick()
                else enqueue(Task(url, runCatching { Mode.valueOf(intent.getStringExtra("mode") ?: "HD") }.getOrDefault(Mode.HD),
                    items = intent.getStringExtra("items"), count = intent.getIntExtra("count", 1)))
            }
            else -> kick()
        }
        return START_STICKY
    }

    fun kick() {
        if (worker?.isActive == true) return
        if (waitingCount() > 0) worker = scope.launch { runQueue() } else shutdown()
    }

    private fun shutdown() {
        if (worker?.isActive == true) return
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    fun enqueue(t: Task) {
        synchronized(lock) { waiting.add(t) }
        publish(); persist()
        if (worker?.isActive == true) {
            _state.value = _state.value.copy(queued = waitingCount())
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
                if (waitingCount() == 0) break
                if (!Net.isOnline(this)) waitForInternet()
                val next = synchronized(lock) {
                    waiting.firstOrNull { !it.held }?.also { waiting.remove(it) }
                } ?: break
                stop = null; netRetry = false
                next.status = ""
                synchronized(lock) { waiting.forEach { if (it.status.startsWith("Waiting for internet")) it.status = "" } }
                running = next; curId = next.id; publish(); persist()
                try {
                    if (next.images != null) runImages(next) else runOne(next.url, next.mode, next.items, next.count)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) {
                    CrashLog.save(this, e, "download job")
                    _state.value = DlState(Phase.FAILED, "Something went wrong with this download:\n" +
                        (e.message ?: e.javaClass.simpleName).take(200), lastUrl = next.url, lastMode = next.mode)
                }
                running = null
                when (stop) {
                    Stop.HOLD -> {        // put it back at the front, paused; partial file is kept
                        next.held = true; next.status = ""
                        synchronized(lock) { waiting.add(0, next) }
                        _state.value = DlState(Phase.CANCELLED, "Download on hold — resume it from the queue.")
                    }
                    Stop.CANCEL -> File(cacheDir, "dl/${next.id}").deleteRecursively()
                    null -> if (netRetry && next.retries < 50) {
                        // Internet dropped: keep it at the front and continue when back online
                        next.retries++
                        next.status = "Waiting for internet…"
                        synchronized(lock) { waiting.add(0, next) }
                        _state.value = DlState(Phase.BUSY, "No internet — downloads will continue when you're back online.",
                            -1f, queued = waitingCount())
                        if (Net.isOnline(this)) kotlinx.coroutines.delay(10_000)   // server hiccup: short pause
                    } else File(cacheDir, "dl/${next.id}").deleteRecursively()
                }
                stop = null; netRetry = false
                publish(); persist()
            }
        } finally {
            wakeLock?.let { if (it.isHeld) it.release() }
            // A job may have been added in the last moment — keep going instead of stopping
            main.post { worker = null; kick() }
        }
    }

    @Volatile private var netRetry = false

    private suspend fun waitForInternet() {
        val text = "Waiting for internet…  ${waitingCount()} in queue"
        _state.value = DlState(Phase.BUSY, "No internet — downloads will continue when you're back online.", -1f, queued = waitingCount())
        synchronized(lock) { waiting.forEach { if (!it.held) it.status = "Waiting for internet…" } }
        publish()
        try { nm.notify(NOTIF_ID, progressNotif(text, -1f)) } catch (_: Exception) {}
        Net.awaitOnline(this)
    }

    private suspend fun runOne(url: String, mode: Mode, items: String? = null, count: Int = 1) {
        val site = Site.fromUrl(url)          // null = any other website
        val label = site?.label ?: Errors.hostLabel(url)
        fun busy(text: String, p: Float = -1f) {
            _state.value = DlState(Phase.BUSY, text, p, site, null, url, mode, queued = waitingCount())
            running?.let { it.status = text; if (p >= 0) it.progress = p }
            val now = System.currentTimeMillis()
            if (now - lastNotify > 700 || p < 0) {
                lastNotify = now
                publish()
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
        var result = runCatching { download(url, mode, items, onItem = { cur = it }) { p, eta ->
            val which = if (count > 1) "Video $cur of $count  •  " else ""
            if (p >= 0) busy("${which}Downloading… ${p.toInt()}%" +
                (if (eta > 0) "  •  ${eta}s left" else ""), p)
        } }

        // Site blocked the downloader? Try other ways before giving up.
        val firstError = result.exceptionOrNull()
        var fallbackNote = ""
        if (firstError != null && !cancelled && items == null && Net.isOnline(this) && !Errors.isNetwork(firstError) &&
            (Errors.isBlocked(firstError) || Errors.isLoginError(firstError) || Errors.hiddenOnX(firstError))) {
            val prog: (Float) -> Unit = { p -> busy("Downloading… ${p.toInt()}%", p) }

            // 1) Hidden browser (desktop mode for TikTok) → catch the real video file
            busy("$label blocked the downloader — trying through the browser…")
            val firstDesktop = site == Site.TIKTOK
            var found = runCatching { Sniffer.find(this, url, desktop = firstDesktop) }.getOrNull()
            if (found == null && !cancelled) {
                busy("Trying $label again in desktop-browser mode…")
                found = runCatching { Sniffer.find(this, url, desktop = !firstDesktop) }.getOrNull()
            }
            if (found == null) fallbackNote += "browser: no video found on page"
            else if (!cancelled) {
                busy("Found the $label video — downloading…")
                val r = runCatching {
                    if (found.mediaUrl.contains(".m3u8")) download(found.mediaUrl, mode, null, onItem = {}, found = found) { p, _ -> prog(p) }
                    else fetchDirect(found, prog)
                }
                if (r.isSuccess) result = r
                else fallbackNote += "browser: video found but server refused (" +
                    (r.exceptionOrNull()?.message ?: "error").take(60) + ")"
            }

            // 2) TikTok only: public no-watermark service as a last resort
            if (result.isFailure && !cancelled && site == Site.TIKTOK) {
                busy("Trying another TikTok source…")
                val r = runCatching {
                    val f = tikwm(url) ?: throw java.io.IOException("not available there")
                    fetchDirect(f, prog)
                }
                if (r.isSuccess) result = r
                else fallbackNote += "; backup source: " + (r.exceptionOrNull()?.message ?: "failed").take(60)
            }
        }

        if (cancelled) {
            _state.value = DlState(Phase.CANCELLED,
                if (stop == Stop.HOLD) "Download on hold — resume it from the queue." else "Download cancelled.",
                lastUrl = url, lastMode = mode)
            return
        }
        result.onSuccess { (uri, names) ->
            Cookies.saveAll()
            val mime = if (mode == Mode.AUDIO) "audio/mpeg" else "video/mp4"
            val where = if (mode == Mode.AUDIO) "Music/$FOLDER" else "Movies/$FOLDER"
            val title = if (names.size > 1) "✓ ${names.size} $label videos saved" else "✓ $label video saved"
            val detail = if (names.size > 1) names.take(5).joinToString("\n") + (if (names.size > 5) "\n…" else "") else names.first()
            _state.value = DlState(Phase.DONE, "$title\n$detail\n($where)",
                100f, site, null, url, mode, uri, mime, waitingCount())
            doneNotif(title, if (names.size > 1) "Tap to open" else names.first(), uri, image = names.size > 1)
        }.onFailure { t ->
            if (!Net.isOnline(this) || Errors.isNetwork(t)) { netRetry = true; return }
            val needsLogin = site != null &&
                (Errors.isLoginError(t) || (site == Site.X && Errors.hiddenOnX(t)))
            val note = if (fallbackNote.isNotEmpty()) "\n\nDetails: $fallbackNote" else ""
            finishFailed(url, mode, site, label, Errors.friendly(t, label, site != null) + note, if (needsLogin) site else null)
        }
    }

    private fun runImages(t: Task) {
        val imgs = t.images ?: return
        val label = Errors.hostLabel(t.referer)
        var ok = 0
        var lastUri: android.net.Uri? = null
        ok = t.nextImage
        imgs.forEachIndexed { i, img ->
            if (cancelled || netRetry || i < t.nextImage) return@forEachIndexed
            if (!Net.isOnline(this)) { netRetry = true; return@forEachIndexed }
            val text = "Saving images… ${i + 1} of ${imgs.size}"
            _state.value = DlState(Phase.BUSY, text, i * 100f / imgs.size, null, null, t.url, Mode.HD, queued = waitingCount())
            nm.notify(NOTIF_ID, progressNotif(text, i * 100f / imgs.size))
            running?.let { it.status = text; it.progress = i * 100f / imgs.size }; publish()
            try { lastUri = Images.downloadOne(this, img, t.referer, t.ua, i); ok++ }
            catch (_: Exception) { if (!Net.isOnline(this)) { netRetry = true; return@forEachIndexed } }
            if (!cancelled) { t.nextImage = i + 1; if (i % 5 == 0) persist() }
        }
        if (cancelled) {
            _state.value = DlState(Phase.CANCELLED, "Cancelled — $ok image(s) saved.")
            return
        }
        if (netRetry) return     // continues from the next image when back online
        val failed = imgs.size - ok
        val msg = "✓ $ok image(s) saved from $label" +
            (if (failed > 0) "\n$failed could not be downloaded" else "") +
            "\n(Pictures/$FOLDER)"
        _state.value = DlState(if (ok > 0) Phase.DONE else Phase.FAILED,
            if (ok > 0) msg else "Couldn't download these images. The site may block downloads.",
            100f, null, null, t.url, Mode.HD, lastUri, "image/*", waitingCount())
        if (ok > 0) lastUri?.let { doneNotif("✓ $ok image(s) saved", label, it, image = true) }
    }

    private fun finishFailed(url: String, mode: Mode, site: Site?, label: String, msg: String, loginSite: Site?) {
        _state.value = DlState(Phase.FAILED, msg, -1f, site, loginSite, url, mode, queued = waitingCount())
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


    override fun onDestroy() {
        instance = null
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---- notifications ----
    private fun progressNotif(text: String, p: Float): android.app.Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, QueueActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val q = waitingCount()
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
                         found: Found? = null,
                         onProgress: (Float, Long) -> Unit): Pair<Uri, List<String>> {
        // One folder per job, kept while on hold so the download continues where it stopped
        val tmp = File(cacheDir, "dl/$curId").apply { mkdirs() }
        val req = YoutubeDLRequest(url).apply {
            addOption("-o", "${tmp.absolutePath}/%(title).60B [%(id)s]_%(autonumber)s.%(ext)s")
            addOption("--no-mtime")
            if (found != null) {      // browser fallback: fetch the caught file like the browser did
                addOption("--add-header", "Referer:${found.pageUrl}")
                addOption("--add-header", "User-Agent:${found.userAgent}")
                android.webkit.CookieManager.getInstance().getCookie(found.mediaUrl)
                    ?.let { addOption("--add-header", "Cookie:$it") }
                found.title?.let { t ->
                    val safe = t.replace(Regex("""[\\/:*?"<>|%\n\r]"""), " ").trim().take(60).ifEmpty { "video" }
                    addOption("-o", "${tmp.absolutePath}/$safe [${curId % 100000}]_%(autonumber)s.%(ext)s")
                }
            }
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

    /** Downloads a caught video file the way the browser would (same cookies, agent, referer). */
    private fun fetchDirect(found: Found, onProgress: (Float) -> Unit): Pair<Uri, List<String>> {
        val tmp = File(cacheDir, "dl/$curId").apply { mkdirs() }
        val conn = (java.net.URL(found.mediaUrl).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 20000; readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", found.userAgent)
            setRequestProperty("Referer", found.pageUrl)
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Range", "bytes=0-")
            android.webkit.CookieManager.getInstance().getCookie(found.mediaUrl)?.let { setRequestProperty("Cookie", it) }
        }
        val code = conn.responseCode
        if (code !in 200..299) { conn.disconnect(); throw java.io.IOException("HTTP $code") }
        val ct = conn.contentType ?: ""
        if (ct.startsWith("text") || ct.contains("json")) { conn.disconnect(); throw java.io.IOException("got a page, not a video") }
        val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        val base = (found.title ?: "video").replace(Regex("""[\\/:*?"<>|%\n\r#]"""), " ").trim().take(60).ifEmpty { "video" }
        val name = "$base [${curId % 100000}].mp4"
        val f = File(tmp, name)
        conn.inputStream.use { ins -> f.outputStream().use { os ->
            val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
            while (true) {
                if (cancelled) throw InterruptedException("cancelled")
                val n = ins.read(buf); if (n < 0) break
                os.write(buf, 0, n); done += n
                if (total > 0 && done - last > 256 * 1024) { last = done; onProgress(done * 100f / total) }
            }
        } }
        conn.disconnect()
        if (f.length() < 50_000) { f.delete(); throw java.io.IOException("file too small — not a video") }
        val uri = saveToMediaStore(f, false)
        tmp.deleteRecursively()
        return uri to listOf(name)
    }

    /** TikTok backup: tikwm.com returns the no-watermark video address for a public TikTok link. */
    private fun tikwm(url: String): Found? {
        val api = "https://www.tikwm.com/api/?hd=1&url=" + java.net.URLEncoder.encode(url, "UTF-8")
        val c = (java.net.URL(api).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15000; readTimeout = 20000
            setRequestProperty("User-Agent", Sniffer.DESKTOP_UA)
        }
        val body = c.inputStream.bufferedReader().use { it.readText() }
        val j = org.json.JSONObject(body)
        if (j.optInt("code", -1) != 0) return null
        val d = j.optJSONObject("data") ?: return null
        var p = d.optString("hdplay").ifEmpty { d.optString("play") }
        if (p.isEmpty()) return null
        if (p.startsWith("/")) p = "https://www.tikwm.com$p"
        return Found(p, "https://www.tikwm.com/", Sniffer.DESKTOP_UA, d.optString("title").ifEmpty { null })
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
    /** Connection problems (no internet, dropped Wi-Fi, timeouts) — retry later instead of failing. */
    fun isNetwork(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return listOf("unable to resolve host", "failed to resolve", "name resolution", "no address associated",
            "network is unreachable", "connection reset", "connection refused", "connection aborted",
            "timed out", "timeout", "errno 7", "errno 101", "errno 104", "errno 110", "errno 111",
            "eof occurred", "connectionerror", "remote end closed", "incompleteread", "software caused connection abort",
            "unknownhost").any { it in m } || t is java.net.UnknownHostException || t is java.net.SocketTimeoutException ||
            t is java.net.ConnectException || t is java.net.SocketException
    }

    /** The site refused the downloader itself (not a login problem). */
    fun isBlocked(t: Throwable): Boolean {
        val m = (t.message ?: "").lowercase()
        return listOf("403", "forbidden", "unable to download webpage", "unable to extract",
            "unsupported url", "429", "too many requests", "blocked", "captcha",
            "no video formats", "unable to download json", "http error").any { it in m }
    }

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
            (platform == "Facebook" || platform == "Instagram") && isBlocked(t) ->
                "$platform blocked this download, and the browser method couldn't get it either. If the post is private, log in with the button below; otherwise try again in a few minutes."
            platform == "TikTok" && isBlocked(t) ->
                "TikTok blocked this download right now, and the browser method couldn't get it either. Try again in a few minutes, or make sure the video is public (not friends-only or deleted)."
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
