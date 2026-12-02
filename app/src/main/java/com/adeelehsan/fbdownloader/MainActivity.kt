package com.adeelehsan.fbdownloader

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.adeelehsan.fbdownloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var job: Job? = null
    private var cancelled = false
    private val processId = "fbdl"
    private var savedUri: Uri? = null
    private var savedMime = "video/mp4"

    private val urlRegex = Regex("""https?://[^\s"'<>]+""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnPaste.setOnClickListener { pasteFromClipboard() }
        b.btnDownload.setOnClickListener { startDownload() }
        b.btnCancel.setOnClickListener { cancelDownload() }
        b.btnOpen.setOnClickListener { openSaved() }
        b.btnShare.setOnClickListener { shareSaved() }

        setIdle()
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Link shared from Facebook / Instagram / TikTok / X → fill and start automatically. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = urlRegex.find(text)?.value ?: return
        b.inputUrl.setText(url)
        if (job?.isActive != true) startDownload()
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = urlRegex.find(text)?.value
        if (url != null) b.inputUrl.setText(url)
        else showStatus("Clipboard mein koi link nahi mila.", error = true)
    }

    private fun platformOf(url: String): String? {
        val u = url.lowercase()
        return when {
            Regex("""(facebook\.com|fb\.watch|fb\.com|fb\.me)""").containsMatchIn(u) -> "Facebook"
            Regex("""(instagram\.com|instagr\.am)""").containsMatchIn(u) -> "Instagram"
            Regex("""tiktok\.com""").containsMatchIn(u) -> "TikTok"
            Regex("""(^|[/.])(x\.com|twitter\.com|t\.co)/""").containsMatchIn(u) -> "X"
            else -> null
        }
    }

    private fun startDownload() {
        val url = urlRegex.find(b.inputUrl.text.toString().trim())?.value
        if (url == null) { showStatus("Pehle video ka link paste karein.", error = true); return }
        val platform = platformOf(url)
        if (platform == null) { showStatus("Sirf Facebook, Instagram, TikTok aur X links chalte hain.", error = true); return }

        val mode = when (b.qualityGroup.checkedButtonId) {
            R.id.optSd -> Mode.SD
            R.id.optAudio -> Mode.AUDIO
            else -> Mode.HD
        }

        cancelled = false
        savedUri = null
        setBusy()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        job = lifecycleScope.launch {
            showStatus("Engine tayyar ho raha hai…")
            val initError = App.engineReady.await()
            if (initError != null) { fail("Engine start nahi hua: $initError"); return@launch }

            showStatus("$platform video dhoond rahe hain…")
            val result = withContext(Dispatchers.IO) { runCatching { download(url, mode) } }

            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (cancelled) { setIdle(); showStatus("Download cancel ho gaya."); return@launch }

            result.onSuccess { (uri, name) ->
                savedUri = uri
                savedMime = if (mode == Mode.AUDIO) "audio/mpeg" else "video/mp4"
                setDone()
                val where = if (mode == Mode.AUDIO) "Music/$FOLDER" else "Movies/$FOLDER"
                showStatus("✓ $platform video save ho gaya\n$name\n($where)")
            }.onFailure { fail(friendlyError(it, platform)) }
        }
    }

    private enum class Mode { HD, SD, AUDIO }

    companion object { const val FOLDER = "AE Downloads" }

    /** Runs yt-dlp into a temp folder, then moves the file into the phone's gallery. */
    private fun download(url: String, mode: Mode): Pair<Uri, String> {
        val tmp = File(cacheDir, "dl").apply { deleteRecursively(); mkdirs() }

        val req = YoutubeDLRequest(url).apply {
            addOption("-o", "${tmp.absolutePath}/%(title).70B [%(id)s].%(ext)s")
            addOption("--no-mtime")
            addOption("--no-playlist")
            addOption("--restrict-filenames")
            when (mode) {
                Mode.HD -> {
                    addOption("-f", "bv*+ba/b")
                    addOption("--merge-output-format", "mp4")
                }
                Mode.SD -> {
                    addOption("-f", "b[height<=480]/bv*[height<=480]+ba/sd/b")
                    addOption("--merge-output-format", "mp4")
                }
                Mode.AUDIO -> {
                    addOption("-f", "ba/b")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                }
            }
        }

        YoutubeDL.getInstance().execute(req, processId) { progress, eta, _ ->
            runOnUiThread { onProgress(progress, eta) }
        }

        val out = tmp.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in setOf("mp4", "mkv", "webm", "mp3", "m4a") }
            ?.maxByOrNull { it.length() }
            ?: throw IllegalStateException("File nahi bani")

        runOnUiThread { showStatus("Gallery mein save kar rahe hain…") }
        val uri = saveToMediaStore(out, mode == Mode.AUDIO)
        tmp.deleteRecursively()
        return uri to out.name
    }

    private fun saveToMediaStore(file: File, audio: Boolean): Uri {
        val ext = file.extension.lowercase()
        val mime = when (ext) {
            "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"
            "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
        val collection = if (audio)
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val folder = (if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES) + "/$FOLDER"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IllegalStateException("Gallery mein jagah nahi bani")
        contentResolver.openOutputStream(uri)!!.use { os -> file.inputStream().use { it.copyTo(os) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        return uri
    }

    private fun cancelDownload() {
        cancelled = true
        try { YoutubeDL.getInstance().destroyProcessById(processId) } catch (_: Exception) {}
        job?.cancel()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setIdle()
        showStatus("Download cancel ho gaya.")
    }

    private fun onProgress(progress: Float, eta: Long) {
        if (progress < 0f) return
        b.progress.isIndeterminate = false
        b.progress.setProgressCompat(progress.toInt().coerceIn(0, 100), true)
        val etaText = if (eta > 0) "  •  ${eta}s baqi" else ""
        showStatus("Download ho raha hai… ${progress.toInt()}%$etaText")
    }

    private fun friendlyError(t: Throwable, platform: String): String {
        val msg = (t.message ?: "").lowercase()
        return when {
            platform == "Instagram" && ("login" in msg || "rate-limit" in msg || "not available" in msg || "cookies" in msg) ->
                "Instagram ne login maanga. Yeh post private hai, ya Instagram ne thori dair ke liye rok diya hai — kuch minute baad dobara try karein."
            "login" in msg || "private" in msg || "cookies" in msg || "cannot parse data" in msg ->
                "Yeh video private hai ya login maangti hai. Sirf public videos download hoti hain."
            "no video" in msg && (platform == "Instagram" || platform == "X") ->
                "Is post mein video nahi hai (sirf photo ya text)."
            "unable to resolve host" in msg || "network" in msg || "timed out" in msg ->
                "Internet connection check karein."
            "unsupported url" in msg -> "Yeh link support nahi hota. Video ka direct link share karein."
            "no video formats" in msg || "requested format" in msg ->
                "Is video ka yeh quality nahi mili. Doosra option try karein."
            else -> "Download fail hua.\n" + (t.message ?: "").lines().lastOrNull { it.isNotBlank() }.orEmpty().take(200)
        }
    }

    private fun fail(message: String) {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setIdle()
        showStatus(message, error = true)
    }

    private fun openSaved() {
        val uri = savedUri ?: return
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, savedMime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun shareSaved() {
        val uri = savedUri ?: return
        val send = Intent(Intent.ACTION_SEND).setType(savedMime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share"))
    }

    // ---- UI states ----
    private fun showStatus(text: String, error: Boolean = false) {
        b.status.text = text
        b.status.setTextColor(getColor(if (error) R.color.error else R.color.text_secondary))
    }

    private fun setIdle() {
        b.progress.visibility = View.GONE
        b.btnDownload.visibility = View.VISIBLE
        b.btnDownload.isEnabled = true
        b.btnCancel.visibility = View.GONE
        b.inputUrl.isEnabled = true
        b.qualityGroup.isEnabled = true
        if (savedUri == null) b.doneRow.visibility = View.GONE
    }

    private fun setBusy() {
        b.doneRow.visibility = View.GONE
        b.progress.visibility = View.VISIBLE
        b.progress.isIndeterminate = true
        b.btnDownload.visibility = View.GONE
        b.btnCancel.visibility = View.VISIBLE
        b.inputUrl.isEnabled = false
        b.qualityGroup.isEnabled = false
    }

    private fun setDone() {
        setIdle()
        b.doneRow.visibility = View.VISIBLE
        b.inputUrl.setText("")
    }
}
