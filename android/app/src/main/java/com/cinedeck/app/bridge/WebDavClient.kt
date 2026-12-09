package com.cinedeck.app.bridge

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class WebDavConfig(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = ""
) {
    val isConfigured: Boolean get() = serverUrl.trim().startsWith("http://") || serverUrl.trim().startsWith("https://")
}

data class WebDavEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long = 0L,
    val directUrl: String = "",
    val thumbUrl: String = ""
) {
    val qualityTag: String
        get() {
            val n = name.uppercase()
            return when {
                n.contains("2160P") || n.contains("4K") || n.contains("UHD") -> "4K"
                n.contains("REMUX") || n.contains("BLURAY") || n.contains("蓝光") -> "蓝光"
                n.contains("DV") || n.contains("DOLBY") || n.contains("杜比") -> "杜比"
                n.contains("HDR") -> "HDR"
                n.contains("1080P") -> "1080P"
                else -> "原画"
            }
        }

    val formattedSize: String
        get() = when {
            isDir -> "文件夹"
            sizeBytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", sizeBytes / (1024.0 * 1024.0 * 1024.0))
            sizeBytes >= 1024L * 1024L -> String.format("%.1f MB", sizeBytes / (1024.0 * 1024.0))
            sizeBytes > 0L -> "${sizeBytes / 1024L} KB"
            else -> ""
        }
}

/**
 * WebDAV / Alist (OpenList) 4K 原盘片库客户端：
 * - 自动识别 Alist / OpenList（调用 /api/fs/list + /api/fs/get 直连网盘 4K 原画，支持公开免密或账号登录）
 * - 自动回退标准 WebDAV（PROPFIND Depth: 1 + HTTP Basic Auth，兼容群晖/威联通/坚果云/Alist /dav 等）
 * - 自动识别视频文件（mkv/mp4/ts/m3u8/mov/avi/flv/webm/m2ts）并提取 4K/HDR/蓝光标签
 */
object WebDavClient {
    private const val PREFS_NAME = "prismcine_webdav"
    private const val KEY_URL = "server_url"
    private const val KEY_USER = "username"
    private const val KEY_PASS = "password"

    private val videoExts = setOf("mkv", "mp4", "ts", "m3u8", "mov", "avi", "flv", "webm", "m2ts", "rmvb", "wmv")

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedAlistToken: Pair<String, String>? = null // (baseUrl|user, token)

    fun loadConfig(context: Context): WebDavConfig {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WebDavConfig(
            serverUrl = sp.getString(KEY_URL, "").orEmpty().trim(),
            username = sp.getString(KEY_USER, "").orEmpty().trim(),
            password = sp.getString(KEY_PASS, "").orEmpty()
        )
    }

