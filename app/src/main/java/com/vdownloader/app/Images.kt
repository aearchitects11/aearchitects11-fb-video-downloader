package com.vdownloader.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import java.net.HttpURLConnection
import java.net.URL

/** One image found on a page: thumbnail URL + HD candidates (best first). */
data class Img(val thumb: String, val candidates: List<String>, val w: Int, val h: Int) {
    val key: String get() = candidates.first()
}

/** Hands the found images from the browser screen to the picker screen. */
object ImageSession {
    var images: List<Img> = emptyList()
    var referer: String = ""
    var userAgent: String = ""
}

object Images {

    /** Collects every image on the page (largest srcset, og:image, linked images, backgrounds). */
    const val COLLECT_JS = """
(function(){
 var out={};
 function add(u,w,h){
   if(!u) return; u=(''+u).trim();
   if(u.indexOf('data:')===0||u.indexOf('blob:')===0) return;
   try{u=new URL(u,location.href).href}catch(e){return}
   if(/\.svg(\?|$)/i.test(u)) return;
   var o=out[u]; if(!o||w>o.w) out[u]={u:u,w:w||0,h:h||0};
 }
 function best(ss){ var b=null,bw=0;
   ss.split(/,\s+/).forEach(function(p){ p=p.trim().split(/\s+/);
     var d=p[1]||'1x'; var w=parseFloat(d)||1; if(/x$/.test(d)) w=w*1000;
     if(p[0]&&w>=bw){bw=w;b=p[0];} });
   return b?{u:b,w:bw}:null; }
 document.querySelectorAll('img').forEach(function(i){
   var w=i.naturalWidth||0,h=i.naturalHeight||0;
   var s=i.getAttribute('srcset')||i.getAttribute('data-srcset');
   if(s){ var b=best(s); if(b) add(b.u, Math.max(w, b.w<5000?b.w:w), h); }
   add(i.currentSrc||i.src, w, h);
   var ds=i.getAttribute('data-src')||i.getAttribute('data-original')||i.getAttribute('data-lazy-src');
   if(ds) add(ds, Math.max(w,400), Math.max(h,400));
 });
 document.querySelectorAll('picture source[srcset]').forEach(function(s){
   var b=best(s.getAttribute('srcset')); if(b) add(b.u, b.w<5000?b.w:600, 600); });
 document.querySelectorAll('meta[property="og:image"],meta[name="twitter:image"],meta[property="og:image:url"]').forEach(function(m){ add(m.content,4000,4000); });
 document.querySelectorAll('a[href]').forEach(function(a){
   if(/\.(jpe?g|png|webp|gif|avif)(\?|$)/i.test(a.href)) add(a.href,4000,4000); });
 document.querySelectorAll('[style*="background-image"]').forEach(function(e){
   var m=/url\(["']?([^"')]+)/.exec(e.getAttribute('style')||''); if(m) add(m[1], e.offsetWidth, e.offsetHeight); });
 return JSON.stringify(Object.keys(out).map(function(k){return out[k]}));
})()
"""

    /** Turns a page image URL into HD candidates, best first, original last. */
    fun hdCandidates(url: String): List<String> {
        val c = LinkedHashSet<String>()
        // X / Twitter
        if ("pbs.twimg.com/media" in url) {
            val base = url.replace(Regex("""([?&])name=[^&]*"""), "$1name=orig")
            c += if ("name=" in base) base else base + (if ('?' in base) "&" else "?") + "name=orig"
        }
        // Pinterest
        Regex("""(https?://i\.pinimg\.com/)[^/]+(/.*)""").find(url)?.let {
            c += it.groupValues[1] + "originals" + it.groupValues[2]
            c += it.groupValues[1] + "736x" + it.groupValues[2]
        }
        // Reddit preview → original
        Regex("""https?://preview\.redd\.it/([^?]+)""").find(url)?.let { c += "https://i.redd.it/" + it.groupValues[1] }
        // Google-hosted (Blogger, Photos, Play)
        if ("googleusercontent.com" in url || "ggpht.com" in url || "bp.blogspot.com" in url) {
            c += url.replace(Regex("""=([swh]\d+[^/?]*)$"""), "=s0").replace(Regex("""/[swh]\d+(-[a-z0-9-]+)?/"""), "/s0/")
        }
        // WordPress & most CMS thumbnails: image-300x200.jpg → image.jpg
        Regex("""^(.*)-\d{2,4}x\d{2,4}(\.(jpe?g|png|webp|gif))(\?.*)?$""", RegexOption.IGNORE_CASE)
            .find(url)?.let { c += it.groupValues[1] + it.groupValues[2] }
        // Common resize query params
        if (Regex("""[?&](w|width|h|height|resize|fit|size)=""").containsMatchIn(url) &&
            "scontent" !in url && "fbcdn" !in url && "cdninstagram" !in url) {
            c += url.substringBefore('?')
        }
        c += url
        return c.toList()
    }

    fun mimeExt(contentType: String?, url: String): Pair<String, String> {
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase() ?: ""
        return when {
            "png" in ct -> "image/png" to "png"
            "webp" in ct -> "image/webp" to "webp"
            "gif" in ct -> "image/gif" to "gif"
            "avif" in ct -> "image/avif" to "avif"
            "jpeg" in ct || "jpg" in ct -> "image/jpeg" to "jpg"
            else -> {
                val e = Regex("""\.(jpe?g|png|webp|gif|avif)(\?|$)""", RegexOption.IGNORE_CASE)
                    .find(url)?.groupValues?.get(1)?.lowercase() ?: "jpg"
                val ext = if (e == "jpeg") "jpg" else e
                "image/" + (if (ext == "jpg") "jpeg" else ext) to ext
            }
        }
    }

    /** Downloads the best working candidate and saves it to Pictures/<folder>. */
    fun downloadOne(ctx: Context, img: Img, referer: String, ua: String, index: Int): Uri {
        var lastErr: Exception? = null
        for (u in img.candidates) {
            try {
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20000; readTimeout = 30000
                    instanceFollowRedirects = true
                    if (ua.isNotEmpty()) setRequestProperty("User-Agent", ua)
                    if (referer.isNotEmpty()) setRequestProperty("Referer", referer)
                    CookieManager.getInstance().getCookie(u)?.let { setRequestProperty("Cookie", it) }
                }
                val code = conn.responseCode
                val ct = conn.contentType
                if (code !in 200..299 || (ct != null && !ct.startsWith("image") && !ct.contains("octet"))) {
                    conn.disconnect(); continue
                }
                val (mime, ext) = mimeExt(ct, u)
                val base = u.substringBefore('?').substringAfterLast('/').substringBeforeLast('.')
                    .replace(Regex("""[^A-Za-z0-9_-]"""), "_").take(40).ifEmpty { "image" }
                val name = "${base}_${System.currentTimeMillis() % 100000}_$index.$ext"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + DownloadService.FOLDER)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val cr = ctx.contentResolver
                val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                    ?: throw IllegalStateException("Could not save to Gallery")
                try {
                    cr.openOutputStream(uri)!!.use { os -> conn.inputStream.use { it.copyTo(os) } }
                } catch (e: Exception) { cr.delete(uri, null, null); throw e }
                finally { conn.disconnect() }
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                cr.update(uri, values, null, null)
                return uri
            } catch (e: Exception) { lastErr = e }
        }
        throw lastErr ?: IllegalStateException("Image not available")
    }
}
