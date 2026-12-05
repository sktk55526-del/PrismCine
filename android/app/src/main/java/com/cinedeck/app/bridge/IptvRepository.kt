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

data class IptvSourcePreset(
    val id: String,
    val label: String,
    val urls: List<String>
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

    private val channelCache = ConcurrentHashMap<String, List<IptvChannel>>()

    private val epgCache = ConcurrentHashMap<String, String>()

    val builtInPresets: List<IptvSourcePreset> = listOf(
        IptvSourcePreset(
            id = "ipv4_fast",
            label = "央视卫视 IPv4 极速源",
            urls = listOf(
                "https://live.zbds.top/tv/iptv4.m3u",
                "https://cdn.jsdelivr.net/gh/sktk55526-del/PrismCine@main/sources/live.m3u",
                "https://ghfast.top/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
                "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u"
            )
        ),
        IptvSourcePreset(
            id = "guovin_ipv4",
            label = "Guovin 测速 IPv4",
            urls = listOf(
                "https://ghfast.top/https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
                "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u"
            )
        ),
        IptvSourcePreset(
            id = "huya_movie",
            label = "虎牙 24H 电影轮播",
            urls = listOf("https://sub.ottiptv.cc/huyayqk.m3u")
        ),
        IptvSourcePreset(
            id = "douyu_movie",
            label = "斗鱼 24H 电影轮播",
            urls = listOf("https://sub.ottiptv.cc/douyuyqk.m3u")
        ),
        IptvSourcePreset(
            id = "youhun_all",
            label = "游魂综合直播源",
            urls = listOf("https://www.iyouhun.com/tv/zb")
        )
    )

    fun getSelectedPresetId(context: Context): String {
        val prefs = context.getSharedPreferences("prismcine_prefs", Context.MODE_PRIVATE)
        return prefs.getString("iptv_preset_id", "ipv4_fast") ?: "ipv4_fast"
    }

    fun saveSelectedPresetId(context: Context, presetId: String) {
        context.getSharedPreferences("prismcine_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("iptv_preset_id", presetId)
            .apply()
    }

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

    suspend fun loadChannels(customM3uUrl: String, presetId: String = "ipv4_fast"): List<IptvChannel> = withContext(Dispatchers.IO) {
        val url = customM3uUrl.trim()
        val candidateUrls = when {
            presetId == "custom" && url.isNotBlank() -> listOf(url)
            else -> builtInPresets.find { it.id == presetId }?.urls
                ?: builtInPresets.first().urls
        }
        val cacheKey = if (presetId == "custom" && url.isNotBlank()) "custom:$url" else presetId
        channelCache[cacheKey]?.takeIf { it.isNotEmpty() }?.let { return@withContext it }

        for (target in candidateUrls) {
            val parsed = runCatching {
                val req = Request.Builder()
                    .url(target)
                    .header("User-Agent", "Mozilla/5.0 PrismCine-IPTV/1.0")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else parsePlaylist(resp.body?.string().orEmpty())
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                channelCache[cacheKey] = parsed
                return@withContext parsed
            }
        }
        defaultChannels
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
