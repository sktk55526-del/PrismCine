package com.cinedeck.app.player

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 借鉴 LibreTV 的 M3U8 切片级去广告本地代理：
 * - 仅代理轻量的 .m3u8 文本清单，所有视频 .ts 分片重写为原始直链由 MPV 直接高速拉取（零带宽损耗）
 * - 自动检测 #EXT-X-DISCONTINUITY 夹带的插播广告段（短时长突变/路径域变化/广告关键词）并无缝切除
 */
object LocalAdFilterProxy {
    private const val TAG = "PrismAdFilter"
    private const val PORT = 9978

    @Volatile
    private var started = false
    private val pool = Executors.newCachedThreadPool()
    private val prefetchedCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            thread(name = "PrismAdFilterProxy", isDaemon = true) {
                runCatching {
                    val server = ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))
                    Log.i(TAG, "M3U8 ad-filter proxy listening on 127.0.0.1:$PORT")
                    while (true) {
                        val client = server.accept()
                        pool.execute { handleClient(client) }
                    }
                }.onFailure {
                    Log.w(TAG, "Proxy failed to start: ${it.message}")
                    started = false
                }
            }
        }
    }

    fun wrapIfEnabled(rawUrl: String, enabled: Boolean): String {
        if (!enabled) return rawUrl
        val lower = rawUrl.lowercase()
        if (!lower.contains(".m3u8") || lower.startsWith("http://127.0.0.1")) return rawUrl
        ensureStarted()
        val encoded = URLEncoder.encode(rawUrl, "UTF-8")
        return "http://127.0.0.1:$PORT/playlist.m3u8?u=$encoded"
    }

    /**
     * 下一集片尾预加载：提前拉取并清洗下一集的 .m3u8 存入 60s 内存缓存，同时预热首个视频分片连接，
     * 切集时本地代理 0ms 命中，实现几乎 0 秒无缝连播。
     */
    fun prefetchNextEpisode(rawStreamWithHeaders: String) {
        val parts = rawStreamWithHeaders.split("|")
        val targetUrl = parts.firstOrNull()?.trim().orEmpty()
        if (!targetUrl.startsWith("http://") && !targetUrl.startsWith("https://")) return
        var referer: String? = null
        parts.drop(1).forEach { seg ->
            val idx = seg.indexOf('=')
            if (idx > 0 && seg.substring(0, idx).trim().equals("Referer", ignoreCase = true)) {
                referer = seg.substring(idx + 1).trim()
            }
        }
        pool.execute {
            runCatching {
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
                if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer!!)
                if (targetUrl.lowercase().contains(".m3u8")) {
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.isSuccessful && body.isNotBlank()) {
                            val finalUrl = resp.request.url.toString()
                            val cleaned = cleanPlaylist(body, finalUrl)
                            if (prefetchedCache.size > 6) prefetchedCache.clear()
                            prefetchedCache[targetUrl] = System.currentTimeMillis() to cleaned
                            // 顺手预热首个媒体分片 / 子清单的 DNS+TLS 连接
                            val firstSeg = cleaned.lineSequence()
                                .map { it.trim() }
                                .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
                            if (firstSeg != null) {
                                val segReq = Request.Builder()
                                    .url(firstSeg)
                                    .header("Range", "bytes=0-1023")
                                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
                                    .build()
                                runCatching { httpClient.newCall(segReq).execute().close() }
                            }
                        }
                    }
                } else {
                    reqBuilder.header("Range", "bytes=0-1023")
                    httpClient.newCall(reqBuilder.build()).execute().close()
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.soTimeout = 8000
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val path = parts[1]
                val rawTarget = path.substringAfter("u=", "").substringBefore("&")
                if (rawTarget.isBlank()) {
                    writeResponse(s, 400, "text/plain", "missing url")
                    return
                }
                val targetUrl = URLDecoder.decode(rawTarget, "UTF-8")
                // 若下一集片尾已预加载命中缓存（60s 内有效），0ms 直接返回已去广告清单
                val cached = prefetchedCache[targetUrl]
                if (cached != null && System.currentTimeMillis() - cached.first < 60_000L) {
                    writeResponse(s, 200, "application/vnd.apple.mpegurl; charset=utf-8", cached.second)
                    return
                }
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful || body.isBlank()) {
                        writeResponse(s, 502, "text/plain", "upstream error ${resp.code}")
                        return
                    }
                    val finalUrl = resp.request.url.toString()
                    val cleaned = cleanPlaylist(body, finalUrl)
                    writeResponse(s, 200, "application/vnd.apple.mpegurl; charset=utf-8", cleaned)
                }
            }.onFailure {
                runCatching { writeResponse(s, 500, "text/plain", it.message ?: "error") }
            }
        }
    }

    private fun writeResponse(socket: Socket, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun resolveUrl(base: String, relative: String): String {
        val trimmed = relative.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching { URI(base).resolve(trimmed).toString() }.getOrDefault(trimmed)
    }

    private data class Segment(
        val tags: List<String>,
        val uri: String,
        val duration: Double
    )

    private fun cleanPlaylist(content: String, baseUrl: String): String {
        val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.none { it.startsWith("#EXTM3U") }) return content

        // Master playlist：把子清单 URL 重写回代理
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            return lines.joinToString("\n") { line ->
                if (line.startsWith("#")) {
                    rewriteUriAttribute(line, baseUrl)
                } else {
                    val abs = resolveUrl(baseUrl, line)
                    "http://127.0.0.1:$PORT/playlist.m3u8?u=${URLEncoder.encode(abs, "UTF-8")}"
                }
            }
        }

        // Media playlist：按 #EXT-X-DISCONTINUITY 切分成连续区块，自动剔除短广告区块
        val headerLines = mutableListOf<String>()
        val blocks = mutableListOf<MutableList<Segment>>()
        var currentBlock = mutableListOf<Segment>()
        val pendingTags = mutableListOf<String>()
        var pendingDuration = 0.0
        var inSegments = false

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-DISCONTINUITY") -> {
                    if (currentBlock.isNotEmpty()) {
                        blocks.add(currentBlock)
                        currentBlock = mutableListOf()
                    }
                    inSegments = true
                }
                line.startsWith("#EXT-X-ENDLIST") -> Unit
                line.startsWith("#EXTINF:") -> {
                    inSegments = true
                    pendingDuration = line.removePrefix("#EXTINF:").substringBefore(",").toDoubleOrNull() ?: 0.0
                    pendingTags.add(line)
                }
                line.startsWith("#EXT-X-KEY") -> {
                    val fixed = rewriteUriAttribute(line, baseUrl)
                    if (inSegments) pendingTags.add(fixed) else headerLines.add(fixed)
                }
                line.startsWith("#") -> {
                    if (inSegments) pendingTags.add(line) else headerLines.add(line)
                }
                else -> {
                    inSegments = true
                    val absUri = resolveUrl(baseUrl, line)
                    currentBlock.add(Segment(pendingTags.toList(), absUri, pendingDuration))
                    pendingTags.clear()
                    pendingDuration = 0.0
                }
            }
        }
        if (currentBlock.isNotEmpty()) blocks.add(currentBlock)

        // 统计主视频区块特征（总时长最长的区块通常是正片）
        val mainBlock = blocks.maxByOrNull { b -> b.sumOf { it.duration } }
        val mainHostPath = mainBlock?.firstOrNull()?.uri?.substringBeforeLast("/") ?: ""

        val keptBlocks = if (blocks.size <= 1) {
            blocks
        } else {
            blocks.filter { block ->
                val totalDur = block.sumOf { it.duration }
                val firstUri = block.firstOrNull()?.uri.orEmpty().lowercase()
                val looksLikeAdKeyword = firstUri.contains("adjump") || firstUri.contains("/ad/") || firstUri.contains("_ad_")
                val isShortDifferentDir = totalDur in 1.0..38.0 &&
                    block.size <= 10 &&
                    mainHostPath.isNotEmpty() &&
                    !firstUri.startsWith(mainHostPath.lowercase())
                !(looksLikeAdKeyword || isShortDifferentDir)
            }.ifEmpty { blocks }
        }

        val out = StringBuilder()
        headerLines.forEach { out.append(it).append('\n') }
        keptBlocks.forEachIndexed { idx, block ->
            if (idx > 0) out.append("#EXT-X-DISCONTINUITY\n")
            block.forEach { seg ->
                seg.tags.forEach { out.append(it).append('\n') }
                out.append(seg.uri).append('\n')
            }
        }
        out.append("#EXT-X-ENDLIST\n")
        return out.toString()
    }

    private fun rewriteUriAttribute(tagLine: String, baseUrl: String): String {
        val regex = Regex("""URI="([^"]+)"""")
        return regex.replace(tagLine) { m ->
            val abs = resolveUrl(baseUrl, m.groupValues[1])
            """URI="$abs""""
        }
    }
}
