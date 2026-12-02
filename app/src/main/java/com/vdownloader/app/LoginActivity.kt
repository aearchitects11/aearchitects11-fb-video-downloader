package com.vdownloader.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.vdownloader.app.databinding.ActivityLoginBinding

/** In-app browser: you log in to the site yourself; the app only keeps the login cookie. */
class LoginActivity : AppCompatActivity() {

    companion object { const val EXTRA_SITE = "site" }

    private lateinit var b: ActivityLoginBinding
    private lateinit var site: Site

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(b.root)

        site = Site.valueOf(intent.getStringExtra(EXTRA_SITE) ?: Site.INSTAGRAM.name)
        b.loginTitle.text = "${site.label} login"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(b.web, true)

        b.web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // Look like normal Chrome (some sites refuse logins from "wv" web views)
            userAgentString = WebSettings.getDefaultUserAgent(this@LoginActivity)
                .replace("; wv", "").replace(Regex("""Version/\S+\s"""), "")
        }
        b.web.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                b.loginProgress.visibility = View.VISIBLE
            }
            override fun onPageFinished(view: WebView, url: String) {
                b.loginProgress.visibility = View.GONE
                if (Cookies.isLoggedIn(site)) { Cookies.save(site); b.btnDone.text = "Done ✓" }
            }
        }
        b.web.loadUrl(site.loginUrl)

        b.btnDone.setOnClickListener { finishLogin() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.web.canGoBack()) b.web.goBack() else finishLogin()
            }
        })
    }

    private fun finishLogin() {
        CookieManager.getInstance().flush()
        Cookies.save(site)
        val ok = Cookies.isLoggedIn(site)
        Toast.makeText(this,
            if (ok) "Logged in to ${site.label} ✓" else "Not logged in to ${site.label}",
            Toast.LENGTH_SHORT).show()
        setResult(if (ok) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        b.web.destroy()
        super.onDestroy()
    }
}
