package com.cinedeck.app.player

import android.util.Log
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * 本地多线程 HTTP Range 并发加速代理（专为夸克 / UC / 阿里云盘 / 115 / 123 / Alist 直链大文件设计）：
 * - 解决单线程直连被网盘按连接限速（300KB~1.5MB/s）导致 4K 原画卡顿的问题；
 * - 后台使用 6 线程并发分块拉取（首块 256KB 极速出画，后续每块 1MB，前瞻 10MB 滑动窗口）；
 * - 针对 MKV Cues / MP4 moov 小范围探测直接透传并缓存首尾块，拖动进度条秒取消旧任务瞬间重跑；
 * - ExoPlayer 与 IJKPlayer 双内核通用，且完整保留原始 Cookie / Referer / User-Agent 不丢转义字符。
 */
object LocalNetdiskStreamProxy {
    private const val TAG = "PrismNetdiskProxy"
    const val WORKER_THREADS = 6
    private const val FIRST_CHUNK_BYTES = 256 * 1024L   // 256 KiB fast-start first chunk
    private const val CHUNK_BYTES = 1024 * 1024L        // 1 MiB steady chunk
    private const val PREFETCH_WINDOW = 10              // 10 chunks (~10 MiB) sliding read-ahead
    private const val MAX_CACHE_CHUNKS_PER_TARGET = 6   // ~6 MiB tiny hot cache (chunk 0 + tail)
    private const val MAX_REGISTERED_TARGETS = 24
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private data class ProbeMeta(
        val totalLength: Long,
        val contentType: String,
        val acceptsRanges: Boolean
    )

    private class StreamTarget(
        val id: String,
        val url: String,
        val headers: Map<String, String>,
        val createdAtMs: Long = System.currentTimeMillis()
    ) {
        @Volatile
        var meta: ProbeMeta? = null
        val probeLock = Any()
        val hotChunks = ConcurrentHashMap<Long, ByteArray>()

        fun putHotChunk(offset: Long, data: ByteArray) {
            if (data.size > CHUNK_BYTES.toInt()) return
            if (hotChunks.size >= MAX_CACHE_CHUNKS_PER_TARGET && !hotChunks.containsKey(offset)) {
                // Keep offset 0 (file header / moov) whenever possible
                val victim = hotChunks.keys.firstOrNull { it != 0L } ?: return
                hotChunks.remove(victim)
            }
            hotChunks[offset] = data
        }
    }

    @Volatile
    private var listeningPort = -1
    private val serverLock = Any()

    private val targets = ConcurrentHashMap<String, StreamTarget>()
    private val clientPool = Executors.newCachedThreadPool { r ->
        Thread(r, "NetdiskProxy-Client").apply { isDaemon = true }
    }
    private val workerPool = Executors.newFixedThreadPool(WORKER_THREADS * 2) { r ->
        Thread(r, "NetdiskProxy-Worker").apply { isDaemon = true }
    }

