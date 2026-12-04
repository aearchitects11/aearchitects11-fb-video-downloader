package com.vdownloader.app

import android.Manifest
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vdownloader.app.databinding.ActivityDownloadsBinding
import com.vdownloader.app.databinding.ItemDownloadBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Item(
    val uri: Uri, val name: String, val mime: String,
    val size: Long, val durationMs: Long, val addedSec: Long, val audio: Boolean,
    val image: Boolean = false,
)

class DownloadsActivity : AppCompatActivity() {

    private lateinit var b: ActivityDownloadsBinding
    private val adapter = Adapter()
    private val thumbs = LruCache<Uri, Bitmap>(60)
    private var pendingDelete: Item? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { load() }

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { if (it.resultCode == RESULT_OK) removeFromList(pendingDelete) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityDownloadsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter

        val perms = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_IMAGES)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) load() else permLauncher.launch(missing.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        if (adapter.itemCount > 0) load()
    }

    private fun load() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { query(false) + query(true) + queryImages() }
                .sortedByDescending { it.addedSec }
            adapter.items = items.toMutableList()
            adapter.notifyDataSetChanged()
            updateCount()
        }
    }

    private fun updateCount() {
        val n = adapter.items.size
        b.empty.visibility = if (n == 0) android.view.View.VISIBLE else android.view.View.GONE
        val total = adapter.items.sumOf { it.size }
        b.count.text = if (n == 0) "" else "$n files  •  ${Formatter.formatShortFileSize(this, total)}"
    }

    private fun queryImages(): List<Item> {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED)
        val out = ArrayList<Item>()
        contentResolver.query(collection, proj, "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("Pictures/${MainActivity.FOLDER}%"), null)?.use { c ->
            while (c.moveToNext()) out += Item(ContentUris.withAppendedId(collection, c.getLong(0)),
                c.getString(1) ?: "image", c.getString(2) ?: "image/jpeg", c.getLong(3), 0, c.getLong(4),
                audio = false, image = true)
        }
        return out
    }

    private fun query(audio: Boolean): List<Item> {
        val collection = if (audio)
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val proj = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DATE_ADDED,
        )
        val folder = if (audio) "Music/${MainActivity.FOLDER}%" else "Movies/${MainActivity.FOLDER}%"
        val out = ArrayList<Item>()
        contentResolver.query(collection, proj,
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf(folder), null
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += Item(
                    uri = ContentUris.withAppendedId(collection, id),
                    name = prettyName(c.getString(1) ?: ""),
                    mime = c.getString(2) ?: if (audio) "audio/mpeg" else "video/mp4",
                    size = c.getLong(3), durationMs = c.getLong(4),
                    addedSec = c.getLong(5), audio = audio,
                )
            }
        }
        return out
    }

    /** "My_video_title_[123456].mp4" → "My video title" */
    private fun prettyName(file: String) = file.substringBeforeLast('.')
        .replace(Regex("""\s*\[[^\]]*]$"""), "").replace('_', ' ').trim().ifEmpty { file }

    private fun fmtDuration(ms: Long): String {
        if (ms <= 0) return ""
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    private fun play(item: Item) {
        if (item.image) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: Exception) { Toast.makeText(this, "No image viewer found", Toast.LENGTH_SHORT).show() }
        } else startActivity(Intent(this, PlayerActivity::class.java).setData(item.uri))
    }

    private fun share(item: Item) {
        val send = Intent(Intent.ACTION_SEND).setType(item.mime)
            .putExtra(Intent.EXTRA_STREAM, item.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Share"))
    }

    private fun confirmDelete(item: Item) {
        AlertDialog.Builder(this)
            .setTitle("Delete this file?")
            .setMessage("\"${item.name}\" will be permanently deleted from your phone.")
            .setPositiveButton("Delete") { _, _ -> delete(item) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun delete(item: Item) {
        try {
            contentResolver.delete(item.uri, null, null)
            removeFromList(item)
        } catch (e: SecurityException) {
            // File from before a reinstall: Android asks the user to confirm
            if (Build.VERSION.SDK_INT >= 30) {
                pendingDelete = item
                val pi = MediaStore.createDeleteRequest(contentResolver, listOf(item.uri))
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } else {
                Toast.makeText(this, "Delete it from your Gallery app.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun removeFromList(item: Item?) {
        item ?: return
        val i = adapter.items.indexOfFirst { it.uri == item.uri }
        if (i >= 0) { adapter.items.removeAt(i); adapter.notifyItemRemoved(i) }
        updateCount()
    }

    inner class Holder(val v: ItemDownloadBinding) : RecyclerView.ViewHolder(v.root)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        var items = mutableListOf<Item>()
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int) =
            Holder(ItemDownloadBinding.inflate(LayoutInflater.from(p.context), p, false))

        override fun onBindViewHolder(h: Holder, pos: Int) {
            val it = items[pos]
            h.v.title.text = it.name
            val ago = DateUtils.getRelativeTimeSpanString(it.addedSec * 1000)
            h.v.meta.text = (if (it.audio) "MP3  •  " else if (it.image) "Image  •  " else "") +
                "${Formatter.formatShortFileSize(this@DownloadsActivity, it.size)}  •  $ago"
            h.v.duration.text = fmtDuration(it.durationMs)
            h.v.duration.visibility = if (it.durationMs > 0) android.view.View.VISIBLE else android.view.View.GONE

            h.v.thumb.tag = it.uri
            h.v.thumb.setImageBitmap(thumbs.get(it.uri))
            if (thumbs.get(it.uri) == null) lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { contentResolver.loadThumbnail(it.uri, Size(320, 180), null) }.getOrNull()
                }
                if (bmp != null) {
                    thumbs.put(it.uri, bmp)
                    if (h.v.thumb.tag == it.uri) h.v.thumb.setImageBitmap(bmp)
                }
            }

            h.v.root.setOnClickListener { _ -> play(it) }
            h.v.more.setOnClickListener { anchor ->
                PopupMenu(this@DownloadsActivity, anchor).apply {
                    menu.add(if (it.image) "Open" else "Play"); menu.add("Share"); menu.add("Delete")
                    setOnMenuItemClickListener { m ->
                        when (m.title) { "Play", "Open" -> play(it); "Share" -> share(it); else -> confirmDelete(it) }
                        true
                    }
                }.show()
            }
        }
    }
}
