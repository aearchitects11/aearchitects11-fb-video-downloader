package com.vdownloader.app

import android.content.Context
import android.content.SharedPreferences
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.File

/** Supported sites, their login pages, and the cookie that proves you're logged in. */
enum class Site(
    val label: String,
    val loginUrl: String,
    val cookieUrls: List<String>,
    val domains: List<String>,
    val sessionCookie: String,
) {
    INSTAGRAM("Instagram", "https://www.instagram.com/accounts/login/",
        listOf("https://www.instagram.com"), listOf(".instagram.com"), "sessionid"),
    FACEBOOK("Facebook", "https://m.facebook.com/login/",
        listOf("https://www.facebook.com", "https://m.facebook.com"), listOf(".facebook.com"), "c_user"),
    TIKTOK("TikTok", "https://www.tiktok.com/login",
        listOf("https://www.tiktok.com"), listOf(".tiktok.com"), "sessionid"),
    X("X", "https://x.com/i/flow/login",
        listOf("https://x.com"), listOf(".x.com", ".twitter.com"), "auth_token");

    companion object {
        fun fromUrl(url: String): Site? {
            val u = url.lowercase()
            return when {
                Regex("""(facebook\.com|fb\.watch|fb\.com|fb\.me)""").containsMatchIn(u) -> FACEBOOK
                Regex("""(instagram\.com|instagr\.am)""").containsMatchIn(u) -> INSTAGRAM
                Regex("""tiktok\.com""").containsMatchIn(u) -> TIKTOK
                Regex("""(^|[/.])(x\.com|twitter\.com|t\.co)/""").containsMatchIn(u) -> X
                else -> null
            }
        }
    }
}

/**
 * Logins are kept in two places so they survive app restarts and phone reboots:
 * the WebView cookie store, and a private copy in the app's own storage.
 */
object Cookies {

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        prefs = ctx.getSharedPreferences("logins", Context.MODE_PRIVATE)
        restoreAll()
    }

    private fun live(site: Site): Map<String, String> {
        val cm = CookieManager.getInstance()
        val out = LinkedHashMap<String, String>()
        for (u in site.cookieUrls) {
            cm.getCookie(u)?.split(";")?.forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) out[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        return out
    }

    private fun saved(site: Site): Map<String, String> {
        val raw = prefs?.getString(site.name, null) ?: return emptyMap()
        return try {
            val o = JSONObject(raw)
            o.keys().asSequence().associateWith { o.getString(it) }
        } catch (_: Exception) { emptyMap() }
    }

    /** Live cookies win; saved copy fills anything the WebView dropped. */
    private fun pairs(site: Site): Map<String, String> = saved(site) + live(site)

    fun isLoggedIn(site: Site): Boolean = pairs(site)[site.sessionCookie]?.isNotEmpty() == true

    /** Called after login (and after each download) to keep the saved copy fresh. */
    fun save(site: Site) {
        val p = live(site)
        if (p[site.sessionCookie].isNullOrEmpty()) return
        prefs?.edit()?.putString(site.name, JSONObject(p).toString())?.apply()
        CookieManager.getInstance().flush()
    }

    fun saveAll() = Site.values().forEach { save(it) }

    /** Put saved logins back into the WebView store if it lost them. */
    private fun restoreAll() {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        for (site in Site.values()) {
            val s = saved(site)
            if (s.isEmpty() || live(site)[site.sessionCookie] != null) continue
            for (u in site.cookieUrls) for ((k, v) in s) {
                cm.setCookie(u, "$k=$v; Domain=${site.domains.first()}; Path=/; Max-Age=31536000; Secure")
            }
        }
        cm.flush()
    }

    /**
     * Writes all logged-in sites' cookies as a Netscape cookies.txt for yt-dlp.
     * Returns null when nothing is logged in.
     */
    fun export(dir: File): File? {
        val expiry = System.currentTimeMillis() / 1000 + 60L * 60 * 24 * 365
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        var any = false
        for (site in Site.values()) {
            val p = pairs(site)
            if (p.isEmpty()) continue
            for (domain in site.domains) for ((k, v) in p) {
                sb.append(domain).append("\tTRUE\t/\tTRUE\t").append(expiry)
                    .append('\t').append(k).append('\t').append(v).append('\n')
                any = true
            }
        }
        if (!any) return null
        return File(dir, "cookies.txt").apply { writeText(sb.toString()) }
    }

    fun logout(site: Site) {
        prefs?.edit()?.remove(site.name)?.apply()
        val cm = CookieManager.getInstance()
        for (u in site.cookieUrls) {
            cm.getCookie(u)?.split(";")?.forEach { part ->
                val name = part.substringBefore('=').trim()
                if (name.isEmpty()) return@forEach
                for (d in site.domains) cm.setCookie(u, "$name=; Max-Age=0; Domain=$d; Path=/")
                cm.setCookie(u, "$name=; Max-Age=0; Path=/")
            }
        }
        cm.flush()
    }
}
