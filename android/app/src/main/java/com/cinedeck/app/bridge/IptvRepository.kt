package com.cinedeck.app.bridge

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class IptvChannel(
    val name: String,
    val group: String,
    val streamUrl: String,
    val logoUrl: String? = null
)

/**
 * 借鉴 FongMi/TV 与 LibreTV 的电视直播 / IPTV 解析模块：
 * - 支持标准 #EXTM3U / #EXTINF 格式（提取 group-title、tvg-logo）
 * - 支持国内常见 TXT 分组格式（分组名,#genre# + 频道名,URL）
 * - 内置精选公开可播测试直播源，开箱即用，也支持在设置里导入自定义 M3U 订阅
 */
object IptvRepository {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var cachedUrl: String? = null

    @Volatile
    private var cachedChannels: List<IptvChannel>? = null

    private val epgCache = ConcurrentHashMap<String, String>()

    fun getFavoriteChannelNames(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("prismcine_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("iptv_fav_channels", emptySet())?.toSet() ?: emptySet()
    }

    fun toggleFavoriteChannel(context: Context, channelName: String): Set<String> {
        val prefs = context.getSharedPreferences("prismcine_prefs", Context.MODE_PRIVATE)
        val current = getFavoriteChannelNames(context).toMutableSet()
        if (!current.add(channelName)) {
            current.remove(channelName)
        }
        prefs.edit().putStringSet("iptv_fav_channels", current).apply()
        return current
    }

    /**
     * 轻量级 EPG 电子节目单查询（按频道名获取当前正在播出的节目与时段，带内存缓存）
     */
    suspend fun fetchCurrentEpgProgram(channelName: String): String = withContext(Dispatchers.IO) {
        val clean = channelName
            .substringBefore(" ")
            .substringBefore("(")
            .substringBefore("（")
            .trim()
        if (clean.isEmpty()) return@withContext ""
        epgCache[clean]?.let { return@withContext it }

        val program = runCatching {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val req = Request.Builder()
                .url("https://epg.112114.xyz/?ch=$encoded&date=$today")
                .header("User-Agent", "PrismCine/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONArray("epg_data") ?: return@use ""
                val nowHm = SimpleDateFormat("HH:mm", Locale.US).format(Date())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val start = item.optString("start")
                    val end = item.optString("end")
                    val title = item.optString("title").trim()
                    if (title.isNotEmpty() && start <= nowHm && (end >= nowHm || end < start)) {
                        return@use "$start $title"
                    }
                }
                arr.optJSONObject(0)?.let { "${it.optString("start")} ${it.optString("title")}".trim() }.orEmpty()
            }
        }.getOrDefault("")

        if (program.isNotEmpty()) {
            epgCache[clean] = program
        }
        program
    }

    val defaultChannels: List<IptvChannel> = listOf(
        IptvChannel("4K 超清测试台 · Mux", "推荐测试", "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"),
        IptvChannel("影视综合测试台 · BipBop", "推荐测试", "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_fmp4/master.m3u8"),
        IptvChannel("动画剧场测试 · Tears of Steel", "推荐测试", "https://demo.unified-streaming.com/k8s/features/stable/video/tears-of-steel/tears-of-steel.ism/.m3u8"),
        IptvChannel("CCTV-1 综合 (IPv4 公开源)", "央视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225618/index.m3u8"),
        IptvChannel("CCTV-5 体育 (IPv4 公开源)", "央视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225633/index.m3u8"),
        IptvChannel("CCTV-6 电影 (IPv4 公开源)", "央视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225634/index.m3u8"),
        IptvChannel("CCTV-13 新闻 (IPv4 公开源)", "央视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225641/index.m3u8"),
        IptvChannel("湖南卫视 (公开源)", "卫视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225667/index.m3u8"),
        IptvChannel("浙江卫视 (公开源)", "卫视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225668/index.m3u8"),
        IptvChannel("江苏卫视 (公开源)", "卫视", "http://39.134.115.163:8080/PLTV/88888910/224/3221225669/index.m3u8")
    )

    suspend fun loadChannels(customM3uUrl: String): List<IptvChannel> = withContext(Dispatchers.IO) {
        val url = customM3uUrl.trim()
        if (url.isBlank()) return@withContext defaultChannels
        if (cachedUrl == url && !cachedChannels.isNullOrEmpty()) {
            return@withContext cachedChannels!!
        }
        val parsed = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 PrismCine-IPTV/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) emptyList()
                else parsePlaylist(resp.body?.string().orEmpty())
            }
        }.getOrDefault(emptyList())

        if (parsed.isNotEmpty()) {
            cachedUrl = url
            cachedChannels = parsed
            parsed
        } else {
            defaultChannels
        }
    }

    fun parsePlaylist(raw: String): List<IptvChannel> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        return if (text.contains("#EXTINF")) parseM3u(text) else parseTxt(text)
    }

    private fun parseM3u(text: String): List<IptvChannel> {
        val result = mutableListOf<IptvChannel>()
        val groupRegex = Regex("""group-title="([^"]+)"""")
        val logoRegex = Regex("""tvg-logo="([^"]+)"""")
        var pendingName = ""
        var pendingGroup = "默认频道"
        var pendingLogo: String? = null

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF")) {
                pendingGroup = groupRegex.find(line)?.groupValues?.get(1)?.trim().takeUnless { it.isNullOrBlank() } ?: "默认频道"
                pendingLogo = logoRegex.find(line)?.groupValues?.get(1)?.trim()
                pendingName = line.substringAfterLast(",").trim().ifBlank { "未命名频道" }
            } else if (!line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://"))) {
                result.add(IptvChannel(pendingName.ifBlank { "直播频道 ${result.size + 1}" }, pendingGroup, line, pendingLogo))
                pendingName = ""
            }
        }
        return result.take(500)
    }

    private fun parseTxt(text: String): List<IptvChannel> {
        val result = mutableListOf<IptvChannel>()
        var currentGroup = "默认频道"
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val idx = line.indexOf(',')
            if (idx <= 0) continue
            val left = line.substring(0, idx).trim()
            val right = line.substring(idx + 1).trim()
            if (right.equals("#genre#", ignoreCase = true)) {
                currentGroup = left.ifBlank { "默认频道" }
            } else if (right.startsWith("http://") || right.startsWith("https://")) {
                result.add(IptvChannel(left, currentGroup, right))
            }
        }
        return result.take(500)
    }
}
