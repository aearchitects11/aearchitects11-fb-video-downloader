package com.vdownloader.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vdownloader.app.databinding.ActivityQueueBinding
import com.vdownloader.app.databinding.ItemQueueBinding
import kotlinx.coroutines.launch

/** Shows the running download + waiting/held ones: hold, resume, reorder, remove. */
class QueueActivity : AppCompatActivity() {

    private lateinit var b: ActivityQueueBinding
    private var rows: List<QView> = emptyList()
    private val adapter = Adapter()
    private var dragging = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityQueueBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.list.layoutManager = LinearLayoutManager(this)
        b.list.adapter = adapter
        touch.attachToRecyclerView(b.list)
        DownloadService.resumePending(this)

        b.btnClearAll.setOnClickListener {
            if (rows.isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Cancel all downloads?")
                .setMessage("The current download and everything waiting or on hold will be removed.")
                .setPositiveButton("Cancel all") { _, _ -> DownloadService.clearAll(this) }
                .setNegativeButton("Keep", null)
                .show()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.queue.collect {
                    if (dragging) return@collect
                    rows = it
                    adapter.notifyDataSetChanged()
                    b.empty.visibility = if (it.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private val runningCount get() = rows.count { it.running }

    /** Drag ≡ to reorder waiting/held items (the running one stays on top). */
    private val touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        private var from = -1
        private var to = -1
        override fun getMovementFlags(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
            if (rows.getOrNull(vh.bindingAdapterPosition)?.running == true) 0
            else super.getMovementFlags(rv, vh)
        override fun isLongPressDragEnabled() = false
        override fun onMove(rv: RecyclerView, a: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder): Boolean {
            val f = a.bindingAdapterPosition; val tt = t.bindingAdapterPosition
            if (rows.getOrNull(tt)?.running == true) return false
            if (from < 0) from = f
            to = tt
            rows = rows.toMutableList().also { it.add(tt, it.removeAt(f)) }
            adapter.notifyItemMoved(f, tt)
            return true
        }
        override fun onSwiped(vh: RecyclerView.ViewHolder, dir: Int) {}
        override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
            super.clearView(rv, vh)
            dragging = false
            if (from >= 0 && to >= 0 && from != to) {
                val rc = runningCount
                DownloadService.moveTo(from - rc, to - rc)
            }
            from = -1; to = -1
        }
    })

    inner class Holder(val v: ItemQueueBinding) : RecyclerView.ViewHolder(v.root)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int) =
            Holder(ItemQueueBinding.inflate(LayoutInflater.from(p.context), p, false))

        @Suppress("ClickableViewAccessibility")
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val q = rows[pos]
            h.v.title.text = q.title
            h.v.status.text = if (q.running) "▶  " + q.status else q.status
            h.v.status.setTextColor(getColor(when {
                q.running -> R.color.accent; q.held -> R.color.error; else -> R.color.text_secondary }))

            h.v.progress.visibility = if (q.running || q.progress > 0) View.VISIBLE else View.GONE
            if (q.running && q.progress < 0) h.v.progress.isIndeterminate = true
            else { h.v.progress.isIndeterminate = false; h.v.progress.setProgressCompat(q.progress.coerceAtLeast(0f).toInt(), false) }

            val firstWaiting = runningCount
            h.v.up.isEnabled = !q.running && pos > firstWaiting
            h.v.down.isEnabled = !q.running && pos < rows.size - 1
            h.v.handle.visibility = if (q.running) View.INVISIBLE else View.VISIBLE
            h.v.hold.text = if (q.held) "Resume" else "Hold"

            h.v.up.setOnClickListener { DownloadService.move(q.id, -1) }
            h.v.down.setOnClickListener { DownloadService.move(q.id, +1) }
            h.v.hold.setOnClickListener {
                if (q.held) DownloadService.resume(this@QueueActivity, q.id) else DownloadService.hold(q.id)
            }
            h.v.remove.setOnClickListener {
                AlertDialog.Builder(this@QueueActivity)
                    .setTitle(if (q.running) "Cancel this download?" else "Remove from queue?")
                    .setMessage(q.title)
                    .setPositiveButton("Remove") { _, _ -> DownloadService.remove(this@QueueActivity, q.id) }
                    .setNegativeButton("Keep", null)
                    .show()
            }
            h.v.handle.setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN && !q.running) { dragging = true; touch.startDrag(h) }
                false
            }
        }
    }
}
