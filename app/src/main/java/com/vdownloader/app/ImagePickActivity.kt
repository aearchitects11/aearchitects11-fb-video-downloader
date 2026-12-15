package com.vdownloader.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.vdownloader.app.databinding.ActivityPickBinding
import com.vdownloader.app.databinding.ItemPickBinding

/** Grid of found images: tap to select, Select all, Download. */
class ImagePickActivity : AppCompatActivity() {

    private lateinit var b: ActivityPickBinding
    private val items = ImageSession.images
    private val selected = LinkedHashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPickBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.grid.layoutManager = GridLayoutManager(this, 3)
        b.grid.adapter = Adapter()

        b.btnSelectAll.setOnClickListener {
            if (selected.size == items.size) selected.clear() else { selected.clear(); selected.addAll(items.indices) }
            b.grid.adapter?.notifyDataSetChanged(); update()
        }
        b.btnDownloadImages.setOnClickListener {
            val chosen = if (selected.isEmpty()) items else selected.sorted().map { items[it] }
            if (chosen.isEmpty()) return@setOnClickListener
            DownloadService.startImages(this, chosen, ImageSession.referer, ImageSession.userAgent)
            Toast.makeText(this, "Downloading ${chosen.size} image(s) in HD…", Toast.LENGTH_SHORT).show()
            finish()
        }
        update()
    }

    private fun update() {
        b.pickTitle.text = "${items.size} images"
        b.btnSelectAll.text = if (selected.size == items.size && items.isNotEmpty()) "Clear" else "Select all"
        b.btnDownloadImages.text = if (selected.isEmpty()) "Download all (${items.size})" else "Download selected (${selected.size})"
    }

    inner class Holder(val v: ItemPickBinding) : RecyclerView.ViewHolder(v.root)

    inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int): Holder {
            val v = ItemPickBinding.inflate(LayoutInflater.from(p.context), p, false)
            v.root.layoutParams.height = (if (p.width > 0) p.width else p.resources.displayMetrics.widthPixels) / 3
            return Holder(v)
        }
        override fun onBindViewHolder(h: Holder, pos: Int) {
            val img = items[pos]
            h.v.img.load(img.thumb) {
                crossfade(true)
                addHeader("Referer", ImageSession.referer)
                if (ImageSession.userAgent.isNotEmpty()) addHeader("User-Agent", ImageSession.userAgent)
                CookieManager.getInstance().getCookie(img.thumb)?.let { addHeader("Cookie", it) }
            }
            val sel = pos in selected
            h.v.check.isSelected = sel
            h.v.check.text = if (sel) (selected.indexOf(pos) + 1).toString() else ""
            h.v.dim.visibility = if (sel) View.VISIBLE else View.GONE
            h.v.size.text = if (img.w in 150..3999) "${img.w}px" else "HD"
            h.v.root.setOnClickListener {
                if (!selected.remove(pos)) selected.add(pos)
                notifyDataSetChanged(); update()
            }
        }
    }
}
