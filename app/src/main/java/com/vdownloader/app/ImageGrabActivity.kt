package com.vdownloader.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import com.vdownloader.app.databinding.ActivityGrabBinding
import org.json.JSONArray

/**
 * Opens the link in an in-app browser (with your saved logins) and keeps collecting
 * every image that loads while you scroll or swipe.
 */
class ImageGrabActivity : AppCompatActivity() {

    private lateinit var b: ActivityGrabBinding
    private val found = LinkedHashMap<String, Img>()
    private val handler = Handler(Looper.getMainLooper())
    private val MIN = 150

    private val poll = object : Runnable {
        override fun run() { collect(); handler.postDelayed(this, 1500) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityGrabBinding.inflate(layoutInflater)
        setContentView(b.root)
        val url = intent.getStringExtra("url") ?: run { finish(); return }

        CookieManager.getInstance().setAcceptThirdPartyCookies(b.web, true)
        b.web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = WebSettings.getDefaultUserAgent(this@ImageGrabActivity)
                .replace("; wv", "").replace(Regex("""Version/\S+\s"""), "")
        }
        ImageSession.userAgent = b.web.settings.userAgentString
        b.web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, u: String, f: Bitmap?) { b.grabProgress.visibility = View.VISIBLE }
            override fun onPageFinished(v: WebView, u: String) { b.grabProgress.visibility = View.GONE; collect() }
        }
        b.web.loadUrl(url)
        b.btnShowImages.setOnClickListener {
            if (found.isEmpty()) return@setOnClickListener
            ImageSession.images = found.values.toList()
            ImageSession.referer = b.web.url ?: url
            startActivity(Intent(this, ImagePickActivity::class.java))
        }
        handler.post(poll)
    }

    private fun collect() {
        b.web.evaluateJavascript(Images.COLLECT_JS) { raw ->
            try {
                val json = JSONArray(JSONArray("[$raw]").getString(0))
                for (i in 0 until json.length()) {
                    val o = json.getJSONObject(i)
                    val u = o.getString("u"); val w = o.optInt("w"); val h = o.optInt("h")
                    if (w < MIN || (h in 1 until MIN)) continue
                    val cands = Images.hdCandidates(u)
                    val key = cands.first()
                    val old = found[key]
                    if (old == null || w > old.w) found[key] = Img(u, cands, w, h)
                }
            } catch (_: Exception) { }
            b.btnShowImages.text = if (found.isEmpty()) "Searching for images…" else "Show images (${found.size})"
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        CookieManager.getInstance().flush()
        Cookies.saveAll()
        b.web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (b.web.canGoBack()) b.web.goBack() else super.onBackPressed()
    }
}
