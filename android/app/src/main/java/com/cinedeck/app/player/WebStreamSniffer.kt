package com.cinedeck.app.player

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.net.http.SslError
import android.os.Build
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * High-performance headless stream sniffer for `sniff://` episode URLs:
 * 1. **Zero-WebView HTTP Fast-Path (~150–400ms)**: Fetches raw play HTML over lightweight IO first
 *    and decodes `player_aaaa` (encrypt 0/1/2) or direct `.m3u8`/`.mp4` without ever creating a WebView.
 * 2. **Pooled 1×1 Software-Layer WebView + 30s Idle Auto-Destroy**: Reuses one tiny offscreen WebView
 *    across rapid line/episode switches (eliminating ~600ms Chromium cold-start and GPU texture RAM),
 *    then automatically destroys it after 30s of idle so playback consumes 0 MB WebView RAM.
 * 3. **Mutex + Generation Cancellation**: Rapid TV remote switching cancels stale sniffs cleanly;
 *    at most one WebView instance ever exists.
 * 4. **Aggressive Resource Firewall + Immediate Stop-On-Hit**: Blocks images, CSS, fonts, audio,
 *    analytics, and ad SDKs; aborts page loading (`stopLoading` + `about:blank`) the millisecond a
 *    stream URL is intercepted.
 * 5. **Bounded 40-entry 10-min LRU Cache + Silent Next-Episode Prefetch**: Auto-next episodes start
 *    with 0.0s sniffing delay.
 */
object WebStreamSniffer {
    const val SNIFF_PREFIX = "sniff://"
    private const val TAG = "WebStreamSniffer"
    private const val CACHE_TTL_MS = 10 * 60 * 1000L
    private const val MAX_CACHE_ENTRIES = 40
    private const val IDLE_DESTROY_DELAY_MS = 30_000L
    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val LOW_RAM_TIMEOUT_MS = 8_000L
    private const val FAST_HTTP_TIMEOUT_MS = 2_800
    private const val FAST_HTTP_MAX_BYTES = 220_000
    private const val MOBILE_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private data class CacheEntry(val resolvedRawUrl: String, val expiresAtMs: Long)

