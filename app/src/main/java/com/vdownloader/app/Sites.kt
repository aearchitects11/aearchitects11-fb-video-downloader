package com.vdownloader.app

import android.webkit.CookieManager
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

object Cookies {

    private fun pairs(site: Site): Map<String, String> {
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

    fun isLoggedIn(site: Site): Boolean = pairs(site)[site.sessionCookie]?.isNotEmpty() == true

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
        val cm = CookieManager.getInstance()
        for (u in site.cookieUrls) {
            cm.getCookie(u)?.split(";")?.forEach { part ->
                val name = part.substringBefore('=').trim()
                if (name.isEmpty()) return@forEach
                for (d in site.domains) {
                    cm.setCookie(u, "$name=; Max-Age=0; Domain=$d; Path=/")
                }
                cm.setCookie(u, "$name=; Max-Age=0; Path=/")
            }
        }
        cm.flush()
    }
}