    fun saveConfig(context: Context, config: WebDavConfig) {
        cachedAlistToken = null
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URL, config.serverUrl.trim().trimEnd('/'))
            .putString(KEY_USER, config.username.trim())
            .putString(KEY_PASS, config.password)
            .apply()
    }

    private fun isVideoFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in videoExts
    }

    private fun basicAuthHeader(config: WebDavConfig): String? {
        if (config.username.isBlank() && config.password.isBlank()) return null
        val raw = "${config.username}:${config.password}".toByteArray(Charsets.UTF_8)
        return "Basic " + Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    private fun looksLikeWebDavOnly(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("/dav") || low.contains("webdav") || low.contains("jianguoyun.com")
    }

    suspend fun listDirectory(config: WebDavConfig, path: String = "/"): Result<List<WebDavEntry>> =
        withContext(Dispatchers.IO) {
            val base = config.serverUrl.trim().trimEnd('/')
            if (!base.startsWith("http://") && !base.startsWith("https://")) {
                return@withContext Result.failure(IllegalArgumentException("请先填写有效的 Alist 或 WebDAV 地址（http/https）"))
            }
            val normPath = "/" + path.trim('/')

            // 1) 如果不是明确的 /dav 地址，优先尝试 Alist / OpenList API（速度快、支持夸克/阿里/115 直链与封面）
            if (!looksLikeWebDavOnly(base)) {
                val alistRes = runCatching { listViaAlist(config, base, normPath) }
                if (alistRes.isSuccess) {
                    return@withContext alistRes
                }
            }

            // 2) 回退标准 WebDAV PROPFIND
            runCatching { listViaWebDav(config, base, normPath) }
        }

    suspend fun resolvePlayableUrl(config: WebDavConfig, entry: WebDavEntry): String =
        withContext(Dispatchers.IO) {
            val base = config.serverUrl.trim().trimEnd('/')
            if (!looksLikeWebDavOnly(base)) {
                val direct = runCatching { getAlistRawUrl(config, base, entry.path) }.getOrNull()
                if (!direct.isNullOrBlank()) return@withContext direct
            }
            val url = if (entry.directUrl.isNotBlank()) entry.directUrl else buildWebDavItemUrl(base, entry.path)
            val auth = basicAuthHeader(config)
            if (!auth.isNullOrBlank()) "$url|Authorization=$auth" else url
        }

    private fun getAlistToken(config: WebDavConfig, base: String): String {
        if (config.username.isBlank() || config.password.isBlank()) return ""
        val cacheKey = "$base|${config.username}"
        cachedAlistToken?.let { if (it.first == cacheKey) return it.second }
        val payload = JSONObject()
            .put("username", config.username)
            .put("password", config.password)
            .toString()
        val req = Request.Builder()
            .url("$base/api/auth/login")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val json = JSONObject(body)
            val token = json.optJSONObject("data")?.optString("token", "").orEmpty()
            if (token.isNotBlank()) {
                cachedAlistToken = cacheKey to token
            }
            return token
        }
    }

    private fun listViaAlist(config: WebDavConfig, base: String, path: String): List<WebDavEntry> {
        val token = runCatching { getAlistToken(config, base) }.getOrDefault("")
        val payload = JSONObject()
            .put("path", path)
            .put("password", "")
            .put("page", 1)
            .put("per_page", 200)
            .put("refresh", false)
            .toString()
        val reqBuilder = Request.Builder()
            .url("$base/api/fs/list")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (token.isNotBlank()) reqBuilder.header("Authorization", token)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("Alist HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            val json = JSONObject(body)
            if (json.optInt("code", -1) != 200) {
                error(json.optString("message", "Alist 返回错误"))
            }
            val arr = json.optJSONObject("data")?.optJSONArray("content") ?: return emptyList()
            val items = mutableListOf<WebDavEntry>()
            val prefix = if (path == "/") "" else path.trimEnd('/')
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val isDir = obj.optBoolean("is_dir", false)
                if (!isDir && !isVideoFile(name)) continue
                items.add(
                    WebDavEntry(
                        name = name,
                        path = "$prefix/$name",
                        isDir = isDir,
                        sizeBytes = obj.optLong("size", 0L),
                        directUrl = obj.optString("raw_url", ""),
                        thumbUrl = obj.optString("thumb", "")
                    )
                )
            }
            return items.sortedWith(compareByDescending<WebDavEntry> { it.isDir }.thenBy { it.name.lowercase() })
        }
    }

    private fun getAlistRawUrl(config: WebDavConfig, base: String, path: String): String {
        val token = runCatching { getAlistToken(config, base) }.getOrDefault("")
        val payload = JSONObject().put("path", path).put("password", "").toString()
        val reqBuilder = Request.Builder()
            .url("$base/api/fs/get")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (token.isNotBlank()) reqBuilder.header("Authorization", token)
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return ""
            val json = JSONObject(resp.body?.string().orEmpty())
            return json.optJSONObject("data")?.optString("raw_url", "").orEmpty()
        }
    }

    private fun buildWebDavItemUrl(base: String, relPath: String): String {
        val cleanRel = relPath.trim('/')
        if (cleanRel.isEmpty()) return "$base/"
        val encoded = cleanRel.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        return "$base/$encoded"
    }

    private fun listViaWebDav(config: WebDavConfig, base: String, relPath: String): List<WebDavEntry> {
        val targetUrl = buildWebDavItemUrl(base, relPath)
        val propBody = """<?xml version="1.0" encoding="utf-8" ?>
            <D:propfind xmlns:D="DAV:">
              <D:prop>
                <D:displayname/>
                <D:resourcetype/>
                <D:getcontentlength/>
              </D:prop>
            </D:propfind>""".trimIndent()
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .method("PROPFIND", propBody.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .header("Depth", "1")
        basicAuthHeader(config)?.let { reqBuilder.header("Authorization", it) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code !in 200..299) {
                error("WebDAV 连接失败（HTTP ${resp.code}），请检查地址和账号密码")
            }
            val xml = resp.body?.string().orEmpty()
            return parsePropfindXml(xml, base, targetUrl, relPath)
        }
    }

    private fun parsePropfindXml(xml: String, base: String, requestUrl: String, relPath: String): List<WebDavEntry> {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser().apply { setInput(StringReader(xml)) }
        val baseUri = runCatching { URI(base) }.getOrNull()
        val reqPathNorm = runCatching { URLDecoder.decode(URI(requestUrl).rawPath, "UTF-8").trimEnd('/') }.getOrDefault("")

        val results = mutableListOf<WebDavEntry>()
        var inResponse = false
        var href = ""
        var displayName = ""
        var isCollection = false
        var contentLength = 0L
        var currentTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.lowercase()
                    when (currentTag) {
                        "response" -> {
                            inResponse = true; href = ""; displayName = ""; isCollection = false; contentLength = 0L
                        }
                        "collection" -> if (inResponse) isCollection = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val t = parser.text.trim()
                        if (t.isNotEmpty()) {
                            when (currentTag) {
                                "href" -> href = t
                                "displayname" -> displayName = t
                                "getcontentlength" -> contentLength = t.toLongOrNull() ?: 0L
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.lowercase() == "response" && inResponse) {
                        inResponse = false
                        val fullUri = runCatching {
                            if (href.startsWith("http://") || href.startsWith("https://")) URI(href)
                            else baseUri?.resolve(href)
                        }.getOrNull()
                        val decodedPath = runCatching { URLDecoder.decode(fullUri?.rawPath ?: href, "UTF-8").trimEnd('/') }.getOrDefault("")
                        if (decodedPath.isNotEmpty() && decodedPath != reqPathNorm) {
                            val name = displayName.ifBlank { decodedPath.substringAfterLast('/') }
                            if (name.isNotBlank() && (isCollection || isVideoFile(name))) {
                                val childRel = (if (relPath == "/") "" else relPath.trimEnd('/')) + "/" + name
                                results.add(
                                    WebDavEntry(
                                        name = name,
                                        path = childRel,
                                        isDir = isCollection,
                                        sizeBytes = contentLength,
                                        directUrl = fullUri?.toString().orEmpty()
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
        return results.sortedWith(compareByDescending<WebDavEntry> { it.isDir }.thenBy { it.name.lowercase() })
    }
}