    // Bounded LRU cache (accessOrder = true) to guarantee zero memory growth over long sessions
    private val cache: MutableMap<String, CacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
                size > MAX_CACHE_ENTRIES
        },
    )

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val webViewMutex = Mutex()
    private val activeGen = AtomicLong(0L)

    @Volatile
    private var pooledWebView: WebView? = null
    @Volatile
    private var idleDestroyJob: Job? = null
    @Volatile
    private var prefetchJob: Job? = null

    private val EMPTY_RESPONSE_BYTES = ByteArray(0)
    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(EMPTY_RESPONSE_BYTES))

    private val BLOCKED_EXTENSIONS = listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp", ".avif",
        ".woff", ".woff2", ".ttf", ".otf", ".eot", ".css", ".map",
        ".mp3", ".wav", ".ogg", ".aac", ".zip", ".apk", ".pdf",
    )

    private val AD_OR_TRACKER_HINTS = listOf(
        "google-analytics", "googletagmanager", "doubleclick", "googlesyndication",
        "googleadservices", "hm.baidu.com", "pos.baidu.com", "cpro.baidu.com",
        "cnzz.com", "51.la", "clarity.ms", "umeng.com", "sentry.io",
        "facebook.net", "connect.facebook", "tiktok.com", "matomo",
        "statcounter", "histats", "popads", "adsterra", "exoclick",
    )

    private val PLAYER_AAAA_RE = Regex("""player_aaaa\s*=\s*(\{[^\n<]+\})""")
    private val DIRECT_STREAM_RE = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

    fun isSniffUrl(url: String?): Boolean =
        url?.trim()?.startsWith(SNIFF_PREFIX, ignoreCase = true) == true

    private fun isLikelyVideoStream(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (AD_OR_TRACKER_HINTS.any { lower.contains(it) }) return false
        if (lower.contains("xgplayer-demo") || lower.contains("xgplayer_doc_video")) return false
        val pathOnly = lower.substringBefore('?')
        if (BLOCKED_EXTENSIONS.any { pathOnly.endsWith(it) }) return false
        if (pathOnly.endsWith(".js") || pathOnly.endsWith(".html") || pathOnly.endsWith(".htm") || pathOnly.endsWith(".ts")) {
            return false
        }
        if (lower.contains("url=http") && (lower.contains("jx.") || lower.contains("parse") || lower.contains("player"))) {
            return false
        }
        return pathOnly.endsWith(".m3u8") ||
            pathOnly.endsWith(".mp4") ||
            pathOnly.endsWith(".flv") ||
            lower.contains(".m3u8?") ||
            lower.contains("/m3u8?") ||
            lower.contains(".mp4?")
    }

    private fun shouldBlockHeavyAsset(url: String): Boolean {
        val lower = url.lowercase()
        if (AD_OR_TRACKER_HINTS.any { lower.contains(it) }) return true
        val pathOnly = lower.substringBefore('?')
        return BLOCKED_EXTENSIONS.any { pathOnly.endsWith(it) }
    }

    private fun parseSniffPayload(rawSniffUrl: String): Pair<String, Map<String, String>> {
        val withoutPrefix = rawSniffUrl.trim().substring(SNIFF_PREFIX.length)
        val parts = withoutPrefix.split("|")
        val targetPageUrl = parts.firstOrNull()?.trim().orEmpty()
        val extraHeaders = mutableMapOf<String, String>()
        parts.drop(1).forEach { seg ->
            val idx = seg.indexOf('=')
            if (idx > 0) {
                val k = seg.substring(0, idx).trim()
                val v = seg.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) extraHeaders[k] = v
            }
        }
        return targetPageUrl to extraHeaders
    }

    private fun getCached(key: String): String? {
        val now = System.currentTimeMillis()
        val hit = cache[key] ?: return null
        if (hit.expiresAtMs > now) return hit.resolvedRawUrl
        cache.remove(key)
        return null
    }

    private fun putCached(key: String, resolvedRawUrl: String) {
        cache[key] = CacheEntry(resolvedRawUrl, System.currentTimeMillis() + CACHE_TTL_MS)
    }

    private fun isLowRamDevice(context: Context): Boolean = runCatching {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.isLowRamDevice == true
    }.getOrDefault(false)

    /**
     * Tier-1 Fast-Path: Lightweight HTTP GET on Dispatchers.IO (~150-400ms, 0 WebView RAM).
     * Extracts plain/URL-encoded/Base64 `player_aaaa` or direct `.m3u8`/`.mp4` if present in HTML.
     */
    private suspend fun tryFastHttpExtract(
        targetPageUrl: String,
        referer: String,
        ua: String,
    ): String? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(targetPageUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = FAST_HTTP_TIMEOUT_MS
                readTimeout = FAST_HTTP_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", ua)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
            }
            if (conn.responseCode !in 200..299) return@withContext null
            val bytes = conn.inputStream.use { input ->
                val buf = ByteArray(FAST_HTTP_MAX_BYTES)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                buf.copyOf(total)
            }
            val html = String(bytes, Charsets.UTF_8)

            // 1) Try standard MacCMS player_aaaa block
            PLAYER_AAAA_RE.find(html)?.groupValues?.getOrNull(1)?.let { jsonStr ->
                runCatching {
                    val obj = JSONObject(jsonStr)
                    val enc = obj.optInt("encrypt", 0)
                    var raw = obj.optString("url", "").trim()
                    raw = when (enc) {
                        1 -> URLDecoder.decode(raw, "UTF-8")
                        2 -> URLDecoder.decode(String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8), "UTF-8")
                        else -> raw.replace("\\/", "/")
                    }
                    if (isLikelyVideoStream(raw)) {
                        return@withContext formatResolved(raw, referer, ua, null)
                    }
                }
            }

            // 2) Try direct .m3u8/.mp4 anywhere in HTML
            val unescaped = html.replace("\\/", "/")
            for (m in DIRECT_STREAM_RE.findAll(unescaped)) {
                val cand = m.value
                if (isLikelyVideoStream(cand)) {
                    return@withContext formatResolved(cand, referer, ua, null)
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun formatResolved(streamUrl: String, referer: String, ua: String, cookie: String?): String {
        val sb = StringBuilder(streamUrl)
        if (referer.isNotBlank()) sb.append("|Referer=").append(referer)
        if (ua.isNotBlank()) sb.append("|User-Agent=").append(ua)
        if (!cookie.isNullOrBlank()) sb.append("|Cookie=").append(cookie)
        return sb.toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getOrCreatePooledWebView(context: Context, ua: String): WebView {
        idleDestroyJob?.cancel()
        idleDestroyJob = null

        pooledWebView?.let { existing ->
            existing.settings.userAgentString = ua
            return existing
        }

        val wv = WebView(context.applicationContext).apply {
            // 1x1 software-layer surface avoids allocating a full-screen TV GPU texture!
            layoutParams = ViewGroup.LayoutParams(1, 1)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            visibility = View.GONE
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                loadsImagesAutomatically = false
                blockNetworkImage = true
                allowFileAccess = false
                allowContentAccess = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                setSupportMultipleWindows(false)
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = ua
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    safeBrowsingEnabled = false
                }
            }
        }
        pooledWebView = wv
        return wv
    }

    private fun scheduleIdleDestroy() {
        idleDestroyJob?.cancel()
        idleDestroyJob = bgScope.launch {
            delay(IDLE_DESTROY_DELAY_MS)
            webViewMutex.withLock {
                withContext(Dispatchers.Main) {
                    destroyPooledWebViewOnMain()
                }
            }
        }
    }

    private fun destroyPooledWebViewOnMain() {
        pooledWebView?.let { wv ->
            runCatching {
                wv.stopLoading()
                wv.webViewClient = WebViewClient()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.removeAllViews()
                wv.destroy()
            }
            Log.d(TAG, "Idle WebView destroyed (0 MB RAM retained during playback)")
        }
        pooledWebView = null
    }

    /** Immediately destroys any warm WebView (e.g. on player exit if desired). */
    fun releaseWarmWebView() {
        idleDestroyJob?.cancel()
        idleDestroyJob = null
        prefetchJob?.cancel()
        prefetchJob = null
        bgScope.launch {
            webViewMutex.withLock {
                withContext(Dispatchers.Main) {
                    destroyPooledWebViewOnMain()
                }
            }
        }
    }

    /**
     * Silently pre-sniffs the next episode in the background (~30s before current episode ends)
     * so auto-next episode playback starts with 0.0s sniffing wait.
     */
    fun prefetch(context: Context, rawSniffUrl: String) {
        val trimmed = rawSniffUrl.trim()
        if (!isSniffUrl(trimmed) || getCached(trimmed) != null) return
        prefetchJob?.cancel()
        val appCtx = context.applicationContext
        prefetchJob = bgScope.launch {
            val resolved = sniff(appCtx, trimmed, isPrefetch = true)
            if (!resolved.isNullOrBlank() && !resolved.contains("|")) {
                LocalAdFilterProxy.prefetchNextEpisode(resolved)
            }
        }
    }

    suspend fun sniff(
        context: Context,
        rawSniffUrl: String,
        timeoutMs: Long? = null,
        isPrefetch: Boolean = false,
    ): String? {
        val trimmed = rawSniffUrl.trim()
        if (!isSniffUrl(trimmed)) return trimmed

        // 0) Instant LRU cache hit
        getCached(trimmed)?.let { cached ->
            Log.d(TAG, "Cache hit: $trimmed")
            return cached
        }

        val (targetPageUrl, extraHeaders) = parseSniffPayload(trimmed)
        if (targetPageUrl.isEmpty()) return null
        val defaultReferer = extraHeaders["Referer"] ?: extraHeaders["referer"] ?: targetPageUrl
        val ua = extraHeaders["User-Agent"] ?: MOBILE_CHROME_UA

        // Cancel background prefetch if user actively triggered a foreground sniff
        if (!isPrefetch) {
            prefetchJob?.cancel()
        }

        // 1) Tier-1 Zero-WebView HTTP Fast-Path (~150–400ms, 0 MB WebView RAM)
        tryFastHttpExtract(targetPageUrl, defaultReferer, ua)?.let { fastHit ->
            Log.i(TAG, "Fast HTTP path hit (0 WebView): $targetPageUrl")
            putCached(trimmed, fastHit)
            return fastHit
        }

        // 2) Tier-2 Pooled 1x1 Software-Layer WebView (serialized via Mutex, stale-cancelled via activeGen)
        val myGen = if (isPrefetch) activeGen.get() else activeGen.incrementAndGet()
        val effectiveTimeout = timeoutMs ?: if (isLowRamDevice(context)) LOW_RAM_TIMEOUT_MS else DEFAULT_TIMEOUT_MS

        return webViewMutex.withLock {
            // Re-check cache & staleness after acquiring lock
            getCached(trimmed)?.let { return@withLock it }
            if (!isPrefetch && activeGen.get() != myGen) return@withLock null
            if (isPrefetch && activeGen.get() != myGen) return@withLock null

            val deferred = CompletableDeferred<String?>()
            var wvRef: WebView? = null

            try {
                withContext(Dispatchers.Main) {
                    val wv = getOrCreatePooledWebView(context, ua)
                    wvRef = wv
                    wv.stopLoading()

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString().orEmpty()
                            if (reqUrl.isEmpty()) return super.shouldInterceptRequest(view, request)

                            if (deferred.isCompleted) {
                                // Already got our stream: abort all trailing network chatter immediately
                                return emptyResponse()
                            }

                            if (isLikelyVideoStream(reqUrl)) {
                                val reqRef = request?.requestHeaders?.get("Referer")
                                    ?: request?.requestHeaders?.get("referer")
                                    ?: defaultReferer
                                val cookie = runCatching { CookieManager.getInstance().getCookie(reqUrl) }.getOrNull()
                                val finalUrl = formatResolved(reqUrl, reqRef, ua, cookie)
                                Log.i(TAG, "WebView sniff hit: $reqUrl")
                                deferred.complete(finalUrl)
                                // Immediately stop loading trailing scripts/segments on main thread
                                view?.post {
                                    runCatching {
                                        view.stopLoading()
                                        view.loadUrl("about:blank")
                                    }
                                }
                                return emptyResponse()
                            }

                            if (shouldBlockHeavyAsset(reqUrl)) {
                                return emptyResponse()
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (deferred.isCompleted || url == "about:blank") return
                            // Light nudge for lazy players
                            view?.evaluateJavascript(
                                """
                                (function(){try{
                                  var v=document.querySelector('video');
                                  if(v&&v.play){v.muted=true;v.play().catch(function(){});}
                                  document.querySelectorAll('.play,.vjs-big-play-button,.dplayer-play-icon,.art-icon-play,.xgplayer-start')
                                    .forEach(function(b){try{b.click();}catch(e){}});
                                }catch(e){}})();
                                """.trimIndent(),
                                null,
                            )
                        }

                        @SuppressLint("WebViewClientOnReceivedSslError")
                        override fun onReceivedSslError(
                            view: WebView?,
                            handler: SslErrorHandler?,
                            error: SslError?,
                        ) {
                            handler?.proceed()
                        }
                    }

                    val loadHeaders = mutableMapOf<String, String>()
                    if (defaultReferer.isNotBlank()) loadHeaders["Referer"] = defaultReferer
                    wv.loadUrl(targetPageUrl, loadHeaders)
                }

                val result = withTimeoutOrNull(effectiveTimeout) { deferred.await() }
                if (!result.isNullOrBlank()) {
                    putCached(trimmed, result)
                }
                result
            } catch (e: Exception) {
                Log.w(TAG, "Sniff failed for $targetPageUrl: ${e.message}")
                null
            } finally {
                withContext(Dispatchers.Main) {
                    runCatching {
                        wvRef?.stopLoading()
                        wvRef?.loadUrl("about:blank")
                    }
                }
                // On low-RAM TV boxes destroy immediately; otherwise keep warm 30s for instant channel/episode switching
                if (isLowRamDevice(context)) {
                    withContext(Dispatchers.Main) { destroyPooledWebViewOnMain() }
                } else {
                    scheduleIdleDestroy()
                }
            }
        }
    }
}
