package com.cinedeck.app.bridge

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class CloudDriveProtocol(val id: String, val label: String) {
    ALIST("alist", "Alist / OpenList"),
    WEBDAV("webdav", "标准 WebDAV");

    companion object {
        fun fromId(id: String?): CloudDriveProtocol =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ALIST
    }
}

data class CloudMountConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val protocol: CloudDriveProtocol = CloudDriveProtocol.ALIST,
    val username: String = "",
    val password: String = "",
    val rootPath: String = "/",
    val dirPassword: String = "",
    val note: String = ""
)

data class CloudDriveEntry(
    val name: String,
    val fullPath: String,
    val isDir: Boolean,
    val sizeBytes: Long = 0L,
    val thumbUrl: String = "",
    val sign: String = "",
    val modified: String = "",
    val directUrl: String = ""
) {
    val isVideo: Boolean
        get() = !isDir && CloudDriveRepository.isVideoFileName(name)

    val isSubtitle: Boolean
        get() = !isDir && CloudDriveRepository.isSubtitleFileName(name)

    val qualityBadge: String
        get() = CloudDriveRepository.detectQualityBadge(name)

    val sizeText: String
        get() = CloudDriveRepository.formatFileSize(sizeBytes)
}

data class CloudBrowseResult(
    val entries: List<CloudDriveEntry> = emptyList(),
    val errorMessage: String? = null,
    val latencyMs: Int = 0,
    val page: Int = 1,
    val total: Int = entries.size,
    val hasMore: Boolean = false
)

data class CloudTestResult(
    val ok: Boolean,
    val message: String,
    val latencyMs: Int = 0,
    val itemCount: Int = 0
)

data class ResolvedCloudStream(
    val playableRawUrl: String,
    val subtitleUrl: String? = null
)

data class CloudWatchProgress(
    val posSec: Long,
    val durSec: Long,
    val updatedAt: Long
) {
    val percent: Int
        get() = if (durSec > 0L) ((posSec * 100L) / durSec).toInt().coerceIn(0, 100) else 0
}

/**
 * Alist / OpenList (v3 API) + 标准 WebDAV (RFC 4918) 4K 原画直连引擎：
 * - Alist / OpenList 模式：自动登录缓存 JWT、分页目录浏览（>200 条触底续加载）、目录缓存、全盘搜片、目录访问密码、按需解析 302 原画直链 + 同目录外挂字幕
 * - 标准 WebDAV 模式：原生 XML PROPFIND 解析，支持群晖 / 飞牛 / 极空间 NAS 与 Alist /dav，自动附带 Basic Auth 请求头
 * - 独立网盘断点续播记录（按 mountId + 文件路径持久化，不混入普通点播历史）
 */
object CloudDriveRepository {
    private const val TAG = "CloudDriveRepo"
    private const val PREFS_NAME = "prismcine_prefs"
    private const val KEY_MOUNTS = "cloud_drive_mounts_v1"
    private const val KEY_ACTIVE_MOUNT_ID = "cloud_drive_active_mount_id"
    private const val KEY_PROGRESS = "cloud_drive_progress_v1"
    private const val DIR_CACHE_TTL_MS = 120_000L
    private const val ALIST_PAGE_SIZE = 200
    const val ALIST_SCHEME = "alist://"

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val XML_MEDIA_TYPE = "application/xml; charset=utf-8".toMediaType()

    private val VIDEO_EXTS = setOf(
        "mkv", "mp4", "m3u8", "ts", "m2ts", "avi", "mov", "webm", "flv", "wmv", "rmvb", "mpg", "mpeg", "iso"
    )
    private val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")
    private val NATURAL_TOKEN_RE = Regex("""(\d+|\D+)""")

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // mountId -> cached Alist JWT token
    private val tokenCache = ConcurrentHashMap<String, String>()

    // "${mountId}|${path}" -> cached page-1 browse result
    private data class CachedDir(val result: CloudBrowseResult, val cachedAtMs: Long)
    private val dirCache = ConcurrentHashMap<String, CachedDir>()

    // Reactive revision counter incremented on every mount save so UI never races TvAppShell on QR push
    private val _mountsRevision = MutableStateFlow(0)
    val mountsRevision = _mountsRevision.asStateFlow()

    val defaultMounts: List<CloudMountConfig> = listOf(
        CloudMountConfig(
            id = "preset_ecve_4k",
            name = "ECVE 公开 4K 库",
            baseUrl = "https://pan.ecve.cn",
            protocol = CloudDriveProtocol.ALIST,
            rootPath = "/",
            note = "开箱即用公开 Alist · 支持全盘搜索与真 4K HEVC 直链（也可点击右上角添加自家小雅/OpenList/NAS）"
        )
    )

    fun isCloudStreamUrl(url: String?): Boolean =
        url?.trim()?.startsWith(ALIST_SCHEME, ignoreCase = true) == true

