package com.vdownloader.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.vdownloader.app.databinding.ActivityPickBinding
import com.vdownloader.app.databinding.ItemVideoPickBinding

/** List of videos found in one link: select all or some, then download. */
class VideoPickActivity : AppCompatActivity() {

    private lateinit var b: ActivityPickBinding
    private val items = VideoPick.entries
    private val selected = sortedSetOf<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPickBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.grid.layoutManager = LinearLayoutManager(this)
        b.grid.adapter = Adapter()
        selected.addAll(items.indices)   // everything selected to start

        b.btnSelectAll.setOnClickListener {
            if (selected.size == items.size) selected.clear() else selected.addAll(items.indices)
            b.grid.adapter?.notifyDataSetChanged(); update()
        }
        b.btnDownloadImages.setOnClickListener {
            if (selected.isEmpty()) return@setOnClickListener
            val chosen = selected.map { items[it].index }
            DownloadService.start(this, VideoPick.url, VideoPick.mode,
                chosen.joinToString(","), chosen.size)
            Toast.makeText(this, "Downloading ${chosen.size} video(s)…", Toast.LENGTH_SHORT).show()
            finish()
        }
        update()
    }

    private fun update() {
        b.pickTitle.text = "${items.size} videos in this link"
        b.btnSelectAll.text = if (selected.size == items.size) "Clear" else "Select all"
        b.btnDownloadImages.isEnabled = selected.isNotEmpty()
        b.btnDownloadImages.text = when (selected.size) {
            items.size -> "Download all (${items.size})"
            0 -> "Select videos"
            else -> "Download selected (${selected.size})"
        }
    }

    private fun fmt(s: Int) = if (s <= 0) "" else if (s >= 3600)
        "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

    inner class Holder(val v: ItemVideoPickBinding) : RecyclerView.ViewHolder(v.root)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int) =
            Holder(ItemVideoPickBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val e = items[pos]
            h.v.title.text = e.title
            h.v.duration.text = fmt(e.durationSec)
            h.v.duration.visibility = if (e.durationSec > 0) View.VISIBLE else View.GONE
            if (e.thumb != null) h.v.thumb.load(e.thumb) { crossfade(true) } else h.v.thumb.setImageDrawable(null)
            val sel = pos in selected
            h.v.check.isSelected = sel
            h.v.check.text = if (sel) "✓" else ""
            h.v.root.setOnClickListener {
                if (!selected.remove(pos)) selected.add(pos)
                notifyItemChanged(pos); update()
            }
        }
    }
}
