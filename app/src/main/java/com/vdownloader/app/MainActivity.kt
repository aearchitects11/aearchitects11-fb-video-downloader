package com.vdownloader.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vdownloader.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object { const val FOLDER = DownloadService.FOLDER }

    private lateinit var b: ActivityMainBinding
    private val urlRegex = Regex("""https?://[^\s"'<>]+""")
    private var current = DlState()

    /** After logging in from the error screen, retry the same link automatically. */
    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val url = current.lastUrl
        if (res.resultCode == RESULT_OK && current.loginSite != null && url != null) {
            DownloadService.start(this, url, current.lastMode)
        }
    }

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnPaste.setOnClickListener { pasteFromClipboard() }
        b.btnAccounts.setOnClickListener { showAccounts() }
        b.btnMyDownloads.setOnClickListener { startActivity(Intent(this, DownloadsActivity::class.java)) }
        b.btnLoginFix.setOnClickListener { current.loginSite?.let { openLogin(it) } }
        b.btnDownload.setOnClickListener { startDownload() }
        b.btnCancel.setOnClickListener { DownloadService.cancel(this) }
        b.btnImages.setOnClickListener { grabImages() }
        b.btnQueue.setOnClickListener { startActivity(Intent(this, QueueActivity::class.java)) }
        b.btnOpen.setOnClickListener { current.savedUri?.let { open(it) } }
        b.btnShare.setOnClickListener { shareSaved() }

        // Progress notification needs this on Android 13+
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        showCrashReportIfAny()
        DownloadService.resumePending(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { DownloadService.queue.collect { q ->
                    val held = q.count { it.held }
                    b.btnQueue.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                    b.btnQueue.text = "Download queue (${q.size})" + if (held > 0) "  •  $held on hold" else ""
                } }
                DownloadService.state.collect { render(it) }
            }
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Link shared from Facebook / Instagram / TikTok / X → start automatically (queued if busy). */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = urlRegex.find(text)?.value ?: return
        intent.action = null
        b.inputUrl.setText(url)
        startDownload()
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = urlRegex.find(text)?.value
        if (url != null) b.inputUrl.setText(url)
        else showStatus("No link found in clipboard.", error = true)
    }

    private fun startDownload() {
        val url = urlRegex.find(b.inputUrl.text.toString().trim())?.value
        if (url == null) { showStatus("Paste a video link first.", error = true); return }
        val mode = when (b.qualityGroup.checkedButtonId) {
            R.id.optSd -> Mode.SD
            R.id.optAudio -> Mode.AUDIO
            else -> Mode.HD
        }
        val wasBusy = current.phase == Phase.BUSY
        b.btnDownload.isEnabled = false
        if (!wasBusy) { b.progress.visibility = View.VISIBLE; b.progress.isIndeterminate = true }
        showStatus("Checking link…")
        DownloadService.warmUp(this)   // start the service now, while the app is on screen
        lifecycleScope.launch {
            // Find out if the link holds several videos (multi-video post, carousel, playlist)
            val entries = withContext(Dispatchers.IO) {
                if (App.engineReady.await() != null) emptyList()
                else runCatching { VideoProbe.list(url, cacheDir) }.getOrDefault(emptyList())
            }
            b.btnDownload.isEnabled = true
            if (entries.size > 1) {
                VideoPick.url = url; VideoPick.mode = mode; VideoPick.entries = entries
                render(current)
                startActivity(Intent(this@MainActivity, VideoPickActivity::class.java))
            } else {
                DownloadService.start(this@MainActivity, url, mode)
                if (wasBusy) showStatus("Added to queue — it will download after the current one.")
            }
            b.inputUrl.setText("")
        }
    }

    /** If the app crashed last time, show what happened with a Share button. */
    private fun showCrashReportIfAny() {
        val report = CrashLog.read(this) ?: return
        AlertDialog.Builder(this)
            .setTitle("The app closed unexpectedly last time")
            .setMessage("Share this report so the problem can be fixed.\n\n" + report.lines().take(14).joinToString("\n"))
            .setPositiveButton("Share report") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Video Downloader crash report")
                    .putExtra(Intent.EXTRA_TEXT, report), "Share report"))
                CrashLog.clear(this)
            }
            .setNegativeButton("Dismiss") { _, _ -> CrashLog.clear(this) }
            .setCancelable(false)
            .show()
    }

    private fun grabImages() {
        val url = urlRegex.find(b.inputUrl.text.toString().trim())?.value
            ?: current.lastUrl?.takeIf { current.phase == Phase.FAILED }
        if (url == null) { showStatus("Paste a link first.", error = true); return }
        startActivity(Intent(this, ImageGrabActivity::class.java).putExtra("url", url))
    }

    private fun render(s: DlState) {
        current = s
        val busy = s.phase == Phase.BUSY
        b.progress.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            if (s.progress < 0) b.progress.isIndeterminate = true
            else { b.progress.isIndeterminate = false; b.progress.setProgressCompat(s.progress.toInt().coerceIn(0, 100), true) }
        }
        // While busy you can still paste another link to queue it
        b.btnDownload.text = if (busy) "Add to queue" else "Download"
        b.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        b.doneRow.visibility = if (s.phase == Phase.DONE && s.savedUri != null) View.VISIBLE else View.GONE
        val queueText = if (s.queued > 0) "\n(+${s.queued} in queue)" else ""
        showStatus(s.text + queueText, error = s.phase == Phase.FAILED)
        if (s.loginSite != null && s.phase == Phase.FAILED) {
            b.btnLoginFix.text = if (Cookies.isLoggedIn(s.loginSite))
                "Log in to ${s.loginSite.label} again" else "Log in to ${s.loginSite.label}"
            b.btnLoginFix.visibility = View.VISIBLE
        } else b.btnLoginFix.visibility = View.GONE
    }

    private fun openLogin(site: Site) {
        loginLauncher.launch(Intent(this, LoginActivity::class.java)
            .putExtra(LoginActivity.EXTRA_SITE, site.name))
    }

    private fun showAccounts() {
        val sites = Site.values()
        val labels = sites.map { s ->
            s.label + if (Cookies.isLoggedIn(s)) "   — logged in ✓" else "   — not logged in"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Accounts")
            .setItems(labels) { _, i ->
                val site = sites[i]
                if (Cookies.isLoggedIn(site)) {
                    AlertDialog.Builder(this)
                        .setTitle(site.label)
                        .setMessage("You are logged in. Log out?")
                        .setPositiveButton("Logout") { _, _ -> Cookies.logout(site) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else openLogin(site)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun open(uri: android.net.Uri) {
        if (current.savedMime.startsWith("image")) startActivity(Intent(this, DownloadsActivity::class.java))
        else startActivity(Intent(this, PlayerActivity::class.java).setData(uri))
    }

    private fun shareSaved() {
        val uri = current.savedUri ?: return
        val send = Intent(Intent.ACTION_SEND).setType(current.savedMime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share"))
    }

    private fun showStatus(text: String, error: Boolean = false) {
        b.status.text = text
        b.status.setTextColor(getColor(if (error) R.color.error else R.color.text_secondary))
    }
}