    private val okHttp: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 48
                maxRequestsPerHost = 16
            }
        )
        .connectionPool(ConnectionPool(16, 60, TimeUnit.SECONDS))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    // Live telemetry for buffering HUD
    private val activeStreams = AtomicInteger(0)
    private val totalBytesDownloaded = AtomicLong(0L)
    @Volatile
    private var lastSampleTs = System.currentTimeMillis()
    @Volatile
    private var lastSampleBytes = 0L
    @Volatile
    private var cachedSpeedBps = 0.0

    fun isActivelyAccelerating(): Boolean = activeStreams.get() > 0

    fun currentSpeedBytesPerSec(): Double {
        val now = System.currentTimeMillis()
        val dt = now - lastSampleTs
        if (dt >= 400L) {
            val cur = totalBytesDownloaded.get()
            val delta = (cur - lastSampleBytes).coerceAtLeast(0L)
            cachedSpeedBps = (delta * 1000.0) / dt.coerceAtLeast(1L)
            lastSampleBytes = cur
            lastSampleTs = now
        }
        return cachedSpeedBps
    }

    fun isProxyUrl(url: String?): Boolean {
        val p = listeningPort
        return p > 0 && !url.isNullOrBlank() && url.startsWith("http://127.0.0.1:$p/stream/")
    }

    private fun ensureStarted(): Int {
        if (listeningPort > 0) return listeningPort
        synchronized(serverLock) {
            if (listeningPort > 0) return listeningPort
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            val port = server.localPort
            listeningPort = port
            Log.i(TAG, "Multi-thread netdisk proxy listening on 127.0.0.1:$port (workers=$WORKER_THREADS)")
            thread(name = "PrismNetdiskProxyAccept", isDaemon = true) {
                while (true) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    clientPool.execute { handleClient(client) }
                }
            }
            return port
        }
    }

    /**
     * 将网盘/云盘直链包装为本地多线程并发加速地址。
     * 注意：HLS (.m3u8) 切片流本身已走 CDN 分片且含相对路径重写，直接返回原链接不经过本代理。
     */
    fun wrapIfDirectNetdiskStream(
        cleanUrl: String,
        headers: Map<String, String>
    ): String {
        val trimmed = cleanUrl.trim()
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("http://127.0.0.1")) return trimmed
        val lower = trimmed.lowercase()
        if (lower.contains(".m3u8") || lower.contains("/m3u8?") || lower.contains("format=m3u8") || lower.contains("hls")) {
            return trimmed
        }
        val port = runCatching { ensureStarted() }.getOrElse { return trimmed }

        val extSuffix = trimmed.substringBefore('?').substringBefore('#')
            .substringAfterLast('/', "")
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it in setOf("mp4", "mkv", "ts", "mov", "avi", "flv", "webm") }
            ?.let { "/video.$it" }
            .orEmpty()

        // Reuse existing target for identical URL + headers so ExoPlayer/IJK retries keep probe metadata & hot chunks
        val existing = targets.values.firstOrNull { it.url == trimmed && it.headers == headers }
        if (existing != null) {
            return "http://127.0.0.1:$port/stream/${existing.id}$extSuffix"
        }

        if (targets.size >= MAX_REGISTERED_TARGETS) {
            targets.values.minByOrNull { it.createdAtMs }?.let { targets.remove(it.id) }
        }
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        targets[id] = StreamTarget(id = id, url = trimmed, headers = HashMap(headers))
        return "http://127.0.0.1:$port/stream/$id$extSuffix"
    }

    private fun buildUpstreamRequest(
        target: StreamTarget,
        rangeStart: Long? = null,
        rangeEnd: Long? = null
    ): Request {
        val b = Request.Builder().url(target.url)
        var hasUa = false
        target.headers.forEach { (k, v) ->
            if (k.equals("Range", ignoreCase = true) || k.equals("Host", ignoreCase = true)) return@forEach
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            b.header(k, v)
        }
        if (!hasUa) b.header("User-Agent", DEFAULT_UA)
        if (rangeStart != null) {
            val rangeVal = if (rangeEnd != null && rangeEnd >= rangeStart) {
                "bytes=$rangeStart-$rangeEnd"
            } else {
                "bytes=$rangeStart-"
            }
            b.header("Range", rangeVal)
        }
        return b.build()
    }

    private fun ensureProbed(target: StreamTarget): ProbeMeta? {
        target.meta?.let { return it }
        synchronized(target.probeLock) {
            target.meta?.let { return it }
            // Use GET Range: bytes=0-0 (more compatible than HEAD across Quark/UC/Aliyun/115 OSS nodes)
            val req = buildUpstreamRequest(target, 0L, 0L)
            return runCatching {
                okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        Log.w(TAG, "Probe failed HTTP ${resp.code} for ${target.url.take(80)}")
                        return@use null
                    }
                    val contentType = resp.header("Content-Type")?.takeIf { it.isNotBlank() }
                        ?: "application/octet-stream"
                    val isPlaylist = contentType.contains("mpegurl", ignoreCase = true) ||
                        contentType.contains("m3u8", ignoreCase = true)
                    val contentRange = resp.header("Content-Range")
                    val totalFromRange = contentRange?.substringAfter('/', "")?.trim()?.toLongOrNull()
                    val acceptsRanges = !isPlaylist && (
                        resp.code == 206 ||
                            resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                        )
                    val totalLen = when {
                        totalFromRange != null && totalFromRange > 0L -> totalFromRange
                        resp.code == 200 -> resp.body?.contentLength()?.takeIf { it > 0L } ?: -1L
                        else -> -1L
                    }
                    ProbeMeta(
                        totalLength = totalLen,
                        contentType = contentType,
                        acceptsRanges = acceptsRanges && totalLen > 0L
                    ).also { target.meta = it }
                }
            }.getOrNull()
        }
    }

    private fun parseRangeHeader(rawHeader: String?, totalLen: Long): Pair<Long, Long>? {
        if (totalLen <= 0L) return null
        if (rawHeader.isNullOrBlank()) return 0L to (totalLen - 1L)
        val spec = rawHeader.trim().removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return 0L to (totalLen - 1L)
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        return if (startStr.isEmpty()) {
            // Suffix range: bytes=-500
            val suffix = endStr.toLongOrNull()?.coerceAtLeast(1L) ?: return null
            val s = (totalLen - suffix).coerceAtLeast(0L)
            s to (totalLen - 1L)
        } else {
            val s = startStr.toLongOrNull() ?: return null
            if (s < 0L || s >= totalLen) return null
            val e = endStr.toLongOrNull()?.coerceAtMost(totalLen - 1L) ?: (totalLen - 1L)
            if (e < s) return null
            s to e
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching {
                s.tcpNoDelay = true
                s.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')
                var rangeHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    }
                }

                val id = path.removePrefix("/stream/").substringBefore('/').trim()
                val target = targets[id]
                if (target == null) {
                    writeSimpleError(s, 404, "Not Found")
                    return
                }

                val meta = ensureProbed(target)
                if (meta == null) {
                    // Fallback: single-connection transparent pass-through (lets player see real upstream HTTP error e.g. 403)
                    passThroughSingle(s, method, target, rangeHeader)
                    return
                }

                if (method == "HEAD") {
                    val hdr = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: ${meta.contentType}\r\n")
                        if (meta.totalLength > 0L) append("Content-Length: ${meta.totalLength}\r\n")
                        if (meta.acceptsRanges) append("Accept-Ranges: bytes\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    s.getOutputStream().write(hdr.toByteArray())
                    s.getOutputStream().flush()
                    return
                }

                if (!meta.acceptsRanges || meta.totalLength <= CHUNK_BYTES) {
                    passThroughSingle(s, method, target, rangeHeader)
                    return
                }

                val parsedRange = parseRangeHeader(rangeHeader, meta.totalLength)
                if (parsedRange == null) {
                    val hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */${meta.totalLength}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(hdr.toByteArray())
                    s.getOutputStream().flush()
                    return
                }

                val (reqStart, reqEnd) = parsedRange
                val reqLen = reqEnd - reqStart + 1L

                // Tiny metadata probes (e.g. MKV Cues / MP4 moov atom <= 1 MiB) stay ultra-lightweight
                if (reqLen <= CHUNK_BYTES) {
                    serveSmallRange(s, target, meta, reqStart, reqEnd, !rangeHeader.isNullOrBlank())
                    return
                }

                serveMultiThreaded(s, target, meta, reqStart, reqEnd, !rangeHeader.isNullOrBlank(), rangeHeader)
            }.onFailure { err ->
                if (err !is IOException) {
                    Log.w(TAG, "Client handler error: ${err.message}")
                }
            }
        }
    }

    private fun writeSimpleError(socket: Socket, code: Int, reason: String) {
        val body = reason.toByteArray()
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            val out = socket.getOutputStream()
            out.write(hdr.toByteArray())
            out.write(body)
            out.flush()
        }
    }

    private fun passThroughSingle(
        socket: Socket,
        method: String,
        target: StreamTarget,
        rangeHeader: String?
    ) {
        val reqBuilder = buildUpstreamRequest(target).newBuilder()
        if (!rangeHeader.isNullOrBlank()) reqBuilder.header("Range", rangeHeader)
        if (method == "HEAD") reqBuilder.head()
        okHttp.newCall(reqBuilder.build()).execute().use { resp ->
            val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
            val statusLine = "HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n"
            val hdr = buildString {
                append(statusLine)
                resp.header("Content-Type")?.let { append("Content-Type: $it\r\n") }
                resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray())
            if (method != "HEAD") {
                val input = resp.body?.byteStream()
                if (input != null) {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        totalBytesDownloaded.addAndGet(n.toLong())
                        out.write(buf, 0, n)
                    }
                }
            }
            out.flush()
        }
    }

    private fun serveSmallRange(
        socket: Socket,
        target: StreamTarget,
        meta: ProbeMeta,
        reqStart: Long,
        reqEnd: Long,
        isPartial: Boolean
    ) {
        val data = fetchRangeWithRetry(target, reqStart, reqEnd, AtomicBoolean(false), null)
            ?: run {
                writeSimpleError(socket, 502, "Upstream Error")
                return
            }
        val out = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        val status = if (isPartial) "206 Partial Content" else "200 OK"
        val hdr = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: ${meta.contentType}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ${data.size}\r\n")
            if (isPartial) append("Content-Range: bytes $reqStart-${reqStart + data.size - 1}/${meta.totalLength}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(hdr.toByteArray())
        out.write(data)
        out.flush()
    }

    /**
     * 核心多线程滑动窗口分块流式传输：
     * - 首块 256KB 快速交付首帧，其余每块 1MB；
     * - 同时保持最多 WORKER_THREADS (6) 条并发上游下载连接，前瞻缓冲 PREFETCH_WINDOW (10) 块；
     * - 播放器一旦 Seek 或关闭，立刻取消所有在途 Call，零带宽浪费。
     */
    private fun serveMultiThreaded(
        socket: Socket,
        target: StreamTarget,
        meta: ProbeMeta,
        reqStart: Long,
        reqEnd: Long,
        isPartial: Boolean,
        rawRangeHeader: String?
    ) {
        activeStreams.incrementAndGet()
        val cancelled = AtomicBoolean(false)
        val inFlightCalls = CopyOnWriteArrayList<Call>()

        val pending = ArrayDeque<CompletableFuture<ByteArray?>>(PREFETCH_WINDOW + 2)
        val workerSem = Semaphore(WORKER_THREADS)
        var nextCursor = reqStart
        var isFirstChunk = true

        fun submitNextChunks() {
            while (!cancelled.get() && nextCursor <= reqEnd && pending.size < PREFETCH_WINDOW) {
                val step = if (isFirstChunk) FIRST_CHUNK_BYTES else CHUNK_BYTES
                val cStart = nextCursor
                val cEnd = (cStart + step - 1L).coerceAtMost(reqEnd)
                nextCursor = cEnd + 1L
                isFirstChunk = false
                val expectedLen = (cEnd - cStart + 1L).toInt()
                val hot = target.hotChunks[cStart]?.takeIf { it.size == expectedLen }
                if (hot != null) {
                    pending.addLast(CompletableFuture.completedFuture(hot))
                    continue
                }
                val fut = CompletableFuture<ByteArray?>()
                pending.addLast(fut)
                workerPool.execute {
                    if (cancelled.get()) {
                        fut.complete(null)
                        return@execute
                    }
                    try {
                        workerSem.acquire()
                        if (cancelled.get()) {
                            fut.complete(null)
                            return@execute
                        }
                        val bytes = fetchRangeWithRetry(target, cStart, cEnd, cancelled, inFlightCalls)
                        if (bytes != null && (cStart == 0L || cEnd == meta.totalLength - 1L)) {
                            target.putHotChunk(cStart, bytes)
                        }
                        fut.complete(bytes)
                    } catch (_: InterruptedException) {
                        fut.complete(null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Chunk worker failed [$cStart-$cEnd]: ${e.message}")
                        fut.complete(null)
                    } finally {
                        workerSem.release()
                    }
                }
            }
        }

        try {
            // Kick off initial 6 parallel workers immediately!
            submitNextChunks()

            // Wait for the fast 256KB first chunk before sending 206 headers; if multi-thread fails (e.g. CDN rejects 6 concurrent connections),
            // cancel parallel workers and seamlessly fall back to single-connection pass-through on the same socket!
            val firstFuture = pending.removeFirstOrNull() ?: return
            val firstBytes = runCatching { firstFuture.get(20, TimeUnit.SECONDS) }.getOrNull()
            if (firstBytes == null || firstBytes.isEmpty()) {
                cancelled.set(true)
                inFlightCalls.forEach { runCatching { it.cancel() } }
                inFlightCalls.clear()
                Log.w(TAG, "Multi-thread first chunk failed, falling back to single-thread pass-through")
                passThroughSingle(socket, "GET", target, rawRangeHeader)
                return
            }

            val out = BufferedOutputStream(socket.getOutputStream(), 128 * 1024)
            val totalReqLen = reqEnd - reqStart + 1L
            val status = if (isPartial) "206 Partial Content" else "200 OK"
            val hdr = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: ${meta.contentType}\r\n")
                append("Accept-Ranges: bytes\r\n")
                append("Content-Length: $totalReqLen\r\n")
                if (isPartial) append("Content-Range: bytes $reqStart-$reqEnd/${meta.totalLength}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(hdr.toByteArray())
            out.write(firstBytes)
            out.flush()
            submitNextChunks()

            while (!cancelled.get() && pending.isNotEmpty()) {
                val fut = pending.removeFirst()
                val chunkBytes = fut.get(30, TimeUnit.SECONDS) ?: break
                out.write(chunkBytes)
                submitNextChunks()
            }
            out.flush()
        } catch (_: IOException) {
            // Normal when ExoPlayer / IJK seeks or closes playback
        } catch (e: Exception) {
            Log.w(TAG, "Multi-thread stream stopped: ${e.message}")
        } finally {
            cancelled.set(true)
            inFlightCalls.forEach { runCatching { it.cancel() } }
            inFlightCalls.clear()
            activeStreams.decrementAndGet()
        }
    }

    private fun fetchRangeWithRetry(
        target: StreamTarget,
        start: Long,
        end: Long,
        cancelled: AtomicBoolean,
        inFlightCalls: CopyOnWriteArrayList<Call>?
    ): ByteArray? {
        val expected = (end - start + 1L).toInt()
        for (attempt in 0..2) {
            if (cancelled.get()) return null
            val call = okHttp.newCall(buildUpstreamRequest(target, start, end))
            inFlightCalls?.add(call)
            try {
                call.execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        // Signed URL expired — abort fast so player auto-refreshes netdisk link
                        return null
                    }
                    if (resp.code == 206 || (resp.code == 200 && start == 0L)) {
                        val input = resp.body?.byteStream() ?: return@use
                        val buf = ByteArray(expected)
                        var offset = 0
                        while (offset < expected && !cancelled.get()) {
                            val n = input.read(buf, offset, expected - offset)
                            if (n <= 0) break
                            offset += n
                            totalBytesDownloaded.addAndGet(n.toLong())
                        }
                        if (cancelled.get()) return null
                        if (offset > 0) {
                            return if (offset == expected) buf else buf.copyOf(offset)
                        }
                    }
                }
            } catch (_: IOException) {
                if (cancelled.get()) return null
            } finally {
                inFlightCalls?.remove(call)
            }
            if (attempt < 2 && !cancelled.get()) {
                runCatching { Thread.sleep(220L * (attempt + 1)) }
            }
        }
        return null
    }
}
