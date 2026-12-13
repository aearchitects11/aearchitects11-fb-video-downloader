package com.vdownloader.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Collections
import kotlin.coroutines.resume

/** A media stream found by the browser fallback, with the headers needed to fetch it. */
data class Found(val mediaUrl: String, val pageUrl: String, val userAgent: String, val title: String?)

/**
 * Fallback for sites that block the downloader (HTTP 403 etc.):
 * open the page in a hidden in-app browser — which sites treat like a normal phone —
 * and catch the real video file it plays.
 */
object Sniffer {

    /** Desktop Chrome: TikTok & co. serve the full page with the video to this, not an "open the app" wall. */
    const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // Reads the video address straight from the page (TikTok data, <video>, og:video)
    private const val JS = """
(function(){
 var r={u:[],t:document.title||''};
 try{
  var el=document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
  if(el){
   var d=JSON.parse(el.textContent).__DEFAULT_SCOPE__;
   var it=d&&d['webapp.video-detail']&&d['webapp.video-detail'].itemInfo.itemStruct;
   if(it&&it.video){
     var v=it.video, best=null, bb=-1;
     (v.bitrateInfo||[]).forEach(function(b){
       var l=b.PlayAddr&&b.PlayAddr.UrlList; if(l&&l.length&&b.Bitrate>bb){bb=b.Bitrate;best=l[0];} });
     if(best) r.u.push(best);
     if(v.playAddr) r.u.push(v.playAddr);
     if(v.downloadAddr) r.u.push(v.downloadAddr);
     if(it.desc) r.t=it.desc;
   }
  }
 }catch(e){}
 // Facebook / Instagram / others keep full (video+audio) MP4 links inside page data
 try{
  var html=document.documentElement.innerHTML;
  ['browser_native_hd_url','playable_url_quality_hd','hd_src','browser_native_sd_url','playable_url','sd_src','video_url','contentUrl'].forEach(function(k){
    var re=new RegExp('"'+k+'"\\s*:\\s*"([^"]+)"','g'), m, n=0;
    while((m=re.exec(html))&&n<3){ n++;
      try{ var u=JSON.parse('"'+m[1]+'"'); if(/^https?:/.test(u)) r.u.push(u);}catch(e){} }
  });
  var vv=/"video_versions"\s*:\s*\[\s*\{[^\]]*?"url"\s*:\s*"([^"]+)"/.exec(html);
  if(vv){ try{ r.u.unshift(JSON.parse('"'+vv[1]+'"')); }catch(e){} }
 }catch(e){}
 document.querySelectorAll('video').forEach(function(v){
   v.muted=true; try{v.play()}catch(e){}
   [v.currentSrc,v.src].forEach(function(s){ if(s&&s.indexOf('blob:')!==0) r.u.push(s); });
   v.querySelectorAll('source').forEach(function(s){ if(s.src&&s.src.indexOf('blob:')!==0) r.u.push(s.src); });
 });
 document.querySelectorAll('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"]').forEach(function(m){ if(m.content) r.u.push(m.content); });
 return JSON.stringify(r);
})()
"""

    private val mediaRx = Regex(
        """(\.(mp4|m4v|webm|mov|m3u8)(\?|$))|mime_type=video|/video/tos/|videoplayback\?""",
        RegexOption.IGNORE_CASE)
    private val junkRx = Regex("""(\.(js|css|png|jpe?g|gif|svg|webp|ico|woff2?)(\?|$))|/ads?/|doubleclick|bytestart=|byteend=""",
        RegexOption.IGNORE_CASE)

    private fun score(u: String): Int = when {
        Regex("""\.m3u8(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u) -> 1   // stream playlist
        else -> 2                                                                       // direct file
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun find(ctx: Context, pageUrl: String, desktop: Boolean = false, timeoutMs: Long = 25_000): Found? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val handler = Handler(Looper.getMainLooper())
                val fromPage = Collections.synchronizedList(ArrayList<String>())   // from page data (best)
                val fromNet = Collections.synchronizedList(ArrayList<String>())    // from network requests
                var title: String? = null
                var done = false
                val web = WebView(ctx.applicationContext)
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
                web.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = if (desktop) DESKTOP_UA else WebSettings.getDefaultUserAgent(ctx)
                        .replace("; wv", "").replace(Regex("""Version/\S+\s"""), "")
                    if (desktop) { useWideViewPort = true; loadWithOverviewMode = true }
                }
                val ua = web.settings.userAgentString

                fun finish() {
                    if (done) return
                    done = true
                    handler.removeCallbacksAndMessages(null)
                    val pick = fromPage.firstOrNull()
                        ?: fromNet.distinct().maxByOrNull { score(it) }
                    val finalPage = web.url?.takeIf { it.startsWith("http") } ?: pageUrl
                    CookieManager.getInstance().flush()
                    web.stopLoading(); web.destroy()
                    if (cont.isActive) cont.resume(pick?.let { Found(it, finalPage, ua, title) })
                }

                web.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView, req: WebResourceRequest): WebResourceResponse? {
                        val u = req.url.toString()
                        if (mediaRx.containsMatchIn(u) && !junkRx.containsMatchIn(u)) fromNet += u
                        return null
                    }
                }

                var ticks = 0
                val poll = object : Runnable {
                    override fun run() {
                        if (done) return
                        web.evaluateJavascript(JS) { raw ->
                            try {
                                val o = org.json.JSONObject(JSONArray("[$raw]").getString(0))
                                val arr = o.optJSONArray("u")
                                if (arr != null) for (i in 0 until arr.length()) {
                                    val u = arr.optString(i)
                                    if (u.startsWith("http") && u !in fromPage) fromPage += u
                                }
                                o.optString("t").takeIf { it.isNotBlank() }?.let { title = it }
                            } catch (_: Exception) {}
                        }
                        ticks++
                        // Stop early once we have something good and the page has settled
                        if ((fromPage.isNotEmpty() && ticks >= 3) || (fromNet.isNotEmpty() && ticks >= 6)) {
                            handler.postDelayed({ finish() }, 500); return
                        }
                        handler.postDelayed(this, 1500)
                    }
                }
                handler.postDelayed(poll, 2500)
                handler.postDelayed({ finish() }, timeoutMs)
                cont.invokeOnCancellation { handler.post { finish() } }
                web.loadUrl(pageUrl)
            }
        }
}