    fun isVideoFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTS
    }

    fun isSubtitleFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in SUBTITLE_EXTS
    }

    fun detectQualityBadge(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.contains("2160p") || lower.contains("4k") || lower.contains("uhd") -> {
                if (lower.contains("dv") || lower.contains("dovi") || lower.contains("杜比")) "4K·杜比"
                else if (lower.contains("hdr")) "4K·HDR"
                else "4K"
            }
            lower.contains("1440p") || lower.contains("2k") -> "2K"
            lower.contains("1080p") || lower.contains("bluray") || lower.contains("remux") || lower.contains("蓝光") -> "1080P"
            lower.contains("720p") -> "720P"
            else -> ""
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun cleanDisplayTitle(fileName: String): String {
        val stem = fileName.substringBeforeLast('.')
        return stem
            .replace(Regex("""\[[^\]]{1,24}\]"""), " ")
            .replace('.', ' ')
            .replace('_', ' ')
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank { fileName }
    }

    private fun naturalCompare(a: String, b: String): Int {
        val ta = NATURAL_TOKEN_RE.findAll(a.lowercase()).map { it.value }.toList()
        val tb = NATURAL_TOKEN_RE.findAll(b.lowercase()).map { it.value }.toList()
        val n = minOf(ta.size, tb.size)
        for (i in 0 until n) {
            val xa = ta[i]
            val xb = tb[i]
            val na = xa.toLongOrNull()
            val nb = xb.toLongOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else xa.compareTo(xb)
            if (cmp != 0) return cmp
        }
        return ta.size.compareTo(tb.size)
    }

    fun clearDirCache(mountId: String? = null) {
        if (mountId == null) {
            dirCache.clear()
        } else {
            val prefix = "$mountId|"
            dirCache.keys.filter { it.startsWith(prefix) }.forEach { dirCache.remove(it) }
        }
    }

    fun loadMounts(context: Context): List<CloudMountConfig> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MOUNTS, null)
        if (raw.isNullOrBlank()) return defaultMounts
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<CloudMountConfig>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("baseUrl").trim()
                if (url.isBlank()) continue
                list.add(
                    CloudMountConfig(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                        name = o.optString("name").ifBlank { url },
                        baseUrl = url,
                        protocol = CloudDriveProtocol.fromId(o.optString("protocol")),
                        username = o.optString("username"),
                        password = o.optString("password"),
                        rootPath = o.optString("rootPath").ifBlank { "/" },
                        dirPassword = o.optString("dirPassword"),
                        note = o.optString("note")
                    )
                )
            }
            if (list.isEmpty()) defaultMounts else list
        }.getOrDefault(defaultMounts)
    }

    fun saveMounts(context: Context, mounts: List<CloudMountConfig>) {
        val arr = JSONArray()
        mounts.forEach { m ->
            arr.put(
                JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("baseUrl", normalizeBaseUrl(m.baseUrl))
                    put("protocol", m.protocol.id)
                    put("username", m.username)
                    put("password", m.password)
                    put("rootPath", normalizePath(m.rootPath))
                    put("dirPassword", m.dirPassword)
                    put("note", m.note)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MOUNTS, arr.toString())
            .apply()
        _mountsRevision.value += 1
    }

    fun upsertMount(context: Context, mount: CloudMountConfig): List<CloudMountConfig> {
        val normalized = mount.copy(
            id = mount.id.ifBlank { UUID.randomUUID().toString() },
            name = mount.name.trim().ifBlank { normalizeBaseUrl(mount.baseUrl) },
            baseUrl = normalizeBaseUrl(mount.baseUrl),
            rootPath = normalizePath(mount.rootPath)
        )
        tokenCache.remove(normalized.id)
        clearDirCache(normalized.id)
        val current = loadMounts(context).toMutableList()
        val idx = current.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) current[idx] = normalized else current.add(0, normalized)
        saveActiveMountId(context, normalized.id)
        saveMounts(context, current)
        return current
    }

    fun deleteMount(context: Context, mountId: String): List<CloudMountConfig> {
        tokenCache.remove(mountId)
        clearDirCache(mountId)
        val current = loadMounts(context).filterNot { it.id == mountId }
        val finalList = if (current.isEmpty()) defaultMounts else current
        saveMounts(context, finalList)
        return finalList
    }

    fun getActiveMountId(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_MOUNT_ID, null)

    fun saveActiveMountId(context: Context, mountId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_MOUNT_ID, mountId)
            .apply()
    }

    // ==================== 独立网盘断点续播记录 ====================

    fun extractCloudProgressKey(siteKey: String, streamUrl: String): Pair<String, String>? {
        val raw = streamUrl.trim()
        if (NetdiskPanRepository.isPanStreamUrl(raw)) {
            val parts = raw.substring(NetdiskPanRepository.PAN_SCHEME.length).split("|")
            val provId = parts.getOrNull(0)?.trim().orEmpty()
            val pwdId = parts.getOrNull(1)?.trim().orEmpty()
            val fid = parts.getOrNull(3)?.trim().orEmpty()
            if (provId.isNotBlank() && pwdId.isNotBlank() && fid.isNotBlank()) {
                return "pan_$provId" to "/$pwdId/$fid"
            }
        }
        if (isCloudStreamUrl(raw)) {
            val parts = raw.substring(ALIST_SCHEME.length).split("|")
            val mountId = parts.getOrNull(0)?.trim().orEmpty()
            val encPath = parts.getOrNull(1)?.trim().orEmpty()
            if (mountId.isNotBlank() && encPath.isNotBlank()) {
                val fullPath = normalizePath(
                    runCatching { URLDecoder.decode(encPath, "UTF-8") }.getOrDefault(encPath)
                )
                return mountId to fullPath
            }
        }
        val mountId = siteKey.removePrefix("cloud_").trim()
        if (mountId.isNotBlank() && raw.contains("|CloudPath=")) {
            val encPath = raw.substringAfter("|CloudPath=").substringBefore("|")
            if (encPath.isNotBlank()) {
                val fullPath = normalizePath(
                    runCatching { URLDecoder.decode(encPath, "UTF-8") }.getOrDefault(encPath)
                )
                return mountId to fullPath
            }
        }
        return null
    }

    private fun readProgressRoot(context: Context): JSONObject {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROGRESS, null)
        if (raw.isNullOrBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    fun saveCloudProgress(
        context: Context,
        siteKey: String,
        streamUrl: String,
        posSec: Long,
        durSec: Long
    ) {
        if (posSec < 5L && durSec <= 0L) return
        val (mountId, fullPath) = extractCloudProgressKey(siteKey, streamUrl) ?: return
        val key = "$mountId|$fullPath"
        runCatching {
            val root = readProgressRoot(context)
            root.put(
                key,
                JSONObject().apply {
                    put("pos", posSec.coerceAtLeast(0L))
                    put("dur", durSec.coerceAtLeast(0L))
                    put("at", System.currentTimeMillis())
                }
            )
            // Keep latest 200 records so SharedPreferences stays tiny
            if (root.length() > 200) {
                val all = mutableListOf<Pair<String, Long>>()
                val it = root.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    all.add(k to (root.optJSONObject(k)?.optLong("at", 0L) ?: 0L))
                }
                all.sortedBy { it.second }.take(root.length() - 200).forEach { (oldK, _) ->
                    root.remove(oldK)
                }
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PROGRESS, root.toString())
                .apply()
        }
    }

    fun getCloudProgressSec(context: Context, siteKey: String, streamUrl: String): Long {
        val (mountId, fullPath) = extractCloudProgressKey(siteKey, streamUrl) ?: return 0L
        val obj = readProgressRoot(context).optJSONObject("$mountId|$fullPath") ?: return 0L
        val pos = obj.optLong("pos", 0L)
        val dur = obj.optLong("dur", 0L)
        // If already finished (> 96% and within last 30s), restart cleanly from 0
        if (dur > 60L && pos >= dur - 30L) return 0L
        return pos.coerceAtLeast(0L)
    }

    fun loadMountProgressMap(context: Context, mountId: String): Map<String, CloudWatchProgress> {
        val root = readProgressRoot(context)
        val prefix = "$mountId|"
        val out = mutableMapOf<String, CloudWatchProgress>()
        val it = root.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k.startsWith(prefix)) {
                val obj = root.optJSONObject(k) ?: continue
                val path = k.substring(prefix.length)
                out[path] = CloudWatchProgress(
                    posSec = obj.optLong("pos", 0L),
                    durSec = obj.optLong("dur", 0L),
                    updatedAt = obj.optLong("at", 0L)
                )
            }
        }
        return out
    }

    // ==================== URL & 路径工具 ====================

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    fun normalizePath(raw: String): String {
        val clean = raw.trim().replace('\\', '/')
        if (clean.isBlank() || clean == "/") return "/"
        val withLead = if (clean.startsWith("/")) clean else "/$clean"
        return withLead.trimEnd('/').ifBlank { "/" }
    }

    fun joinPath(parent: String, child: String): String {
        val p = normalizePath(parent)
        val c = child.trim().trim('/')
        if (c.isEmpty()) return p
        return if (p == "/") "/$c" else "$p/$c"
    }

    fun parentPath(path: String): String {
        val p = normalizePath(path)
        if (p == "/") return "/"
        val idx = p.lastIndexOf('/')
        return if (idx <= 0) "/" else p.substring(0, idx)
    }

    private fun encodePathSegments(path: String): String {
        val clean = normalizePath(path)
        if (clean == "/") return "/"
        return clean.split('/')
            .joinToString("/") { seg ->
                if (seg.isEmpty()) ""
                else URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            }
    }

    private fun basicAuthHeader(username: String, password: String): String? {
        if (username.isBlank() && password.isBlank()) return null
        val creds = "$username:$password"
        val encoded = Base64.encodeToString(creds.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }

    private fun ensureAlistToken(mount: CloudMountConfig, forceRefresh: Boolean = false): String? {
        if (mount.username.isBlank() && mount.password.isBlank()) return null
        // Allow user to paste a raw Alist JWT token directly in password field with blank username
        if (mount.username.isBlank() && mount.password.length > 24) {
            return mount.password.trim()
        }
        if (!forceRefresh) {
            tokenCache[mount.id]?.let { return it }
        }
        val base = normalizeBaseUrl(mount.baseUrl)
        val payload = JSONObject().apply {
            put("username", mount.username.trim())
            put("password", mount.password)
        }.toString()
        val req = Request.Builder()
            .url("$base/api/auth/login")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "PrismCine/1.0")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (json.optInt("code", -1) == 200) {
                    val tk = json.optJSONObject("data")?.optString("token").orEmpty()
                    if (tk.isNotBlank()) {
                        tokenCache[mount.id] = tk
                        tk
                    } else null
                } else null
            }
        }.getOrNull()
    }

    /** 测试连接：返回是否成功、延迟和根目录条目数 */
    suspend fun testConnection(mount: CloudMountConfig): CloudTestResult = withContext(Dispatchers.IO) {
        val normalized = mount.copy(
            baseUrl = normalizeBaseUrl(mount.baseUrl),
            rootPath = normalizePath(mount.rootPath)
        )
        if (normalized.baseUrl.isBlank()) {
            return@withContext CloudTestResult(false, "请先填写服务器地址")
        }
        val res = listDirectory(normalized, normalized.rootPath, page = 1, forceRefresh = true)
        if (res.errorMessage != null) {
            CloudTestResult(false, res.errorMessage, res.latencyMs, 0)
        } else {
            val dirCnt = res.entries.count { it.isDir }
            val vidCnt = res.entries.count { it.isVideo }
            CloudTestResult(
                ok = true,
                message = "连接成功 · ${res.latencyMs}ms · $dirCnt 个目录 / $vidCnt 个视频",
                latencyMs = res.latencyMs,
                itemCount = res.entries.size
            )
        }
    }

    /** 列出目录内容（支持 Alist/OpenList v3 分页 API、目录缓存与标准 WebDAV PROPFIND） */
    suspend fun listDirectory(
        mount: CloudMountConfig,
        path: String,
        page: Int = 1,
        forceRefresh: Boolean = false
    ): CloudBrowseResult = withContext(Dispatchers.IO) {
        val cleanPath = normalizePath(path)
        val cacheKey = "${mount.id}|$cleanPath"
        if (page == 1 && !forceRefresh && mount.id.isNotBlank()) {
            val cached = dirCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.cachedAtMs < DIR_CACHE_TTL_MS) {
                return@withContext cached.result
            }
        }
        val t0 = System.currentTimeMillis()
        val result = when (mount.protocol) {
            CloudDriveProtocol.ALIST -> listAlistDirectory(mount, cleanPath, page, t0)
            CloudDriveProtocol.WEBDAV -> listWebDavDirectory(mount, cleanPath, t0)
        }
        if (page == 1 && result.errorMessage == null && mount.id.isNotBlank()) {
            dirCache[cacheKey] = CachedDir(result, System.currentTimeMillis())
        }
        result
    }

    private fun listAlistDirectory(
        mount: CloudMountConfig,
        path: String,
        page: Int,
        startMs: Long,
        retriedAuth: Boolean = false
    ): CloudBrowseResult {
        val base = normalizeBaseUrl(mount.baseUrl)
        if (base.isBlank()) return CloudBrowseResult(errorMessage = "未配置 Alist 地址")
        val token = ensureAlistToken(mount, forceRefresh = retriedAuth)
        val bodyJson = JSONObject().apply {
            put("path", path)
            put("password", mount.dirPassword)
            put("page", page.coerceAtLeast(1))
            put("per_page", ALIST_PAGE_SIZE)
            put("refresh", false)
        }.toString()

        val reqBuilder = Request.Builder()
            .url("$base/api/fs/list")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "PrismCine/1.0")
        if (!token.isNullOrBlank()) {
            reqBuilder.header("Authorization", token)
        }

        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val elapsed = (System.currentTimeMillis() - startMs).toInt()
                if (!resp.isSuccessful) {
                    return CloudBrowseResult(
                        errorMessage = "Alist 返回 HTTP ${resp.code}（请检查地址是否带多余后缀）",
                        latencyMs = elapsed
                    )
                }
                val raw = resp.body?.string().orEmpty()
                val json = JSONObject(raw)
                val code = json.optInt("code", -1)
                if (code == 401 && !retriedAuth && mount.username.isNotBlank()) {
                    return listAlistDirectory(mount, path, page, startMs, retriedAuth = true)
                }
                if (code != 200) {
                    val msg = json.optString("message").ifBlank { "错误码 $code" }
                    return CloudBrowseResult(errorMessage = "Alist 提示：$msg", latencyMs = elapsed)
                }
                val dataObj = json.optJSONObject("data")
                val total = dataObj?.optInt("total", 0) ?: 0
                val content = dataObj?.optJSONArray("content") ?: JSONArray()
                val list = mutableListOf<CloudDriveEntry>()
                for (i in 0 until content.length()) {
                    val o = content.optJSONObject(i) ?: continue
                    val name = o.optString("name").trim()
                    if (name.isBlank()) continue
                    val isDir = o.optBoolean("is_dir", false)
                    val fullPath = joinPath(path, name)
                    val thumb = o.optString("thumb").trim().let { t ->
                        when {
                            t.isBlank() -> ""
                            t.startsWith("http://", true) || t.startsWith("https://", true) -> t
                            t.startsWith("//") -> "https:$t"
                            t.startsWith("/") -> "$base$t"
                            else -> "$base/$t"
                        }
                    }
                    list.add(
                        CloudDriveEntry(
                            name = name,
                            fullPath = fullPath,
                            isDir = isDir,
                            sizeBytes = o.optLong("size", 0L),
                            thumbUrl = thumb,
                            sign = o.optString("sign"),
                            modified = o.optString("modified")
                        )
                    )
                }
                val sorted = list.sortedWith(
                    compareBy<CloudDriveEntry> { !it.isDir }
                        .thenComparator { a, b -> naturalCompare(a.name, b.name) }
                )
                val effectiveTotal = total.coerceAtLeast(sorted.size)
                val hasMore = sorted.isNotEmpty() && (page * ALIST_PAGE_SIZE) < effectiveTotal
                CloudBrowseResult(
                    entries = sorted,
                    latencyMs = elapsed,
                    page = page,
                    total = effectiveTotal,
                    hasMore = hasMore
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Alist list failed: ${e.message}")
            CloudBrowseResult(
                errorMessage = "连接失败：${e.message ?: "请检查网络或地址"}",
                latencyMs = (System.currentTimeMillis() - startMs).toInt()
            )
        }
    }

    /** Alist / OpenList 全盘关键词搜索（/api/fs/search）：优先 scope=0（含片名文件夹+视频），无结果再试 scope=2（纯视频） */
    suspend fun searchAlist(mount: CloudMountConfig, keyword: String, parent: String = "/"): CloudBrowseResult =
        withContext(Dispatchers.IO) {
            val kw = keyword.trim()
            if (kw.isBlank()) return@withContext CloudBrowseResult(errorMessage = "请输入搜索关键词")
            if (mount.protocol != CloudDriveProtocol.ALIST) {
                return@withContext CloudBrowseResult(errorMessage = "标准 WebDAV 不支持服务端全盘搜索，请浏览目录或改用 Alist/OpenList")
            }
            val t0 = System.currentTimeMillis()
            val base = normalizeBaseUrl(mount.baseUrl)
            val token = ensureAlistToken(mount)
            var lastError: String? = null

            for (scopeVal in listOf(0, 2)) {
                val payload = JSONObject().apply {
                    put("parent", normalizePath(parent))
                    put("keywords", kw)
                    put("scope", scopeVal)
                    put("page", 1)
                    put("per_page", 80)
                    put("password", mount.dirPassword)
                }.toString()
                val reqBuilder = Request.Builder()
                    .url("$base/api/fs/search")
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .header("User-Agent", "PrismCine/1.0")
                if (!token.isNullOrBlank()) reqBuilder.header("Authorization", token)

                val attempt = runCatching {
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        val json = JSONObject(raw)
                        val code = json.optInt("code", -1)
                        if (code != 200) {
                            return@use CloudBrowseResult(
                                errorMessage = "搜索未开启或报错：${json.optString("message").ifBlank { "HTTP ${resp.code}" }}",
                                latencyMs = (System.currentTimeMillis() - t0).toInt()
                            )
                        }
                        val arr = json.optJSONObject("data")?.optJSONArray("content") ?: JSONArray()
                        val out = mutableListOf<CloudDriveEntry>()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val name = o.optString("name").trim()
                            val p = o.optString("parent").ifBlank { "/" }
                            val isDir = o.optBoolean("is_dir", false)
                            if (name.isBlank()) continue
                            if (!isDir && !isVideoFileName(name)) continue
                            out.add(
                                CloudDriveEntry(
                                    name = name,
                                    fullPath = joinPath(p, name),
                                    isDir = isDir,
                                    sizeBytes = o.optLong("size", 0L)
                                )
                            )
                        }
                        val sorted = out.sortedWith(
                            compareBy<CloudDriveEntry> { !it.isDir }
                                .thenComparator { a, b -> naturalCompare(a.name, b.name) }
                        )
                        CloudBrowseResult(entries = sorted, latencyMs = (System.currentTimeMillis() - t0).toInt())
                    }
                }.getOrElse { e ->
                    CloudBrowseResult(
                        errorMessage = "搜索请求失败：${e.message}",
                        latencyMs = (System.currentTimeMillis() - t0).toInt()
                    )
                }
                if (attempt.entries.isNotEmpty()) {
                    return@withContext attempt
                }
                if (attempt.errorMessage != null) {
                    lastError = attempt.errorMessage
                }
            }
            CloudBrowseResult(
                entries = emptyList(),
                errorMessage = lastError,
                latencyMs = (System.currentTimeMillis() - t0).toInt()
            )
        }

    /** 标准 WebDAV PROPFIND (Depth: 1) 目录解析 */
    private fun listWebDavDirectory(
        mount: CloudMountConfig,
        path: String,
        startMs: Long
    ): CloudBrowseResult {
        val base = normalizeBaseUrl(mount.baseUrl)
        if (base.isBlank()) return CloudBrowseResult(errorMessage = "未配置 WebDAV 地址")
        val encodedRel = encodePathSegments(path)
        val targetUrl = if (encodedRel == "/") "$base/" else "$base$encodedRel/"
        val auth = basicAuthHeader(mount.username.trim(), mount.password)

        val propfindXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:displayname/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .method("PROPFIND", propfindXml.toRequestBody(XML_MEDIA_TYPE))
            .header("Depth", "1")
            .header("User-Agent", "PrismCine/1.0")
        if (auth != null) reqBuilder.header("Authorization", auth)

        return try {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val elapsed = (System.currentTimeMillis() - startMs).toInt()
                if (resp.code == 401 || resp.code == 403) {
                    return CloudBrowseResult(errorMessage = "WebDAV 鉴权失败（HTTP ${resp.code}），请检查账号密码", latencyMs = elapsed)
                }
                if (resp.code !in 200..299 && resp.code != 207) {
                    return CloudBrowseResult(errorMessage = "WebDAV 返回 HTTP ${resp.code}", latencyMs = elapsed)
                }
                val xml = resp.body?.string().orEmpty()
                val entries = parseWebDavMultiStatus(base, path, xml, auth)
                CloudBrowseResult(entries = entries, latencyMs = elapsed, total = entries.size, hasMore = false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WebDAV PROPFIND failed: ${e.message}")
            CloudBrowseResult(
                errorMessage = "WebDAV 连接失败：${e.message ?: "请检查地址与端口"}",
                latencyMs = (System.currentTimeMillis() - startMs).toInt()
            )
        }
    }

    private fun parseWebDavMultiStatus(
        baseUrl: String,
        currentRelPath: String,
        xml: String,
        authHeader: String?
    ): List<CloudDriveEntry> {
        val baseUri = URI.create(baseUrl)
        val basePath = baseUri.rawPath.orEmpty().trimEnd('/')
        val origin = buildString {
            append(baseUri.scheme).append("://").append(baseUri.host)
            if (baseUri.port > 0) append(":").append(baseUri.port)
        }
        val expectedSelfDecoded = normalizePath(currentRelPath)

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        val out = mutableListOf<CloudDriveEntry>()
        var inResponse = false
        var href = ""
        var displayName = ""
        var isCollection = false
        var contentLength = 0L
        var lastModified = ""
        var currentTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val local = parser.name.orEmpty().substringAfter(':').lowercase()
                    currentTag = local
                    when (local) {
                        "response" -> {
                            inResponse = true
                            href = ""
                            displayName = ""
                            isCollection = false
                            contentLength = 0L
                            lastModified = ""
                        }
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val txt = parser.text.orEmpty().trim()
                        if (txt.isNotEmpty()) {
                            when (currentTag) {
                                "href" -> href += txt
                                "displayname" -> displayName += txt
                                "getcontentlength" -> contentLength = txt.toLongOrNull() ?: contentLength
                                "getlastmodified" -> lastModified = txt
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name.orEmpty().substringAfter(':').lowercase()
                    if (local == "response" && inResponse) {
                        inResponse = false
                        val rawHrefPath = runCatching {
                            if (href.startsWith("http://", true) || href.startsWith("https://", true)) {
                                URI.create(href).rawPath.orEmpty()
                            } else {
                                href.substringBefore('?')
                            }
                        }.getOrDefault(href)

                        val strippedRaw = if (basePath.isNotEmpty() && rawHrefPath.startsWith(basePath)) {
                            rawHrefPath.substring(basePath.length)
                        } else {
                            rawHrefPath
                        }
                        val decodedRel = normalizePath(
                            runCatching { URLDecoder.decode(strippedRaw.replace("+", "%2B"), "UTF-8") }
                                .getOrDefault(strippedRaw)
                        )
                        val isDir = isCollection || rawHrefPath.endsWith("/")
                        if (decodedRel != expectedSelfDecoded && decodedRel != "/") {
                            val name = displayName.trim().ifBlank { decodedRel.substringAfterLast('/') }
                            val absoluteUrl = if (href.startsWith("http://", true) || href.startsWith("https://", true)) {
                                href
                            } else {
                                "$origin${if (rawHrefPath.startsWith("/")) rawHrefPath else "/$rawHrefPath"}"
                            }
                            val playableUrl = if (!isDir && authHeader != null) {
                                "$absoluteUrl|Authorization=$authHeader"
                            } else {
                                absoluteUrl
                            }
                            if (name.isNotBlank()) {
                                out.add(
                                    CloudDriveEntry(
                                        name = name,
                                        fullPath = decodedRel,
                                        isDir = isDir,
                                        sizeBytes = contentLength,
                                        modified = lastModified,
                                        directUrl = playableUrl
                                    )
                                )
                            }
                        }
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }

        return out.sortedWith(
            compareBy<CloudDriveEntry> { !it.isDir }
                .thenComparator { a, b -> naturalCompare(a.name, b.name) }
        )
    }

    /** 构造按需解析的 alist:// 播放标识（不提前批量调用 /api/fs/get，切换集数时秒拿新鲜直链） */
    fun encodeAlistStreamRef(mountId: String, fullPath: String, subtitlePath: String? = null): String {
        val encPath = URLEncoder.encode(normalizePath(fullPath), "UTF-8")
        val sb = StringBuilder(ALIST_SCHEME).append(mountId).append("|").append(encPath)
        if (!subtitlePath.isNullOrBlank()) {
            val encSub = URLEncoder.encode(normalizePath(subtitlePath), "UTF-8")
            sb.append("|sub=").append(encSub)
        }
        return sb.toString()
    }

    /** 在播放器即将播放某集时实时调用 Alist /api/fs/get 拿最新 302 商业网盘原画直链 + 同目录字幕链接 */
    suspend fun resolveCloudStream(context: Context, rawRef: String): ResolvedCloudStream? =
        withContext(Dispatchers.IO) {
            if (!isCloudStreamUrl(rawRef)) return@withContext ResolvedCloudStream(rawRef, null)
            val payload = rawRef.trim().substring(ALIST_SCHEME.length)
            val parts = payload.split("|")
            val mountId = parts.getOrNull(0)?.trim().orEmpty()
            val encPath = parts.getOrNull(1)?.trim().orEmpty()
            val subPart = parts.drop(2).firstOrNull { it.startsWith("sub=") }?.substringAfter("sub=")
            if (mountId.isBlank() || encPath.isBlank()) return@withContext null

            val mount = loadMounts(context).firstOrNull { it.id == mountId } ?: return@withContext null
            val fullPath = runCatching { URLDecoder.decode(encPath, "UTF-8") }.getOrDefault(encPath)
            val subPath = subPart?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

            val videoUrl = fetchAlistRawUrl(mount, fullPath) ?: return@withContext null
            val subUrl = subPath?.let { fetchAlistRawUrl(mount, it, stripHeaders = true) }
            ResolvedCloudStream(videoUrl, subUrl)
        }

    private fun fetchAlistRawUrl(
        mount: CloudMountConfig,
        fullPath: String,
        stripHeaders: Boolean = false,
        retriedAuth: Boolean = false
    ): String? {
        val base = normalizeBaseUrl(mount.baseUrl)
        val token = ensureAlistToken(mount, forceRefresh = retriedAuth)
        val body = JSONObject().apply {
            put("path", normalizePath(fullPath))
            put("password", mount.dirPassword)
        }.toString()
        val reqBuilder = Request.Builder()
            .url("$base/api/fs/get")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", "PrismCine/1.0")
        if (!token.isNullOrBlank()) reqBuilder.header("Authorization", token)

        return runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                val json = JSONObject(txt)
                val code = json.optInt("code", -1)
                if (code == 401 && !retriedAuth && mount.username.isNotBlank()) {
                    return@use fetchAlistRawUrl(mount, fullPath, stripHeaders, retriedAuth = true)
                }
                if (code != 200) return@use null
                val data = json.optJSONObject("data") ?: return@use null
                val rawUrl = data.optString("raw_url").trim()
                val sign = data.optString("sign").trim()
                val resolvedUrl = when {
                    rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true) -> rawUrl
                    rawUrl.startsWith("//") -> "https:$rawUrl"
                    rawUrl.startsWith("/") -> "$base$rawUrl"
                    else -> {
                        val enc = encodePathSegments(fullPath)
                        if (sign.isNotBlank()) "$base/d$enc?sign=$sign" else "$base/d$enc"
                    }
                }
                if (stripHeaders) return@use resolvedUrl

                // Append Alist-provided headers (e.g. Quark/115 User-Agent or Referer) if present
                val sb = StringBuilder(resolvedUrl)
                val headerObj = data.optJSONObject("header")
                if (headerObj != null) {
                    val keys = headerObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = when (val rawVal = headerObj.opt(k)) {
                            is JSONArray -> rawVal.optString(0)
                            else -> rawVal?.toString().orEmpty()
                        }.trim()
                        if (k.isNotBlank() && v.isNotBlank()) {
                            sb.append("|").append(k).append("=").append(v)
                        }
                    }
                }
                sb.toString()
            }
        }.onFailure {
            Log.w(TAG, "fetchAlistRawUrl failed for $fullPath: ${it.message}")
        }.getOrNull()
    }

    /**
     * 将当前目录下的所有视频打包为可连播的 UiMovie，并自动匹配同目录下的外挂字幕（.srt / .ass / .vtt）。
     * 返回 Pair(UiMovie, 目标起始集数 1-based)
     */
    fun buildPlayableMovie(
        mount: CloudMountConfig,
        folderPath: String,
        allEntriesInFolder: List<CloudDriveEntry>,
        clickedEntry: CloudDriveEntry
    ): Pair<UiMovie, Int> {
        val videos = allEntriesInFolder.filter { it.isVideo }.ifEmpty { listOf(clickedEntry) }
        val subs = allEntriesInFolder.filter { it.isSubtitle }

        fun findMatchingSub(video: CloudDriveEntry): CloudDriveEntry? {
            if (subs.isEmpty()) return null
            val vStem = video.name.substringBeforeLast('.').lowercase()
            return subs.firstOrNull { it.name.substringBeforeLast('.').lowercase() == vStem }
                ?: subs.firstOrNull { it.name.lowercase().startsWith(vStem) }
                ?: if (videos.size == 1) subs.firstOrNull() else null
        }

        val episodes = videos.mapIndexed { idx, v ->
            val sub = findMatchingSub(v)
            val streamRef = when (mount.protocol) {
                CloudDriveProtocol.ALIST -> encodeAlistStreamRef(mount.id, v.fullPath, sub?.fullPath)
                CloudDriveProtocol.WEBDAV -> {
                    val baseDirect = v.directUrl.ifBlank {
                        val u = "${normalizeBaseUrl(mount.baseUrl)}${encodePathSegments(v.fullPath)}"
                        val auth = basicAuthHeader(mount.username.trim(), mount.password)
                        if (auth != null) "$u|Authorization=$auth" else u
                    }
                    val encCloudPath = URLEncoder.encode(normalizePath(v.fullPath), "UTF-8")
                    buildString {
                        append(baseDirect)
                        append("|CloudPath=").append(encCloudPath)
                        if (sub != null && sub.directUrl.isNotBlank()) {
                            // ExoPlayer shares httpFactory's Authorization header for both video and subtitle
                            append("|Subtitle=").append(sub.directUrl.substringBefore('|'))
                        }
                    }
                }
            }
            val badge = v.qualityBadge
            val title = buildString {
                append(cleanDisplayTitle(v.name))
                if (badge.isNotBlank()) append(" [").append(badge).append("]")
            }
            UiEpisode(index = idx + 1, title = title, streamUrl = streamRef)
        }

        val clickedIdx = videos.indexOfFirst { it.fullPath == clickedEntry.fullPath }
            .takeIf { it >= 0 } ?: 0
        val folderTitle = normalizePath(folderPath).substringAfterLast('/').ifBlank {
            cleanDisplayTitle(clickedEntry.name)
        }
        val movieTitle = if (videos.size == 1) cleanDisplayTitle(clickedEntry.name) else folderTitle
        val quality = clickedEntry.qualityBadge.ifBlank { "原画" }

        val movie = UiMovie(
            id = "cloud_${mount.id}_${clickedEntry.fullPath.hashCode()}",
            siteKey = "cloud_${mount.id}",
            siteName = "${mount.name} · 网盘直连",
            title = movieTitle,
            posterUrl = clickedEntry.thumbUrl,
            year = "",
            category = "网盘原画",
            quality = quality,
            pingMs = null,
            description = "${mount.name} · ${normalizePath(folderPath)}",
            episodeCount = episodes.size,
            preloadedLines = listOf(
                UiPlayLine(
                    name = "${mount.name} (${mount.protocol.label})",
                    pingMs = null,
                    healthy = true,
                    episodes = episodes
                )
            )
        )
        return movie to (clickedIdx + 1)
    }
}
