package com.cinedeck.app.bridge

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class NetdiskProvider(
    val id: String,
    val label: String,
    val shortLabel: String,
    val credentialName: String,
    val credentialHint: String,
    val supportsDirectQr: Boolean
) {
    QUARK("quark", "夸克网盘", "夸克", "Cookie", "打开夸克 App 扫一扫直接登录，或手动粘贴 Cookie", true),
    UC("uc", "UC 网盘", "UC", "Cookie", "打开 UC App 扫一扫直接登录，或手动粘贴 Cookie", true),
    ALIYUN("aliyun", "阿里云盘", "阿里", "Refresh Token", "打开阿里云盘 App 扫一扫直接登录，或粘贴 32 位 Refresh Token", true),
    PAN115("115", "115 网盘", "115", "Cookie", "打开 115 App 扫一扫直接登录，或手动粘贴 Cookie", true),
    PAN123("123", "123 云盘", "123", "账号:密码 / Token", "填「手机号:密码」或直接粘贴 Bearer Token", false);

    companion object {
        fun fromId(id: String?): NetdiskProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: QUARK

        fun detectFromUrl(url: String): NetdiskProvider? {
            val lower = url.lowercase()
            return when {
                lower.contains("pan.quark.cn/s/") -> QUARK
                lower.contains("drive.uc.cn/s/") -> UC
                lower.contains("alipan.com/s/") || lower.contains("aliyundrive.com/s/") -> ALIYUN
                lower.contains("115.com/s/") || lower.contains("115cdn.com/s/") || lower.contains("anxia.com/s/") -> PAN115
                lower.contains("123pan.com/s/") || lower.contains("123pan.cn/s/") ||
                    lower.contains("123684.com/s/") || lower.contains("123865.com/s/") ||
                    lower.contains("123912.com/s/") || lower.contains("123685.com/s/") -> PAN123
                else -> null
            }
        }
    }
}

data class PanSearchResult(
    val title: String,
    val shareUrl: String,
    val passcode: String = "",
    val provider: NetdiskProvider,
    val sourceTag: String = "",
    val posterUrl: String = "",
    val dateText: String = ""
) {
    val qualityBadge: String
        get() = CloudDriveRepository.detectQualityBadge(title)
}

data class PanShareFile(
    val fid: String,
    val fileName: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val shareFidToken: String,
    val pwdId: String,
    val stoken: String,
    val provider: NetdiskProvider
) {
    val isVideo: Boolean
        get() = !isDir && CloudDriveRepository.isVideoFileName(fileName)

    val isSubtitle: Boolean
        get() = !isDir && CloudDriveRepository.isSubtitleFileName(fileName)

    val qualityBadge: String
        get() = CloudDriveRepository.detectQualityBadge(fileName)

    val sizeText: String
        get() = CloudDriveRepository.formatFileSize(sizeBytes)
}

data class PanSearchResponse(
    val results: List<PanSearchResult> = emptyList(),
    val errorMessage: String? = null,
    val latencyMs: Int = 0
)

data class PanShareBrowseResponse(
    val shareTitle: String = "",
    val pwdId: String = "",
    val stoken: String = "",
    val files: List<PanShareFile> = emptyList(),
    val errorMessage: String? = null
)

data class PanAccountInfo(
    val ok: Boolean,
    val nickname: String = "",
    val message: String = ""
)

data class PanQrSession(
    val provider: NetdiskProvider,
    val qrContent: String,
    val token: String,
    val extra1: String = "",
    val extra2: String = ""
)

enum class PanQrPollState { WAITING, SCANNED, CONFIRMED, EXPIRED, ERROR }

data class PanQrPollResult(
    val state: PanQrPollState,
    val credential: String = "",
    val nickname: String = "",
    val message: String = ""
)

data class PanResolveResult(
    val playableRawUrl: String? = null,
    val subtitleUrl: String? = null,
    val errorMessage: String? = null
)

data class PanCatalogCategory(
    val id: String,
    val label: String,
    val doubanType: String,
    val doubanTag: String,
    val sort: String = "recommend"
)

data class PanCatalogItem(
    val id: String,
    val title: String,
    val posterUrl: String,
    val rate: String,
    val categoryLabel: String,
    val accentHex: Long
)

/**
 * 路线 A · 全网盘搜 + 夸克 / UC 网盘自动转存真 4K 原画直连引擎：
 * 1. 搜索：内置对接开源 PanSou 聚合引擎（整合玩偶/木偶/蜡笔/至臻/二小/虎斑 + 30+ 4K 频道），并支持自定义自建 PanSou 地址与直接粘贴分享链接。
 * 2. 浏览：免 Cookie 即可直接展开任意夸克 / UC 分享链接内的真实目录、4K/杜比标识与文件大小。
 * 3. 秒播：携带用户自己的夸克 / UC Cookie，1 秒自动转存至「PrismCine临时」目录 -> 获取官方真 4K 原画下载直链（失败自动兜底云端 4K/2K/1080P 转码流）-> 自动清理历史临时文件不占空间。
 */
object NetdiskPanRepository {
    private const val TAG = "NetdiskPanRepo"
    private const val PREFS_NAME = "prismcine_prefs"
    private const val KEY_QUARK_COOKIE = "netdisk_quark_cookie"
    private const val KEY_UC_COOKIE = "netdisk_uc_cookie"
    private const val KEY_ALIYUN_TOKEN = "netdisk_aliyun_token"
    private const val KEY_115_COOKIE = "netdisk_115_cookie"
    private const val KEY_123_TOKEN = "netdisk_123_token"
    private const val KEY_PANSOU_URL = "netdisk_pansou_url"
    private const val KEY_PREFER_TRANSCODE = "netdisk_prefer_transcode"
    private val SEARCH_CLOUD_TYPES = listOf("quark", "uc", "aliyun", "115", "123")
    private const val TEMP_DIR_NAME = "PrismCine临时"
    private const val MAX_TEMP_FILES = 12
    const val PAN_SCHEME = "pan://"

    private const val DEFAULT_PANSOU_BASE = "https://so.252035.xyz"
    private val FALLBACK_PANSOU_MIRRORS = listOf(
        "https://so.252035.xyz"
    )
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val QUARK_PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"
    private const val UC_PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"

    private val JSON_MT = "application/json; charset=utf-8".toMediaType()
    private val NATURAL_RE = Regex("""(\d+|\D+)""")
    private val PASSCODE_RE = Regex("""(?:提取码|密码|pwd|code)[：:\s=]*([A-Za-z0-9]{4})""", RegexOption.IGNORE_CASE)
    private val NSFW_BLOCK = listOf(
        "伦理", "福利", "里番", "擦边", "成人", "18禁", "情色", "色情", "三级",
        "无码", "有码", "探花", "人妻", "熟女", "麻豆", "糖心", "偷拍", "乱伦", "女优"
    )

    val hot4kKeywords: List<String> = listOf(
        "流浪地球", "哪吒", "庆余年", "沙丘", "阿凡达", "奥本海默",
        "凡人修仙传", "鬼灭之刃", "盗梦空间", "指环王", "复仇者联盟", "繁花"
    )

    val catalogCategories: List<PanCatalogCategory> = listOf(
        PanCatalogCategory("hot_movie", "热门电影", "movie", "热门"),
        PanCatalogCategory("top_movie", "豆瓣高分", "movie", "豆瓣高分"),
        PanCatalogCategory("hot_tv", "热播剧集", "tv", "热门"),
        PanCatalogCategory("cn_tv", "国产热剧", "tv", "国产剧"),
        PanCatalogCategory("anime", "热门动漫", "tv", "日本动画"),
        PanCatalogCategory("scifi", "科幻大片", "movie", "科幻"),
        PanCatalogCategory("doc", "纪录片", "tv", "纪录片"),
        PanCatalogCategory("variety", "热门综艺", "tv", "综艺")
    )

    private val catalogPalette = listOf(
        0xFFD47234L, 0xFF2D74B3L, 0xFFD9933BL, 0xFFB83B46L, 0xFF3A8F85L, 0xFF2D8A68L
    )

    // Bounded LRU cache (30 min TTL) for Douban 4K poster wall pages
    private data class CatalogCacheEntry(val items: List<PanCatalogItem>, val expiresAtMs: Long)
    private val catalogCache: MutableMap<String, CatalogCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, CatalogCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CatalogCacheEntry>?): Boolean =
                size > 40
        }
    )

    private val httpClient = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 40
                maxRequestsPerHost = 12
            }
        )
        .connectionPool(ConnectionPool(10, 60, TimeUnit.SECONDS))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Dedicated fast client for share folder browsing so one dead/slow share never stalls 22s
    private val fastBrowseClient = httpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    // Bounded LRU cache (10 min TTL) for ready-to-play 4K Pan UiPlayLines per movie title (0ms repeat/prefetch hit)
    private data class DiscoveredLinesCacheEntry(val lines: List<UiPlayLine>, val expiresAtMs: Long)
    private val discoveredLinesCache: MutableMap<String, DiscoveredLinesCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, DiscoveredLinesCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DiscoveredLinesCacheEntry>?): Boolean =
                size > 32
        }
    )

    // Cache temp folder fid per provider+cookieHash (guarded by Mutex to prevent duplicate folders on concurrent play + pre-resolve)
    private val tempFolderCache = ConcurrentHashMap<String, String>()
    private val tempFolderMutex = Mutex()
    private data class TempFileEntry(val fid: String, val name: String, val sizeBytes: Long, val pickCode: String = "")

    // Cached Aliyun OAuth access token & driveId (auto-refreshed from 32-char refresh_token)
    private data class AliyunAuthSession(val accessToken: String, val driveId: String, val nickName: String, val expiresAtMs: Long)
    private val aliyunAuthCache = ConcurrentHashMap<Int, AliyunAuthSession>()

    // Cached 123Pan Bearer JWT token (from phone:password sign-in or raw token)
    private data class Pan123AuthSession(val bearerToken: String, val expiresAtMs: Long)
    private val pan123AuthCache = ConcurrentHashMap<Int, Pan123AuthSession>()

    // Bounded LRU cache (5 min TTL) for PanSou search results to prevent rate-limit 403s on repeat taps
    private data class SearchCacheEntry(val response: PanSearchResponse, val expiresAtMs: Long)
    private val searchCache: MutableMap<String, SearchCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, SearchCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SearchCacheEntry>?): Boolean =
                size > 20
        }
    )

    // Bounded LRU cache (15 min TTL) for resolved playable URLs so seeking/restarts don't re-save
    private data class ResolvedCacheEntry(val result: PanResolveResult, val expiresAtMs: Long)
    private val resolveCache: MutableMap<String, ResolvedCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ResolvedCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedCacheEntry>?): Boolean =
                size > 24
        }
    )

    // Bounded LRU cache (2 min TTL) for share folder listings so pressing Back is 0ms instant
    private data class ShareDirCacheEntry(val response: PanShareBrowseResponse, val expiresAtMs: Long)
    private val shareDirCache: MutableMap<String, ShareDirCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ShareDirCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ShareDirCacheEntry>?): Boolean =
                size > 32
        }
    )

    // Bounded LRU cache (30 min TTL) for Douban official movie posters (auto-enriches PanSou search rows)
    private data class DoubanPosterHit(val title: String, val imgUrl: String)
    private data class DoubanPosterCacheEntry(val hits: List<DoubanPosterHit>, val expiresAtMs: Long)
    private val doubanPosterCache: MutableMap<String, DoubanPosterCacheEntry> = Collections.synchronizedMap(
        object : LinkedHashMap<String, DoubanPosterCacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DoubanPosterCacheEntry>?): Boolean =
                size > 40
        }
    )

    fun invalidateResolveCache(rawRef: String) {
        resolveCache.remove(rawRef.trim())
    }

    private fun fetchDoubanPosters(keyword: String): List<DoubanPosterHit> {
        val cleanKw = keyword.trim()
        if (cleanKw.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        doubanPosterCache[cleanKw]?.let { cached ->
            if (cached.expiresAtMs > now) return cached.hits
            doubanPosterCache.remove(cleanKw)
        }
        return runCatching {
            val url = "https://movie.douban.com/j/subject_suggest?q=${URLEncoder.encode(cleanKw, "UTF-8")}"
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://movie.douban.com/")
                .build()
            val fastClient = httpClient.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            fastClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = JSONArray(resp.body?.string().orEmpty())
                val hits = mutableListOf<DoubanPosterHit>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optString("title").trim()
                    val img = o.optString("img").trim()
                    if (t.isNotBlank() && img.startsWith("http")) {
                        hits.add(DoubanPosterHit(t, img))
                    }
                }
                if (hits.isNotEmpty()) {
                    doubanPosterCache[cleanKw] = DoubanPosterCacheEntry(hits, now + 30 * 60 * 1000L)
                }
                hits
            }
        }.getOrDefault(emptyList())
    }

    private fun pickDoubanPoster(
        resultTitle: String,
        searchKeyword: String,
        existingPoster: String,
        hits: List<DoubanPosterHit>
    ): String {
        if (hits.isEmpty()) return existingPoster
        val normTitle = resultTitle.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
        val normKw = searchKeyword.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
        // Prefer longest matching Douban title so "流浪地球2" beats "流浪地球"
        val best = hits
            .filter { h ->
                val nh = h.title.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
                nh.isNotEmpty() && (normTitle.contains(nh) || nh.contains(normTitle))
            }
            .maxByOrNull { it.title.length }
        if (best != null) return best.imgUrl
        // Only fall back to top Douban hit if this row actually relates to the searched keyword (prevents wrong posters on unrelated items)
        if (normKw.length >= 2 && normTitle.contains(normKw)) {
            return hits.first().imgUrl
        }
        return existingPoster
    }

    fun isPanStreamUrl(url: String?): Boolean =
        url?.trim()?.startsWith(PAN_SCHEME, ignoreCase = true) == true

    /** 若该播放流为 pan:// 且尚未配置对应网盘 Cookie，则返回所需网盘类型；已配置或非 pan:// 返回 null */
    fun requiredMissingCookieProvider(context: Context, streamUrl: String?): NetdiskProvider? {
        val raw = streamUrl?.trim().orEmpty()
        if (!isPanStreamUrl(raw)) return null
        val provId = raw.substring(PAN_SCHEME.length).substringBefore('|')
        val prov = NetdiskProvider.fromId(provId)
        return if (getCookie(context, prov).isBlank()) prov else null
    }

    /** 拉取 4K 网盘海报墙分类片单（支持无限翻页 + 30 分钟缓存） */
    suspend fun loadPanCatalog(category: PanCatalogCategory, page: Int = 1): List<PanCatalogItem> =
        withContext(Dispatchers.IO) {
            val safePage = page.coerceAtLeast(1)
            val cacheKey = "${category.id}_$safePage"
            val now = System.currentTimeMillis()
            catalogCache[cacheKey]?.let { cached ->
                if (cached.expiresAtMs > now) return@withContext cached.items
                catalogCache.remove(cacheKey)
            }
            val limit = 25
            val start = (safePage - 1) * limit
            val encTag = URLEncoder.encode(category.doubanTag, "UTF-8")
            val url = "https://movie.douban.com/j/search_subjects?type=${category.doubanType}&tag=$encTag&sort=${category.sort}&page_limit=$limit&page_start=$start"
            val list = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", "https://movie.douban.com/")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("subjects")
                        ?: return@use emptyList()
                    val out = mutableListOf<PanCatalogItem>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val title = o.optString("title").trim()
                        if (title.isEmpty() || !isSafeTitle(title)) continue
                        val id = o.optString("id").ifBlank { "${category.id}_${start + i}" }
                        val cover = o.optString("cover").trim()
                        val rate = o.optString("rate").trim().ifBlank { "热映" }
                        out.add(
                            PanCatalogItem(
                                id = id,
                                title = title,
                                posterUrl = cover,
                                rate = rate,
                                categoryLabel = category.label,
                                accentHex = catalogPalette[(start + i) % catalogPalette.size]
                            )
                        )
                    }
                    out
                }
            }.getOrDefault(emptyList())
            if (list.isNotEmpty()) {
                catalogCache[cacheKey] = CatalogCacheEntry(list, now + 30 * 60 * 1000L)
            }
            list
        }

    /** 快速读取已预热好的 4K 网盘线路缓存（命中则 0ms 直接返回） */
    fun getCachedPanPlayLines(movieTitle: String): List<UiPlayLine>? {
        val clean = movieTitle.trim()
        if (clean.isBlank()) return null
        val now = System.currentTimeMillis()
        val entry = discoveredLinesCache[clean] ?: return null
        if (entry.expiresAtMs > now && entry.lines.isNotEmpty()) return entry.lines
        discoveredLinesCache.remove(clean)
        return null
    }

    /**
     * 为全站任意普通影片详情页极速搜索并流式展开可用的夸克 / UC 真 4K 网盘线路（UiPlayLine）：
     * 1) 命中 10 分钟缓存则 0ms 瞬回；
     * 2) 走 src=plugin 快线（~0.7s）+ 跳过无用豆瓣二次请求；
     * 3) 并发竞速展开前 4 条 4K 分享，谁最快出视频（~0.3s）立刻通过 onLineDiscovered 流式上屏，不死等最慢那条。
     */
    suspend fun discoverPanPlayLines(
        context: Context,
        movieTitle: String,
        onLineDiscovered: ((UiPlayLine) -> Unit)? = null
    ): Pair<List<UiPlayLine>, String?> = withContext(Dispatchers.IO) {
        val cleanTitle = movieTitle.trim()
        if (cleanTitle.isBlank()) return@withContext emptyList<UiPlayLine>() to "片名为空"

        getCachedPanPlayLines(cleanTitle)?.let { cached ->
            if (onLineDiscovered != null) {
                withContext(Dispatchers.Main) {
                    cached.forEach { onLineDiscovered(it) }
                }
            }
            return@withContext cached to null
        }

        val searchRes = searchNetdisk4k(context, cleanTitle, needPosters = false, fastMode = true)
        if (searchRes.errorMessage != null && searchRes.results.isEmpty()) {
            return@withContext emptyList<UiPlayLine>() to searchRes.errorMessage
        }
        if (searchRes.results.isEmpty()) {
            return@withContext emptyList<UiPlayLine>() to "暂未搜到「$cleanTitle」的夸克/UC 4K 网盘资源"
        }

        // 优先探测「已登录网盘」且片名相关、画质评分最高的 4 条分享（并发竞速，最快那条立刻上屏）
        val loggedInSet = configuredProviders(context).toSet()
        val normTitle = cleanTitle.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
        val prioritized = searchRes.results
            .sortedByDescending { r ->
                val nr = r.title.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
                val titleBonus = if (normTitle.length >= 2 && nr.contains(normTitle)) 100 else 0
                titleBonus + scoreSearchResult(r, loggedInSet)
            }
            .take(4)

        val collected = Collections.synchronizedList(mutableListOf<Pair<Int, UiPlayLine>>())
        coroutineScope {
            prioritized.mapIndexed { idx, share ->
                launch(Dispatchers.IO) {
                    val browse = withTimeoutOrNull(7_000L) {
                        browseShare(
                            context = context,
                            shareUrl = share.shareUrl,
                            passcode = share.passcode,
                            pdirFid = "0",
                            existingStoken = "",
                            autoDescend = true
                        )
                    } ?: return@launch
                    val videos = browse.files.filter { it.isVideo }
                    if (browse.errorMessage != null || videos.isEmpty()) return@launch

                    val subs = browse.files.filter { it.isSubtitle }
                    fun matchSub(v: PanShareFile): PanShareFile? {
                        if (subs.isEmpty()) return null
                        val stem = v.fileName.substringBeforeLast('.').lowercase()
                        return subs.firstOrNull { it.fileName.substringBeforeLast('.').lowercase() == stem }
                            ?: subs.firstOrNull { it.fileName.lowercase().startsWith(stem) }
                            ?: if (videos.size == 1) subs.firstOrNull() else null
                    }

                    val episodes = videos.mapIndexed { epIdx, v ->
                        val sub = matchSub(v)
                        val badge = v.qualityBadge
                        val epTitle = buildString {
                            append(CloudDriveRepository.cleanDisplayTitle(v.fileName))
                            if (badge.isNotBlank()) append(" [").append(badge).append("]")
                        }
                        UiEpisode(index = epIdx + 1, title = epTitle, streamUrl = encodePanStreamRef(v, sub))
                    }

                    val qTag = videos.first().qualityBadge.ifBlank { share.qualityBadge }.ifBlank { "原画" }
                    val provShort = share.provider.shortLabel
                    val loginTag = if (loggedInSet.isNotEmpty() && share.provider !in loggedInSet) "·需登录" else ""
                    val lineName = "⚡ ${provShort}$qTag$loginTag·线${idx + 1}"
                    val line = UiPlayLine(
                        name = lineName,
                        pingMs = searchRes.latencyMs.coerceAtLeast(1),
                        healthy = true,
                        episodes = episodes
                    )
                    collected.add(idx to line)
                    if (onLineDiscovered != null) {
                        withContext(Dispatchers.Main) {
                            onLineDiscovered(line)
                        }
                    }
                }
            }.forEach { it.join() }
        }

        val ordered = collected.sortedBy { it.first }.map { it.second }
        if (ordered.isEmpty()) {
            emptyList<UiPlayLine>() to "搜到 ${searchRes.results.size} 条网盘链接，但均为多层合集目录或已失效，建议去「网盘」页手动展开查看"
        } else {
            discoveredLinesCache[cleanTitle] = DiscoveredLinesCacheEntry(ordered, System.currentTimeMillis() + 10 * 60 * 1000L)
            ordered to null
        }
    }

    /**
     * 并发竞速展开前 N 条分享（用于 4K 海报墙详情页）：
     * 谁最快返回可播视频立刻返回，其余分享后台自动写进 shareDirCache，切线 0ms 秒开。
     */
    suspend fun raceFirstPlayableShare(
        context: Context,
        shares: List<PanSearchResult>,
        maxProbe: Int = 3
    ): Pair<Int, PanShareBrowseResponse>? = withContext(Dispatchers.IO) {
        val count = minOf(shares.size, maxProbe)
        if (count <= 0) return@withContext null
        val ch = Channel<Pair<Int, PanShareBrowseResponse?>>(count)
        coroutineScope {
            val jobs = (0 until count).map { idx ->
                val cand = shares[idx]
                launch(Dispatchers.IO) {
                    val res = withTimeoutOrNull(7_000L) {
                        browseShare(
                            context = context,
                            shareUrl = cand.shareUrl,
                            passcode = cand.passcode,
                            pdirFid = "0",
                            existingStoken = "",
                            autoDescend = true
                        )
                    }
                    ch.trySend(idx to res)
                }
            }
            var fallbackDirHit: Pair<Int, PanShareBrowseResponse>? = null
            var winner: Pair<Int, PanShareBrowseResponse>? = null
            for (i in 0 until count) {
                val (idx, res) = ch.receive()
                if (res != null && res.errorMessage == null) {
                    if (res.files.any { it.isVideo }) {
                        winner = idx to res
                        // Cancel slower sibling probes immediately so UI renders in ~300ms
                        jobs.forEach { it.cancel() }
                        break
                    } else if (fallbackDirHit == null && res.files.any { it.isDir }) {
                        fallbackDirHit = idx to res
                    }
                }
            }
            winner ?: fallbackDirHit
        }
    }

    private fun prefKeyFor(provider: NetdiskProvider): String = when (provider) {
        NetdiskProvider.QUARK -> KEY_QUARK_COOKIE
        NetdiskProvider.UC -> KEY_UC_COOKIE
        NetdiskProvider.ALIYUN -> KEY_ALIYUN_TOKEN
        NetdiskProvider.PAN115 -> KEY_115_COOKIE
        NetdiskProvider.PAN123 -> KEY_123_TOKEN
    }

    fun getCookie(context: Context, provider: NetdiskProvider): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKeyFor(provider), "").orEmpty().trim()

    fun saveCookie(context: Context, provider: NetdiskProvider, cookie: String) {
        val cleaned = cookie.trim().replace("\r", "").replace("\n", "")
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(prefKeyFor(provider), cleaned)
            .apply()
        tempFolderCache.keys.filter { it.startsWith("${provider.id}_") }.forEach { tempFolderCache.remove(it) }
        if (provider == NetdiskProvider.ALIYUN) aliyunAuthCache.clear()
        if (provider == NetdiskProvider.PAN123) pan123AuthCache.clear()
        resolveCache.clear()
        discoveredLinesCache.clear()
    }

    fun configuredProviders(context: Context): List<NetdiskProvider> =
        NetdiskProvider.entries.filter { getCookie(context, it).isNotBlank() }

    fun hasAnyConfiguredProvider(context: Context): Boolean =
        NetdiskProvider.entries.any { getCookie(context, it).isNotBlank() }

    fun getPanSouBaseUrl(context: Context): String {
        val custom = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PANSOU_URL, "").orEmpty().trim().trimEnd('/')
        return custom.ifBlank { DEFAULT_PANSOU_BASE }
    }

    fun savePanSouBaseUrl(context: Context, url: String) {
        val clean = url.trim().trimEnd('/')
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PANSOU_URL, clean)
            .apply()
    }

    fun getPreferTranscode(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PREFER_TRANSCODE, false)

    fun setPreferTranscode(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PREFER_TRANSCODE, value)
            .apply()
        resolveCache.clear()
    }

    private fun naturalCompare(a: String, b: String): Int {
        val ta = NATURAL_RE.findAll(a.lowercase()).map { it.value }.toList()
        val tb = NATURAL_RE.findAll(b.lowercase()).map { it.value }.toList()
        val n = minOf(ta.size, tb.size)
        for (i in 0 until n) {
            val na = ta[i].toLongOrNull()
            val nb = tb[i].toLongOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else ta[i].compareTo(tb[i])
            if (cmp != 0) return cmp
        }
        return ta.size.compareTo(tb.size)
    }

    fun extractPwdId(shareUrl: String): String {
        val idx = shareUrl.indexOf("/s/")
        if (idx < 0) return ""
        return shareUrl.substring(idx + 3)
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore('/')
            .trim()
    }

    fun extractPasscode(text: String): String {
        val m = PASSCODE_RE.find(text)
        return m?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun isSafeTitle(title: String): Boolean {
        val t = title.trim()
        if (t.isEmpty()) return false
        return NSFW_BLOCK.none { t.contains(it, ignoreCase = true) }
    }

    private fun scoreSearchResult(r: PanSearchResult, loggedInProviders: Set<NetdiskProvider> = emptySet()): Int {
        var score = 0
        val lower = r.title.lowercase()
        // 已登录的网盘绝对优先，绝不让未登录盘的 4K+杜比+原盘 抢占已登录盘的位置
        if (r.provider in loggedInProviders) score += 500
        if (lower.contains("4k") || lower.contains("2160p") || lower.contains("uhd")) score += 50
        if (lower.contains("杜比") || lower.contains("dv") || lower.contains("hdr")) score += 25
        if (lower.contains("原盘") || lower.contains("remux") || lower.contains("蓝光")) score += 20
        if (lower.contains("2k") || lower.contains("1080p")) score += 10
        when (r.provider) {
            NetdiskProvider.QUARK -> score += 10
            NetdiskProvider.ALIYUN -> score += 8
            NetdiskProvider.PAN115 -> score += 8
            NetdiskProvider.PAN123 -> score += 7
            NetdiskProvider.UC -> score += 5
        }
        if (r.posterUrl.isNotBlank()) score += 5
        return score
    }

    /**
     * 1) 全网盘搜（调用 PanSou API，聚合玩偶/木偶/蜡笔/至臻/二小/虎斑 + 30+ 4K 频道）
     * - fastMode = true：优先走 src=plugin + refresh=false 极速通道（实测 ~0.7s 出片，比 all 快 2.5~4 倍），无结果再自动兜底 all
     * - needPosters = false：已有官方海报或仅拉线路时跳过豆瓣二次查询，进一步省耗时
     */
    suspend fun searchNetdisk4k(
        context: Context,
        keyword: String,
        needPosters: Boolean = true,
        fastMode: Boolean = false
    ): PanSearchResponse =
        withContext(Dispatchers.IO) {
            val kw = keyword.trim()
            if (kw.isBlank()) return@withContext PanSearchResponse(errorMessage = "请输入片名或粘贴夸克/UC 分享链接")

            // 如果用户直接粘贴了夸克或 UC 分享链接，直接包装成单条结果供立即展开
            val directProvider = NetdiskProvider.detectFromUrl(kw)
            if (directProvider != null) {
                val urlMatch = Regex("""https?://[^\s]+""").find(kw)?.value ?: kw
                val pwd = extractPasscode(kw)
                return@withContext PanSearchResponse(
                    results = listOf(
                        PanSearchResult(
                            title = "直达分享 · ${extractPwdId(urlMatch)}",
                            shareUrl = urlMatch,
                            passcode = pwd,
                            provider = directProvider,
                            sourceTag = "直链导入"
                        )
                    ),
                    latencyMs = 1
                )
            }

            val t0 = System.currentTimeMillis()
            val primaryBase = getPanSouBaseUrl(context)
            val cacheKey = "${primaryBase}_$kw"
            searchCache[cacheKey]?.let { cached ->
                if (cached.expiresAtMs > t0) return@withContext cached.response.copy(latencyMs = 1)
                searchCache.remove(cacheKey)
            }

            val loggedInSet = configuredProviders(context).toSet()
            val cloudTypesCsv = SEARCH_CLOUD_TYPES.joinToString(",")
            val encKw = URLEncoder.encode(kw, "UTF-8")
            val mirrorList = buildList {
                add(primaryBase)
                FALLBACK_PANSOU_MIRRORS.forEach { m ->
                    if (!contains(m)) add(m)
                }
            }

            coroutineScope {
                // Only launch Douban official poster lookup when caller actually needs posters
                val doubanDeferred = if (needPosters) async { fetchDoubanPosters(kw) } else null
                var lastErr = ""

                // fastMode: try structured fast plugins first (~700ms) with refresh=false, then full fallback only if empty/error
                val srcModes = if (fastMode) listOf("plugin", "all") else listOf("all")

                for ((srcIdx, srcMode) in srcModes.withIndex()) {
                    if (srcIdx > 0) delay(500L)
                    val postBody = JSONObject().apply {
                        put("kw", kw)
                        put("cloud_types", JSONArray(SEARCH_CLOUD_TYPES))
                        put("res", "merge")
                        put("refresh", false)
                        if (srcMode != "all") put("src", srcMode)
                    }.toString()

                    for ((mIdx, base) in mirrorList.withIndex()) {
                        val getUrl = "$base/api/search?kw=$encKw&cloud_types=$cloudTypesCsv&res=merge&refresh=false" +
                            if (srcMode != "all") "&src=$srcMode" else ""
                        val attempts = if (mIdx == 0) listOf(true to 0L, false to 900L) else listOf(true to 600L, false to 900L)
                        for ((usePost, backoffMs) in attempts) {
                            if (backoffMs > 0L) delay(backoffMs)
                            try {
                                val req = if (usePost) {
                                    Request.Builder()
                                        .url("$base/api/search")
                                        .post(postBody.toRequestBody(JSON_MT))
                                        .header("User-Agent", BROWSER_UA)
                                        .header("Origin", base)
                                        .header("Referer", "$base/")
                                        .header("Accept", "application/json")
                                        .build()
                                } else {
                                    Request.Builder()
                                        .url(getUrl)
                                        .get()
                                        .header("User-Agent", BROWSER_UA)
                                        .header("Referer", "$base/")
                                        .header("Accept", "application/json")
                                        .build()
                                }
                                httpClient.newCall(req).execute().use { resp ->
                                    val elapsed = (System.currentTimeMillis() - t0).toInt()
                                    if (!resp.isSuccessful) {
                                        lastErr = "HTTP ${resp.code}"
                                        return@use
                                    }
                                    val raw = resp.body?.string().orEmpty()
                                    val json = JSONObject(raw)
                                    val data = json.optJSONObject("data") ?: JSONObject()
                                    val merged = data.optJSONObject("merged_by_type") ?: JSONObject()

                                    val dedup = LinkedHashMap<String, PanSearchResult>()
                                    listOf(
                                        "quark" to NetdiskProvider.QUARK,
                                        "uc" to NetdiskProvider.UC,
                                        "aliyun" to NetdiskProvider.ALIYUN,
                                        "115" to NetdiskProvider.PAN115,
                                        "123" to NetdiskProvider.PAN123
                                    ).forEach { (key, prov) ->
                                        val arr = merged.optJSONArray(key) ?: return@forEach
                                        for (i in 0 until arr.length()) {
                                            val o = arr.optJSONObject(i) ?: continue
                                            val url = o.optString("url").trim()
                                            if (url.isBlank()) continue
                                            val pwdId = extractPwdId(url)
                                            if (pwdId.isBlank()) continue
                                            val note = o.optString("note").trim().ifBlank { kw }
                                            if (!isSafeTitle(note)) continue
                                            val passcode = o.optString("password").trim().ifBlank { extractPasscode(url).ifBlank { extractPasscode(note) } }
                                            val src = o.optString("source").trim()
                                                .removePrefix("plugin:")
                                                .removePrefix("tg:")
                                            val imgs = o.optJSONArray("images")
                                            val poster = if (imgs != null && imgs.length() > 0) imgs.optString(0).trim() else ""
                                            val dt = o.optString("datetime").take(10).let { if (it.startsWith("0001")) "" else it }
                                            val dedupKey = "${prov.id}_$pwdId"
                                            if (!dedup.containsKey(dedupKey)) {
                                                dedup[dedupKey] = PanSearchResult(
                                                    title = note,
                                                    shareUrl = url,
                                                    passcode = passcode,
                                                    provider = prov,
                                                    sourceTag = src,
                                                    posterUrl = poster,
                                                    dateText = dt
                                                )
                                            }
                                        }
                                    }
                                    // If fast plugin mode had 0 hits, break out to fallback "all" mode
                                    if (dedup.isEmpty() && srcIdx < srcModes.lastIndex) {
                                        lastErr = "plugin empty"
                                        return@use
                                    }
                                    val doubanHits = if (doubanDeferred != null) {
                                        runCatching { doubanDeferred.await() }.getOrDefault(emptyList())
                                    } else emptyList()
                                    val enriched = dedup.values
                                        .sortedByDescending { scoreSearchResult(it, loggedInSet) }
                                        .map { item ->
                                            if (doubanHits.isEmpty()) item
                                            else {
                                                val matchedPoster = pickDoubanPoster(item.title, kw, item.posterUrl, doubanHits)
                                                if (matchedPoster != item.posterUrl) item.copy(posterUrl = matchedPoster) else item
                                            }
                                        }
                                    val finalResp = PanSearchResponse(results = enriched, latencyMs = elapsed)
                                    if (enriched.isNotEmpty()) {
                                        searchCache[cacheKey] = SearchCacheEntry(finalResp, System.currentTimeMillis() + 5 * 60 * 1000L)
                                    }
                                    return@coroutineScope finalResp
                                }
                            } catch (e: Exception) {
                                lastErr = e.message ?: "请求超时"
                                Log.w(TAG, "PanSou attempt failed ($base, src=$srcMode, post=$usePost): $lastErr")
                            }
                        }
                        if (lastErr == "plugin empty") break
                    }
                }
                doubanDeferred?.cancel()
                PanSearchResponse(
                    errorMessage = "盘搜接口繁忙（$lastErr），请间隔 2 秒再试，或在「配置 Cookie」里填写自建 PanSou 地址",
                    latencyMs = (System.currentTimeMillis() - t0).toInt()
                )
            }
        }

    /** 2) 验证五大网盘（夸克 / UC / 阿里云盘 / 115 / 123）登录凭证是否有效 */
    suspend fun verifyAccount(provider: NetdiskProvider, cookie: String): PanAccountInfo =
        withContext(Dispatchers.IO) {
            val clean = cookie.trim()
            if (clean.isBlank()) {
                return@withContext PanAccountInfo(false, message = "请先填写 ${provider.label} ${provider.credentialName}")
            }
            return@withContext when (provider) {
                NetdiskProvider.QUARK, NetdiskProvider.UC -> verifyQuarkOrUcAccount(provider, clean)
                NetdiskProvider.ALIYUN -> verifyAliyunAccount(clean)
                NetdiskProvider.PAN115 -> verify115Account(clean)
                NetdiskProvider.PAN123 -> verify123Account(clean)
            }
        }

    private fun verifyQuarkOrUcAccount(provider: NetdiskProvider, clean: String): PanAccountInfo {
        val url = if (provider == NetdiskProvider.QUARK) {
            "https://pan.quark.cn/account/info?fr=pc&platform=pc"
        } else {
            "https://drive.uc.cn/account/info?fr=pc&platform=pc"
        }
        val ref = if (provider == NetdiskProvider.QUARK) "https://pan.quark.cn/" else "https://drive.uc.cn/"
        return try {
            val req = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", ref)
                .header("Cookie", clean)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                val json = JSONObject(txt)
                val ok = json.optBoolean("success", false)
                val data = json.optJSONObject("data")
                val nick = data?.optString("nickname").orEmpty().trim()
                if (ok && nick.isNotBlank()) {
                    PanAccountInfo(true, nick, "验证成功 · 已登录 ${provider.label}：$nick")
                } else {
                    PanAccountInfo(false, message = "Cookie 无效或已过期，请重新从网页版复制完整 Cookie")
                }
            }
        } catch (e: Exception) {
            PanAccountInfo(false, message = "校验失败：${e.message}")
        }
    }

    private fun verifyAliyunAccount(refreshToken: String): PanAccountInfo {
        val session = refreshAliyunSession(null, refreshToken, forceRefresh = true)
            ?: return PanAccountInfo(false, message = "阿里云盘 Refresh Token 无效或已过期（应为 32 位字符）")
        val nick = session.nickName.ifBlank { "阿里云盘用户" }
        return PanAccountInfo(true, nick, "验证成功 · 已登录阿里云盘：$nick")
    }

    private fun verify115Account(cookie: String): PanAccountInfo {
        return try {
            val req = Request.Builder()
                .url("https://my.115.com/?ct=ajax&ac=nav")
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val ok = j.optBoolean("state", false)
                val nick = j.optJSONObject("data")?.optString("user_name").orEmpty().trim()
                if (ok && nick.isNotBlank()) {
                    PanAccountInfo(true, nick, "验证成功 · 已登录 115 网盘：$nick")
                } else {
                    PanAccountInfo(false, message = "115 Cookie 无效或已过期，请确保包含 UID / CID / SEID")
                }
            }
        } catch (e: Exception) {
            PanAccountInfo(false, message = "115 校验失败：${e.message}")
        }
    }

    private fun verify123Account(credential: String): PanAccountInfo {
        val token = ensure123BearerToken(credential, forceRefresh = true)
            ?: return PanAccountInfo(false, message = "123 云盘登录失败，请检查「手机号:密码」或 Bearer Token")
        return try {
            val req = Request.Builder()
                .url("https://www.123pan.com/b/api/user/info")
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://www.123pan.com/")
                .header("Authorization", "Bearer $token")
                .header("platform", "android")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                if (j.optInt("code", -1) == 0) {
                    val data = j.optJSONObject("data")
                    val nick = data?.optString("Nickname").orEmpty().trim()
                        .ifBlank { data?.optString("Passport").orEmpty().trim() }
                        .ifBlank { "123云盘用户" }
                    PanAccountInfo(true, nick, "验证成功 · 已登录 123 云盘：$nick")
                } else {
                    PanAccountInfo(false, message = "123 云盘凭证无效：${j.optString("message").ifBlank { "请重试" }}")
                }
            }
        } catch (e: Exception) {
            PanAccountInfo(false, message = "123 云盘校验失败：${e.message}")
        }
    }

    private fun shareApiHost(provider: NetdiskProvider): Triple<String, String, String> =
        if (provider == NetdiskProvider.QUARK) {
            Triple("https://drive-h.quark.cn", "ucpro", "pc")
        } else {
            Triple("https://pc-api.uc.cn", "UCBrowser", "pc")
        }

    private fun driveApiHost(provider: NetdiskProvider): Triple<String, String, String> =
        if (provider == NetdiskProvider.QUARK) {
            Triple("https://drive-pc.quark.cn", "ucpro", "pc")
        } else {
            Triple("https://pc-api.uc.cn", "UCBrowser", "pc")
        }

    private fun shareOriginAndReferer(provider: NetdiskProvider, pwdId: String): Pair<String, String> =
        if (provider == NetdiskProvider.QUARK) {
            "https://pan.quark.cn" to "https://pan.quark.cn/s/$pwdId"
        } else {
            "https://drive.uc.cn" to "https://drive.uc.cn/s/$pwdId"
        }

    /** 3) 展开五大网盘（夸克 / UC / 阿里云盘 / 115 / 123）分享链接目录（均免登录浏览 + 自动穿透最多 4 层套娃目录） */
    suspend fun browseShare(
        context: Context,
        shareUrl: String,
        passcode: String = "",
        pdirFid: String = "0",
        existingStoken: String = "",
        autoDescend: Boolean = true
    ): PanShareBrowseResponse = withContext(Dispatchers.IO) {
        val provider = NetdiskProvider.detectFromUrl(shareUrl)
            ?: return@withContext PanShareBrowseResponse(errorMessage = "暂仅支持夸克、UC、阿里云盘、115、123 云盘分享链接")
        val pwdId = extractPwdId(shareUrl)
        if (pwdId.isBlank()) return@withContext PanShareBrowseResponse(errorMessage = "无法识别分享链接 ID")
        val effectivePasscode = passcode.trim().ifBlank { extractPasscode(shareUrl) }

        val dirCacheKey = "${provider.id}_${pwdId}_$pdirFid"
        val nowMs = System.currentTimeMillis()
        shareDirCache[dirCacheKey]?.let { cached ->
            if (cached.expiresAtMs > nowMs) return@withContext cached.response
            shareDirCache.remove(dirCacheKey)
        }

        val resp = when (provider) {
            NetdiskProvider.ALIYUN -> browseAliyunShare(pwdId, effectivePasscode, pdirFid, existingStoken, autoDescend)
            NetdiskProvider.PAN115 -> browse115Share(context, pwdId, effectivePasscode, pdirFid, autoDescend)
            NetdiskProvider.PAN123 -> browse123Share(pwdId, effectivePasscode, pdirFid, autoDescend)
            NetdiskProvider.QUARK, NetdiskProvider.UC -> browseQuarkOrUcShare(
                context, provider, pwdId, effectivePasscode, pdirFid, existingStoken, autoDescend
            )
        }
        if (resp.errorMessage == null && resp.files.isNotEmpty()) {
            shareDirCache[dirCacheKey] = ShareDirCacheEntry(resp, System.currentTimeMillis() + 2 * 60 * 1000L)
        }
        resp
    }

    private fun browseQuarkOrUcShare(
        context: Context,
        provider: NetdiskProvider,
        pwdId: String,
        passcode: String,
        pdirFid: String,
        existingStoken: String,
        autoDescend: Boolean
    ): PanShareBrowseResponse {
        val (host, pr, fr) = shareApiHost(provider)
        val (origin, referer) = shareOriginAndReferer(provider, pwdId)
        val cookie = getCookie(context, provider)

        return try {
            var stoken = existingStoken
            var shareTitle = ""
            if (stoken.isBlank()) {
                val tokPayload = JSONObject().apply {
                    put("pwd_id", pwdId)
                    put("passcode", passcode.trim())
                }.toString()
                val tokReqBuilder = Request.Builder()
                    .url("$host/1/clouddrive/share/sharepage/token?pr=$pr&fr=$fr")
                    .post(tokPayload.toRequestBody(JSON_MT))
                    .header("User-Agent", BROWSER_UA)
                    .header("Origin", origin)
                    .header("Referer", referer)
                if (cookie.isNotBlank()) tokReqBuilder.header("Cookie", cookie)

                fastBrowseClient.newCall(tokReqBuilder.build()).execute().use { resp ->
                    val txt = resp.body?.string().orEmpty()
                    val j = JSONObject(txt)
                    val code = j.optInt("code", -1)
                    if (code != 0 && j.optInt("status", 0) != 200) {
                        val msg = j.optString("message").ifBlank { "分享可能已失效或需要提取码" }
                        return PanShareBrowseResponse(errorMessage = "打开分享失败：$msg")
                    }
                    val d = j.optJSONObject("data") ?: JSONObject()
                    stoken = d.optString("stoken").trim()
                    shareTitle = d.optString("title").trim()
                }
            }
            if (stoken.isBlank()) {
                return PanShareBrowseResponse(errorMessage = "分享已失效或被取消，请换一条资源")
            }

            fun fetchLevel(dirFid: String): List<PanShareFile> {
                val list = mutableListOf<PanShareFile>()
                val seenFids = HashSet<String>()
                var page = 1
                var total = Int.MAX_VALUE
                while (page <= 10 && list.size < total) {
                    val detUrl = "$host/1/clouddrive/share/sharepage/detail?pr=$pr&fr=$fr" +
                        "&pwd_id=$pwdId&stoken=${URLEncoder.encode(stoken, "UTF-8")}" +
                        "&pdir_fid=$dirFid&force=0&_page=$page&_size=100&_fetch_banner=0&_fetch_share=0&_fetch_total=1&_sort=file_type:asc,file_name:asc"
                    val dReqBuilder = Request.Builder()
                        .url(detUrl)
                        .get()
                        .header("User-Agent", BROWSER_UA)
                        .header("Origin", origin)
                        .header("Referer", referer)
                    if (cookie.isNotBlank()) dReqBuilder.header("Cookie", cookie)

                    var pageCount = 0
                    fastBrowseClient.newCall(dReqBuilder.build()).execute().use { resp ->
                        val txt = resp.body?.string().orEmpty()
                        val j = JSONObject(txt)
                        val metaTotal = j.optJSONObject("metadata")?.optInt("_total", -1) ?: -1
                        if (metaTotal >= 0) total = metaTotal
                        val arr = j.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
                        pageCount = arr.length()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val fid = o.optString("fid").trim()
                            val name = o.optString("file_name").trim()
                            if (fid.isBlank() || name.isBlank() || !seenFids.add(fid)) continue
                            list.add(
                                PanShareFile(
                                    fid = fid,
                                    fileName = name,
                                    isDir = o.optBoolean("dir", false),
                                    sizeBytes = o.optLong("size", 0L),
                                    shareFidToken = o.optString("share_fid_token").trim(),
                                    pwdId = pwdId,
                                    stoken = stoken,
                                    provider = provider
                                )
                            )
                        }
                    }
                    if (pageCount < 100) break
                    page++
                }
                return list.sortedWith(
                    compareBy<PanShareFile> { !it.isDir }
                        .thenComparator { a, b -> naturalCompare(a.fileName, b.fileName) }
                )
            }

            var files = fetchLevel(pdirFid)
            if (autoDescend && pdirFid == "0") {
                var depth = 0
                while (depth < 4 && files.none { it.isVideo } && files.count { it.isDir } == 1) {
                    val onlyDir = files.first { it.isDir }
                    val child = fetchLevel(onlyDir.fid)
                    if (child.isEmpty()) break
                    if (shareTitle.isBlank()) shareTitle = onlyDir.fileName
                    files = child
                    depth++
                }
            }

            PanShareBrowseResponse(
                shareTitle = shareTitle,
                pwdId = pwdId,
                stoken = stoken,
                files = files
            )
        } catch (e: Exception) {
            Log.w(TAG, "browseQuarkOrUcShare failed: ${e.message}")
            PanShareBrowseResponse(errorMessage = "读取分享目录失败：${e.message}")
        }
    }

    /** 构造按需转存直连播放的 pan:// 标识（附带文件字节大小，避免不同剧的同名集数如 01.mkv 误复用撞车） */
    fun encodePanStreamRef(file: PanShareFile, subFile: PanShareFile? = null): String {
        val sb = StringBuilder(PAN_SCHEME)
            .append(file.provider.id).append("|")
            .append(file.pwdId).append("|")
            .append(URLEncoder.encode(file.stoken, "UTF-8")).append("|")
            .append(file.fid).append("|")
            .append(URLEncoder.encode(file.shareFidToken, "UTF-8")).append("|")
            .append(URLEncoder.encode(file.fileName, "UTF-8"))
        if (file.sizeBytes > 0L) {
            sb.append("|size=").append(file.sizeBytes)
        }
        if (subFile != null) {
            sb.append("|subFid=").append(subFile.fid)
            sb.append("|subTok=").append(URLEncoder.encode(subFile.shareFidToken, "UTF-8"))
            sb.append("|subName=").append(URLEncoder.encode(subFile.fileName, "UTF-8"))
            if (subFile.sizeBytes > 0L) {
                sb.append("|subSize=").append(subFile.sizeBytes)
            }
        }
        return sb.toString()
    }

    /** 将网盘分享当前目录下的所有视频打包为可连播 UiMovie（同目录字幕自动配对） */
    fun buildPlayableMovie(
        shareTitle: String,
        posterUrl: String,
        allFiles: List<PanShareFile>,
        clicked: PanShareFile
    ): Pair<UiMovie, Int> {
        val videos = allFiles.filter { it.isVideo }.ifEmpty { listOf(clicked) }
        val subs = allFiles.filter { it.isSubtitle }

        fun findSub(v: PanShareFile): PanShareFile? {
            if (subs.isEmpty()) return null
            val stem = v.fileName.substringBeforeLast('.').lowercase()
            return subs.firstOrNull { it.fileName.substringBeforeLast('.').lowercase() == stem }
                ?: subs.firstOrNull { it.fileName.lowercase().startsWith(stem) }
                ?: if (videos.size == 1) subs.firstOrNull() else null
        }

        val episodes = videos.mapIndexed { idx, v ->
            val sub = findSub(v)
            val badge = v.qualityBadge
            val title = buildString {
                append(CloudDriveRepository.cleanDisplayTitle(v.fileName))
                if (badge.isNotBlank()) append(" [").append(badge).append("]")
            }
            UiEpisode(index = idx + 1, title = title, streamUrl = encodePanStreamRef(v, sub))
        }

        val clickedIdx = videos.indexOfFirst { it.fid == clicked.fid }.takeIf { it >= 0 } ?: 0
        val title = if (videos.size == 1) CloudDriveRepository.cleanDisplayTitle(clicked.fileName)
        else shareTitle.ifBlank { CloudDriveRepository.cleanDisplayTitle(clicked.fileName) }

        val movie = UiMovie(
            id = "cloud_pan_${clicked.provider.id}_${clicked.pwdId}_${clicked.fid}",
            siteKey = "cloud_pan_${clicked.provider.id}",
            siteName = "${clicked.provider.label} · 真4K直连",
            title = title,
            posterUrl = posterUrl,
            year = "",
            category = "网盘4K",
            quality = clicked.qualityBadge.ifBlank { "原画" },
            pingMs = null,
            description = "${clicked.provider.label} · ${clicked.fileName}",
            episodeCount = episodes.size,
            preloadedLines = listOf(
                UiPlayLine(
                    name = "${clicked.provider.label}原画直连",
                    pingMs = null,
                    healthy = true,
                    episodes = episodes
                )
            )
        )
        return movie to (clickedIdx + 1)
    }

    /** 4) 播放器起播时执行：确保临时文件夹 -> 自动清理旧文件 -> 秒转存 -> 拿官方真 4K 原画直链（失败兜底云端转码流） */
    suspend fun resolvePanStream(context: Context, rawRef: String): PanResolveResult =
        withContext(Dispatchers.IO) {
            if (!isPanStreamUrl(rawRef)) return@withContext PanResolveResult(playableRawUrl = rawRef)

            val now = System.currentTimeMillis()
            resolveCache[rawRef]?.let { cached ->
                if (cached.expiresAtMs > now) return@withContext cached.result
                resolveCache.remove(rawRef)
            }

            val payload = rawRef.trim().substring(PAN_SCHEME.length)
            val parts = payload.split("|")
            val provider = NetdiskProvider.fromId(parts.getOrNull(0))
            val pwdId = parts.getOrNull(1).orEmpty()
            val stoken = runCatching { URLDecoder.decode(parts.getOrNull(2).orEmpty(), "UTF-8") }.getOrDefault("")
            val fid = parts.getOrNull(3).orEmpty()
            val fidToken = runCatching { URLDecoder.decode(parts.getOrNull(4).orEmpty(), "UTF-8") }.getOrDefault("")
            val targetFileName = runCatching { URLDecoder.decode(parts.getOrNull(5).orEmpty(), "UTF-8") }.getOrDefault("")
            val targetSize = parts.drop(6).firstOrNull { it.startsWith("size=") }?.substringAfter("size=")?.toLongOrNull() ?: 0L
            val subFid = parts.drop(6).firstOrNull { it.startsWith("subFid=") }?.substringAfter("subFid=")
            val subTok = parts.drop(6).firstOrNull { it.startsWith("subTok=") }?.substringAfter("subTok=")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault("") }
            val subName = parts.drop(6).firstOrNull { it.startsWith("subName=") }?.substringAfter("subName=")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault("") }
            val subSize = parts.drop(6).firstOrNull { it.startsWith("subSize=") }?.substringAfter("subSize=")?.toLongOrNull() ?: 0L

            val cookie = getCookie(context, provider)
            if (cookie.isBlank()) {
                return@withContext PanResolveResult(
                    errorMessage = "未设置 ${provider.label} ${provider.credentialName}：请点「网盘 -> 账号配置」用手机扫码粘贴一次即可秒播真 4K"
                )
            }
            if (pwdId.isBlank() || fid.isBlank()) {
                return@withContext PanResolveResult(errorMessage = "网盘视频参数不完整")
            }

            val preferTranscode = getPreferTranscode(context)

            // 分发至五大网盘各自原画/转码解析引擎
            when (provider) {
                NetdiskProvider.ALIYUN -> {
                    val res = resolveAliyunStream(context, cookie, pwdId, stoken, fid, targetFileName, targetSize, subFid, subName, subSize, preferTranscode)
                    if (!res.playableRawUrl.isNullOrBlank()) {
                        resolveCache[rawRef] = ResolvedCacheEntry(res, System.currentTimeMillis() + 15 * 60 * 1000L)
                    }
                    return@withContext res
                }
                NetdiskProvider.PAN115 -> {
                    val res = resolve115Stream(cookie, pwdId, stoken, fid, targetFileName, targetSize, preferTranscode)
                    if (!res.playableRawUrl.isNullOrBlank()) {
                        resolveCache[rawRef] = ResolvedCacheEntry(res, System.currentTimeMillis() + 15 * 60 * 1000L)
                    }
                    return@withContext res
                }
                NetdiskProvider.PAN123 -> {
                    val res = resolve123Stream(cookie, pwdId, fid, fidToken, targetSize, subFid, subTok, subSize)
                    if (!res.playableRawUrl.isNullOrBlank()) {
                        resolveCache[rawRef] = ResolvedCacheEntry(res, System.currentTimeMillis() + 15 * 60 * 1000L)
                    }
                    return@withContext res
                }
                NetdiskProvider.QUARK, NetdiskProvider.UC -> Unit
            }

            if (stoken.isBlank()) {
                return@withContext PanResolveResult(errorMessage = "网盘分享令牌缺失")
            }

            val (host, pr, fr) = driveApiHost(provider)
            val pcUa = if (provider == NetdiskProvider.QUARK) QUARK_PC_UA else UC_PC_UA
            val referer = if (provider == NetdiskProvider.QUARK) "https://pan.quark.cn/" else "https://drive.uc.cn/"
            val safeCookie = cookie.replace("|", "%7C")

            try {
                // Step A: 获取或创建「PrismCine临时」目录
                val tempDirFid = ensureTempFolder(provider, host, pr, fr, cookie, referer)
                    ?: return@withContext PanResolveResult(
                        errorMessage = "${provider.label} 登录态失效或无法创建临时目录，请重新更新 Cookie"
                    )

                // Step B: 按「文件名 + 字节大小」双核对复用临时目录已有文件（重播秒开且绝不误播不同剧的同名 01.mkv）
                val existingTempEntries = listTempFolderEntries(host, pr, fr, tempDirFid, cookie, referer)
                fun findCachedFid(name: String?, sizeBytes: Long): String? {
                    if (name.isNullOrBlank()) return null
                    return if (sizeBytes > 0L) {
                        existingTempEntries.firstOrNull { it.name == name && it.sizeBytes == sizeBytes }?.fid
                    } else {
                        existingTempEntries.firstOrNull { it.name == name }?.fid
                    }
                }
                var savedVideoFid = findCachedFid(targetFileName, targetSize)
                var savedSubFid = findCachedFid(subName, subSize)

                if (savedVideoFid.isNullOrBlank()) {
                    if (existingTempEntries.size >= MAX_TEMP_FILES) {
                        val protectedFids = setOfNotNull(savedSubFid)
                        deleteExcessTempEntries(host, pr, fr, existingTempEntries, protectedFids, cookie, referer)
                    }
                    val fidList = mutableListOf(fid)
                    val tokList = mutableListOf(fidToken)
                    val needSaveSub = !subFid.isNullOrBlank() && !subTok.isNullOrBlank() && savedSubFid.isNullOrBlank()
                    if (needSaveSub) {
                        fidList.add(subFid!!)
                        tokList.add(subTok!!)
                    }

                    val savedFids = saveShareFiles(host, pr, fr, pwdId, stoken, fidList, tokList, tempDirFid, cookie, referer)
                    if (savedFids.isEmpty()) {
                        return@withContext PanResolveResult(
                            errorMessage = "自动转存失败（网盘容量已满、分享已失效或 Cookie 过期）"
                        )
                    }
                    savedVideoFid = savedFids[0]
                    if (needSaveSub) {
                        savedSubFid = savedFids.getOrNull(1)
                    }
                } else if (!subFid.isNullOrBlank() && !subTok.isNullOrBlank() && savedSubFid.isNullOrBlank()) {
                    // Video already cached in temp folder; only save missing subtitle if needed
                    savedSubFid = saveShareFiles(
                        host, pr, fr, pwdId, stoken, listOf(subFid), listOf(subTok), tempDirFid, cookie, referer
                    ).firstOrNull()
                }

                // Step D: 并行拉取视频直链与外挂字幕直链，减少一次串行网络往返（默认 6 线程原画直连，失败或用户偏好时走云端转码秒播）
                val (playableUrl, subUrl) = coroutineScope {
                    val subDeferred = savedSubFid?.let { sf ->
                        async(Dispatchers.IO) {
                            fetchRawDownloadUrl(host, pr, fr, sf, cookie, pcUa, referer)
                        }
                    }
                    var resolvedPlayUrl: String? = null
                    if (preferTranscode) {
                        resolvedPlayUrl = fetchTranscodePlayUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer, safeCookie)
                    }
                    if (resolvedPlayUrl.isNullOrBlank()) {
                        val rawDownload = fetchRawDownloadUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer)
                        if (!rawDownload.isNullOrBlank()) {
                            resolvedPlayUrl = "$rawDownload|Referer=$referer|User-Agent=$pcUa|Cookie=$safeCookie"
                        }
                    }
                    if (resolvedPlayUrl.isNullOrBlank() && !preferTranscode) {
                        resolvedPlayUrl = fetchTranscodePlayUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer, safeCookie)
                    }
                    resolvedPlayUrl to subDeferred?.await()
                }

                if (playableUrl.isNullOrBlank()) {
                    return@withContext PanResolveResult(
                        errorMessage = "获取 ${provider.label} 4K 直链失败，请检查账号状态或切换「转码秒播」模式"
                    )
                }

                val finalRes = PanResolveResult(playableRawUrl = playableUrl, subtitleUrl = subUrl)
                resolveCache[rawRef] = ResolvedCacheEntry(finalRes, System.currentTimeMillis() + 15 * 60 * 1000L)
                finalRes
            } catch (e: Exception) {
                Log.w(TAG, "resolvePanStream failed: ${e.message}")
                PanResolveResult(errorMessage = "网盘直链解析异常：${e.message}")
            }
        }

    /** 后台静默预解析下一集（提前转存并缓存直链，自动连播切下一集 0 秒瞬开） */
    suspend fun preResolveNextEpisode(context: Context, nextStreamUrl: String?) {
        val raw = nextStreamUrl?.trim().orEmpty()
        if (!isPanStreamUrl(raw)) return
        val now = System.currentTimeMillis()
        if (resolveCache[raw]?.let { it.expiresAtMs > now } == true) return
        runCatching { resolvePanStream(context, raw) }
    }

    private fun listTempFolderEntries(
        host: String,
        pr: String,
        fr: String,
        tempDirFid: String,
        cookie: String,
        referer: String
    ): List<TempFileEntry> = runCatching {
        val listUrl = "$host/1/clouddrive/file/sort?pr=$pr&fr=$fr&pdir_fid=$tempDirFid&_page=1&_size=50&_fetch_total=1&_sort=updated_at:desc"
        val req = Request.Builder()
            .url(listUrl)
            .get()
            .header("User-Agent", BROWSER_UA)
            .header("Referer", referer)
            .header("Cookie", cookie)
            .build()
        val out = mutableListOf<TempFileEntry>()
        httpClient.newCall(req).execute().use { resp ->
            val arr = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("file_name").trim()
                val fid = o.optString("fid").trim()
                val size = o.optLong("size", 0L)
                if (name.isNotBlank() && fid.isNotBlank()) {
                    out.add(TempFileEntry(fid = fid, name = name, sizeBytes = size))
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private suspend fun ensureTempFolder(
        provider: NetdiskProvider,
        host: String,
        pr: String,
        fr: String,
        cookie: String,
        referer: String
    ): String? {
        val cacheKey = "${provider.id}_${cookie.hashCode()}"
        tempFolderCache[cacheKey]?.let { return it }

        return tempFolderMutex.withLock {
            tempFolderCache[cacheKey]?.let { return@withLock it }

            // 1) Look up root directory for existing TEMP_DIR_NAME
            val listUrl = "$host/1/clouddrive/file/sort?pr=$pr&fr=$fr&pdir_fid=0&_page=1&_size=100&_fetch_total=1&_fetch_sub_dirs=0&_sort=file_type:asc,updated_at:desc"
            val listReq = Request.Builder()
                .url(listUrl)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", referer)
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(listReq).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                if (j.optInt("status", 0) == 401 || j.optInt("code", 0) == 31001) return@withLock null
                val arr = j.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optBoolean("dir", false) && o.optString("file_name") == TEMP_DIR_NAME) {
                        val fid = o.optString("fid").trim()
                        if (fid.isNotBlank()) {
                            tempFolderCache[cacheKey] = fid
                            return@withLock fid
                        }
                    }
                }
            }

            // 2) Create TEMP_DIR_NAME if not found
            val createBody = JSONObject().apply {
                put("pdir_fid", "0")
                put("file_name", TEMP_DIR_NAME)
                put("dir_path", "")
                put("dir_init_lock", false)
            }.toString()
            val createReq = Request.Builder()
                .url("$host/1/clouddrive/file?pr=$pr&fr=$fr")
                .post(createBody.toRequestBody(JSON_MT))
                .header("User-Agent", BROWSER_UA)
                .header("Referer", referer)
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(createReq).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val fid = j.optJSONObject("data")?.optString("fid").orEmpty().trim()
                if (fid.isNotBlank()) {
                    tempFolderCache[cacheKey] = fid
                    return@withLock fid
                }
            }
            null
        }
    }

    private fun deleteExcessTempEntries(
        host: String,
        pr: String,
        fr: String,
        existingEntries: List<TempFileEntry>,
        protectedFids: Set<String>,
        cookie: String,
        referer: String
    ) {
        if (existingEntries.size < MAX_TEMP_FILES) return
        val toDelete = existingEntries
            .drop(MAX_TEMP_FILES / 2)
            .map { it.fid }
            .filter { it.isNotBlank() && it !in protectedFids }
        if (toDelete.isEmpty()) return
        runCatching {
            val delBody = JSONObject().apply {
                put("action_type", 2)
                put("filelist", JSONArray(toDelete))
                put("exclude_fids", JSONArray())
            }.toString()
            val delReq = Request.Builder()
                .url("$host/1/clouddrive/file/delete?pr=$pr&fr=$fr")
                .post(delBody.toRequestBody(JSON_MT))
                .header("User-Agent", BROWSER_UA)
                .header("Referer", referer)
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(delReq).execute().close()
        }
    }

    private suspend fun saveShareFiles(
        host: String,
        pr: String,
        fr: String,
        pwdId: String,
        stoken: String,
        fidList: List<String>,
        tokList: List<String>,
        toPdirFid: String,
        cookie: String,
        referer: String
    ): List<String> {
        val body = JSONObject().apply {
            put("fid_list", JSONArray(fidList))
            put("fid_token_list", JSONArray(tokList))
            put("to_pdir_fid", toPdirFid)
            put("pwd_id", pwdId)
            put("stoken", stoken)
            put("pdir_fid", "0")
            put("scene", "link")
        }.toString()

        val req = Request.Builder()
            .url("$host/1/clouddrive/share/sharepage/save?pr=$pr&fr=$fr")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", BROWSER_UA)
            .header("Referer", referer)
            .header("Cookie", cookie)
            .build()

        var taskId = ""
        httpClient.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string().orEmpty())
            val data = j.optJSONObject("data") ?: return emptyList()
            taskId = data.optString("task_id").trim()
            val instantFids = data.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")
            if (instantFids != null && instantFids.length() > 0) {
                return (0 until instantFids.length()).mapNotNull { instantFids.optString(it).takeIf { s -> s.isNotBlank() } }
            }
        }
        if (taskId.isBlank()) return emptyList()

        // Poll async save task until status == 2 (fast initial backoff saves 500ms~1.5s on startup)
        for (retry in 0 until 18) {
            delay(if (retry < 5) 120L else if (retry < 10) 220L else 350L)
            val taskUrl = "$host/1/clouddrive/task?pr=$pr&fr=$fr&task_id=$taskId&retry_index=$retry"
            val tReq = Request.Builder()
                .url(taskUrl)
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", referer)
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(tReq).execute().use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val status = data.optInt("status", 0)
                if (status == 2) {
                    val fids = data.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")
                    if (fids != null && fids.length() > 0) {
                        return (0 until fids.length()).mapNotNull { fids.optString(it).takeIf { s -> s.isNotBlank() } }
                    }
                    return emptyList()
                } else if (status == 3) {
                    return emptyList()
                }
            }
        }
        return emptyList()
    }

    private fun fetchRawDownloadUrl(
        host: String,
        pr: String,
        fr: String,
        savedFid: String,
        cookie: String,
        pcUa: String,
        referer: String
    ): String? {
        val body = JSONObject().apply {
            put("fids", JSONArray(listOf(savedFid)))
        }.toString()
        val req = Request.Builder()
            .url("$host/1/clouddrive/file/download?pr=$pr&fr=$fr")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", pcUa)
            .header("Referer", referer)
            .header("Cookie", cookie)
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val arr = j.optJSONArray("data") ?: return@use null
                val url = arr.optJSONObject(0)?.optString("download_url").orEmpty().trim()
                url.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            }
        }.getOrNull()
    }

    /** 兜底云端转码流（支持 4k / 2k / super / high 档位） */
    private fun fetchTranscodePlayUrl(
        host: String,
        pr: String,
        fr: String,
        savedFid: String,
        cookie: String,
        pcUa: String,
        referer: String,
        safeCookie: String
    ): String? {
        val body = JSONObject().apply {
            put("fid", savedFid)
            put("resolutions", "normal,low,high,super,2k,4k")
            put("supports", "fmp4,m3u8")
        }.toString()
        val req = Request.Builder()
            .url("$host/1/clouddrive/file/v2/play?pr=$pr&fr=$fr")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", pcUa)
            .header("Referer", referer)
            .header("Cookie", cookie)
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val list = j.optJSONObject("data")?.optJSONArray("video_list") ?: return@use null
                val priority = listOf("4k", "2k", "super", "high", "low", "normal")
                var bestUrl: String? = null
                var bestRank = Int.MAX_VALUE
                for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    val res = o.optString("resolution").lowercase()
                    val url = o.optJSONObject("video_info")?.optString("url").orEmpty().trim()
                    if (url.startsWith("http")) {
                        val rank = priority.indexOf(res).takeIf { it >= 0 } ?: 99
                        if (rank < bestRank) {
                            bestRank = rank
                            bestUrl = url
                        }
                    }
                }
                bestUrl?.let { "$it|Referer=$referer|User-Agent=$pcUa|Cookie=$safeCookie|NoProxy=1" }
            }
        }.getOrNull()
    }

    // ==================== 阿里云盘（Alipan）引擎：免登录逛目录 + Refresh Token 秒播真 4K / 免转存流 ====================

    private fun refreshAliyunSession(
        context: Context?,
        refreshToken: String,
        forceRefresh: Boolean = false
    ): AliyunAuthSession? {
        val clean = refreshToken.trim()
        if (clean.isBlank()) return null
        val key = clean.hashCode()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            aliyunAuthCache[key]?.let { if (it.expiresAtMs > now) return it }
        }
        val endpoints = listOf(
            "https://auth.alipan.com/v2/account/token",
            "https://api.aliyundrive.com/token/refresh"
        )
        val payload = JSONObject().apply {
            put("grant_type", "refresh_token")
            put("refresh_token", clean)
        }.toString()
        for (ep in endpoints) {
            val res = runCatching {
                val req = Request.Builder()
                    .url(ep)
                    .post(payload.toRequestBody(JSON_MT))
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", "https://www.alipan.com/")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val j = JSONObject(resp.body?.string().orEmpty())
                    val at = j.optString("access_token").trim()
                    if (at.isBlank()) return@use null
                    val driveId = j.optString("resource_drive_id").trim()
                        .ifBlank { j.optString("default_drive_id").trim() }
                    val nick = j.optString("nick_name").trim().ifBlank { j.optString("user_name").trim() }
                    val expSec = j.optLong("expires_in", 7200L).coerceAtLeast(300L)
                    val newRt = j.optString("refresh_token").trim()
                    if (context != null && newRt.isNotBlank() && newRt != clean) {
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putString(KEY_ALIYUN_TOKEN, newRt).apply()
                    }
                    AliyunAuthSession(at, driveId, nick, now + (expSec - 120L) * 1000L)
                }
            }.getOrNull()
            if (res != null) {
                aliyunAuthCache[key] = res
                return res
            }
        }
        return null
    }

    private fun fetchAliyunShareToken(shareId: String, passcode: String): String {
        val body = JSONObject().apply {
            put("share_id", shareId)
            put("share_pwd", passcode.trim())
        }.toString()
        val req = Request.Builder()
            .url("https://api.alipan.com/adrive/v3/share_link/get_share_token")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.alipan.com/")
            .build()
        return runCatching {
            fastBrowseClient.newCall(req).execute().use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optString("share_token").trim()
            }
        }.getOrDefault("")
    }

    private fun browseAliyunShare(
        shareId: String,
        passcode: String,
        pdirFid: String,
        existingStoken: String,
        autoDescend: Boolean
    ): PanShareBrowseResponse {
        return try {
            val stoken = existingStoken.ifBlank { fetchAliyunShareToken(shareId, passcode) }
            if (stoken.isBlank()) {
                return PanShareBrowseResponse(errorMessage = "阿里云盘分享已失效或需要提取码")
            }

            fun fetchLevel(dirId: String): List<PanShareFile> {
                val parentId = if (dirId == "0" || dirId.isBlank()) "root" else dirId
                val list = mutableListOf<PanShareFile>()
                val seen = HashSet<String>()
                var marker = ""
                var page = 0
                while (page < 6) {
                    val body = JSONObject().apply {
                        put("share_id", shareId)
                        put("parent_file_id", parentId)
                        put("limit", 100)
                        put("order_by", "name")
                        put("order_direction", "ASC")
                        if (marker.isNotBlank()) put("marker", marker)
                    }.toString()
                    val req = Request.Builder()
                        .url("https://api.alipan.com/adrive/v3/file/list_by_share")
                        .post(body.toRequestBody(JSON_MT))
                        .header("User-Agent", BROWSER_UA)
                        .header("Referer", "https://www.alipan.com/")
                        .header("x-share-token", stoken)
                        .build()
                    var nextMarker = ""
                    fastBrowseClient.newCall(req).execute().use { resp ->
                        val j = JSONObject(resp.body?.string().orEmpty())
                        nextMarker = j.optString("next_marker").trim()
                        val arr = j.optJSONArray("items") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val fid = o.optString("file_id").trim()
                            val name = o.optString("name").trim()
                            if (fid.isBlank() || name.isBlank() || !seen.add(fid)) continue
                            list.add(
                                PanShareFile(
                                    fid = fid,
                                    fileName = name,
                                    isDir = o.optString("type") == "folder",
                                    sizeBytes = o.optLong("size", 0L),
                                    shareFidToken = passcode,
                                    pwdId = shareId,
                                    stoken = stoken,
                                    provider = NetdiskProvider.ALIYUN
                                )
                            )
                        }
                    }
                    if (nextMarker.isBlank()) break
                    marker = nextMarker
                    page++
                }
                return list.sortedWith(
                    compareBy<PanShareFile> { !it.isDir }
                        .thenComparator { a, b -> naturalCompare(a.fileName, b.fileName) }
                )
            }

            var shareTitle = ""
            var files = fetchLevel(pdirFid)
            if (autoDescend && (pdirFid == "0" || pdirFid == "root")) {
                var depth = 0
                while (depth < 4 && files.none { it.isVideo } && files.count { it.isDir } == 1) {
                    val onlyDir = files.first { it.isDir }
                    val child = fetchLevel(onlyDir.fid)
                    if (child.isEmpty()) break
                    if (shareTitle.isBlank()) shareTitle = onlyDir.fileName
                    files = child
                    depth++
                }
            }
            PanShareBrowseResponse(shareTitle = shareTitle, pwdId = shareId, stoken = stoken, files = files)
        } catch (e: Exception) {
            Log.w(TAG, "browseAliyunShare failed: ${e.message}")
            PanShareBrowseResponse(errorMessage = "读取阿里云盘分享失败：${e.message}")
        }
    }

    private suspend fun ensureAliyunTempFolder(session: AliyunAuthSession): String? {
        val cacheKey = "aliyun_${session.driveId}"
        tempFolderCache[cacheKey]?.let { return it }
        return tempFolderMutex.withLock {
            tempFolderCache[cacheKey]?.let { return@withLock it }
            val listBody = JSONObject().apply {
                put("drive_id", session.driveId)
                put("parent_file_id", "root")
                put("limit", 100)
                put("type", "folder")
            }.toString()
            val listReq = Request.Builder()
                .url("https://api.alipan.com/adrive/v3/file/list")
                .post(listBody.toRequestBody(JSON_MT))
                .header("Authorization", "Bearer ${session.accessToken}")
                .header("User-Agent", BROWSER_UA)
                .build()
            runCatching {
                httpClient.newCall(listReq).execute().use { resp ->
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("items") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("type") == "folder" && o.optString("name") == TEMP_DIR_NAME) {
                            val id = o.optString("file_id").trim()
                            if (id.isNotBlank()) {
                                tempFolderCache[cacheKey] = id
                                return@withLock id
                            }
                        }
                    }
                }
            }
            val createBody = JSONObject().apply {
                put("drive_id", session.driveId)
                put("parent_file_id", "root")
                put("name", TEMP_DIR_NAME)
                put("type", "folder")
                put("check_name_mode", "refuse")
            }.toString()
            val createReq = Request.Builder()
                .url("https://api.alipan.com/adrive/v2/file/createWithFolders")
                .post(createBody.toRequestBody(JSON_MT))
                .header("Authorization", "Bearer ${session.accessToken}")
                .header("User-Agent", BROWSER_UA)
                .build()
            runCatching {
                httpClient.newCall(createReq).execute().use { resp ->
                    val id = JSONObject(resp.body?.string().orEmpty()).optString("file_id").trim()
                    if (id.isNotBlank()) {
                        tempFolderCache[cacheKey] = id
                        return@withLock id
                    }
                }
            }
            null
        }
    }

    private fun fetchAliyunPreviewPlayUrl(
        accessToken: String,
        shareToken: String,
        shareId: String,
        fileId: String
    ): String? {
        val body = JSONObject().apply {
            put("share_id", shareId)
            put("category", "live_transcoding")
            put("file_id", fileId)
            put("template_id", "")
        }.toString()
        val req = Request.Builder()
            .url("https://api.alipan.com/v2/file/get_share_link_video_preview_play_info")
            .post(body.toRequestBody(JSON_MT))
            .header("Authorization", "Bearer $accessToken")
            .header("x-share-token", shareToken)
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.alipan.com/")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val tasks = j.optJSONObject("video_preview_play_info")
                    ?.optJSONArray("live_transcoding_task_list") ?: return@use null
                val order = listOf("QHD", "FHD", "HD", "SD", "LD")
                var bestUrl: String? = null
                var bestRank = Int.MAX_VALUE
                for (i in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(i) ?: continue
                    val u = t.optString("url").trim()
                    if (u.startsWith("http")) {
                        val tid = t.optString("template_id").uppercase()
                        val rank = order.indexOf(tid).takeIf { it >= 0 } ?: 99
                        if (rank < bestRank) {
                            bestRank = rank
                            bestUrl = u
                        }
                    }
                }
                bestUrl?.let { "$it|Referer=https://www.alipan.com/|User-Agent=$BROWSER_UA|NoProxy=1" }
            }
        }.getOrNull()
    }

    private fun fetchAliyunDownloadUrl(accessToken: String, driveId: String, fileId: String): String? {
        val body = JSONObject().apply {
            put("drive_id", driveId)
            put("file_id", fileId)
            put("expire_sec", 14400)
        }.toString()
        val req = Request.Builder()
            .url("https://api.alipan.com/v2/file/get_download_url")
            .post(body.toRequestBody(JSON_MT))
            .header("Authorization", "Bearer $accessToken")
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.alipan.com/")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val u = JSONObject(resp.body?.string().orEmpty()).optString("url").trim()
                u.takeIf { it.startsWith("http") }
            }
        }.getOrNull()
    }

    private suspend fun resolveAliyunStream(
        context: Context,
        refreshToken: String,
        shareId: String,
        rawStoken: String,
        fileId: String,
        fileName: String,
        fileSize: Long,
        subFid: String?,
        subName: String?,
        subSize: Long,
        preferTranscode: Boolean
    ): PanResolveResult {
        val session = refreshAliyunSession(context, refreshToken)
            ?: return PanResolveResult(errorMessage = "阿里云盘 Refresh Token 已失效，请重新配置")
        val stoken = rawStoken.ifBlank { fetchAliyunShareToken(shareId, "") }
        if (stoken.isBlank()) return PanResolveResult(errorMessage = "阿里云盘分享已失效")

        // 转码秒播模式：零转存直接走云端高清/超清流
        if (preferTranscode) {
            fetchAliyunPreviewPlayUrl(session.accessToken, stoken, shareId, fileId)?.let {
                return PanResolveResult(playableRawUrl = it)
            }
        }

        // 真 4K 原画直连模式：自动转存至「PrismCine临时」（同名+大小复用，超限自动清理）
        if (session.driveId.isNotBlank()) {
            val tempDirId = ensureAliyunTempFolder(session)
            if (!tempDirId.isNullOrBlank()) {
                val existing = mutableListOf<TempFileEntry>()
                runCatching {
                    val lb = JSONObject().apply {
                        put("drive_id", session.driveId)
                        put("parent_file_id", tempDirId)
                        put("limit", 50)
                        put("order_by", "updated_at")
                        put("order_direction", "DESC")
                    }.toString()
                    val lr = Request.Builder()
                        .url("https://api.alipan.com/adrive/v3/file/list")
                        .post(lb.toRequestBody(JSON_MT))
                        .header("Authorization", "Bearer ${session.accessToken}")
                        .header("User-Agent", BROWSER_UA)
                        .build()
                    httpClient.newCall(lr).execute().use { resp ->
                        val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("items") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val id = o.optString("file_id").trim()
                            val n = o.optString("name").trim()
                            if (id.isNotBlank() && n.isNotBlank()) {
                                existing.add(TempFileEntry(id, n, o.optLong("size", 0L)))
                            }
                        }
                    }
                }
                fun findCached(n: String?, sz: Long): String? =
                    if (n.isNullOrBlank()) null
                    else if (sz > 0L) existing.firstOrNull { it.name == n && it.sizeBytes == sz }?.fid
                    else existing.firstOrNull { it.name == n }?.fid

                var savedVidId = findCached(fileName, fileSize)
                var savedSubId = findCached(subName, subSize)

                if (savedVidId.isNullOrBlank()) {
                    // Clean oldest half if temp dir exceeds MAX_TEMP_FILES
                    if (existing.size >= MAX_TEMP_FILES) {
                        existing.drop(MAX_TEMP_FILES / 2).forEach { old ->
                            if (old.fid != savedSubId) {
                                runCatching {
                                    val db = JSONObject().apply {
                                        put("drive_id", session.driveId)
                                        put("file_id", old.fid)
                                    }.toString()
                                    val dr = Request.Builder()
                                        .url("https://api.alipan.com/v2/recyclebin/trash")
                                        .post(db.toRequestBody(JSON_MT))
                                        .header("Authorization", "Bearer ${session.accessToken}")
                                        .build()
                                    httpClient.newCall(dr).execute().close()
                                }
                            }
                        }
                    }
                    fun copyFromShare(srcFileId: String): String? {
                        val cb = JSONObject().apply {
                            put("share_id", shareId)
                            put("file_id", srcFileId)
                            put("to_drive_id", session.driveId)
                            put("to_parent_file_id", tempDirId)
                            put("auto_rename", true)
                        }.toString()
                        val cr = Request.Builder()
                            .url("https://api.alipan.com/adrive/v2/file/copy")
                            .post(cb.toRequestBody(JSON_MT))
                            .header("Authorization", "Bearer ${session.accessToken}")
                            .header("x-share-token", stoken)
                            .header("User-Agent", BROWSER_UA)
                            .build()
                        return runCatching {
                            httpClient.newCall(cr).execute().use { resp ->
                                JSONObject(resp.body?.string().orEmpty()).optString("file_id").trim().takeIf { it.isNotBlank() }
                            }
                        }.getOrNull()
                    }
                    savedVidId = copyFromShare(fileId)
                    if (!subFid.isNullOrBlank() && savedSubId.isNullOrBlank()) {
                        savedSubId = copyFromShare(subFid)
                    }
                }

                if (!savedVidId.isNullOrBlank()) {
                    val rawUrl = fetchAliyunDownloadUrl(session.accessToken, session.driveId, savedVidId)
                    if (!rawUrl.isNullOrBlank()) {
                        val subUrl = savedSubId?.let { fetchAliyunDownloadUrl(session.accessToken, session.driveId, it) }
                        return PanResolveResult(
                            playableRawUrl = "$rawUrl|Referer=https://www.alipan.com/|User-Agent=$BROWSER_UA",
                            subtitleUrl = subUrl
                        )
                    }
                }
            }
        }

        // 兜底零转存云端转码流
        fetchAliyunPreviewPlayUrl(session.accessToken, stoken, shareId, fileId)?.let {
            return PanResolveResult(playableRawUrl = it)
        }
        return PanResolveResult(errorMessage = "阿里云盘 4K 直链获取失败，请检查 Refresh Token 或网盘容量")
    }

    // ==================== 115 网盘引擎：免登录浏览分享 + Cookie 自动转存真 4K 原画/高码率流 ====================

    private fun browse115Share(
        context: Context,
        shareCode: String,
        passcode: String,
        pdirCid: String,
        autoDescend: Boolean
    ): PanShareBrowseResponse {
        val cookie = getCookie(context, NetdiskProvider.PAN115)
        return try {
            var shareTitle = ""
            fun fetchLevel(cid: String): List<PanShareFile> {
                val list = mutableListOf<PanShareFile>()
                val seen = HashSet<String>()
                var offset = 0
                var count = Int.MAX_VALUE
                var page = 0
                while (page < 6 && list.size < count) {
                    val url = "https://webapi.115.com/share/snap?share_code=${URLEncoder.encode(shareCode, "UTF-8")}" +
                        "&receive_code=${URLEncoder.encode(passcode, "UTF-8")}&offset=$offset&limit=100&cid=$cid"
                    val rb = Request.Builder()
                        .url(url)
                        .get()
                        .header("User-Agent", BROWSER_UA)
                        .header("Referer", "https://115.com/")
                    if (cookie.isNotBlank()) rb.header("Cookie", cookie)
                    var pageSize = 0
                    fastBrowseClient.newCall(rb.build()).execute().use { resp ->
                        val j = JSONObject(resp.body?.string().orEmpty())
                        if (!j.optBoolean("state", false)) return@use
                        val data = j.optJSONObject("data") ?: return@use
                        if (shareTitle.isBlank()) {
                            shareTitle = data.optJSONObject("shareinfo")?.optString("share_title").orEmpty().trim()
                        }
                        count = data.optInt("count", 0)
                        val arr = data.optJSONArray("list") ?: JSONArray()
                        pageSize = arr.length()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val fid = o.optString("fid").trim()
                            val subCid = o.optString("cid").trim()
                            val name = o.optString("n").trim()
                            val isDir = fid.isBlank()
                            val id = if (isDir) subCid else fid
                            if (id.isBlank() || name.isBlank() || !seen.add(id)) continue
                            list.add(
                                PanShareFile(
                                    fid = id,
                                    fileName = name,
                                    isDir = isDir,
                                    sizeBytes = o.optLong("s", 0L),
                                    shareFidToken = o.optString("pc").trim(),
                                    pwdId = shareCode,
                                    stoken = passcode,
                                    provider = NetdiskProvider.PAN115
                                )
                            )
                        }
                    }
                    if (pageSize < 100) break
                    offset += pageSize
                    page++
                }
                return list.sortedWith(
                    compareBy<PanShareFile> { !it.isDir }
                        .thenComparator { a, b -> naturalCompare(a.fileName, b.fileName) }
                )
            }

            var files = fetchLevel(if (pdirCid.isBlank()) "0" else pdirCid)
            if (autoDescend && (pdirCid == "0" || pdirCid.isBlank())) {
                var depth = 0
                while (depth < 4 && files.none { it.isVideo } && files.count { it.isDir } == 1) {
                    val onlyDir = files.first { it.isDir }
                    val child = fetchLevel(onlyDir.fid)
                    if (child.isEmpty()) break
                    if (shareTitle.isBlank()) shareTitle = onlyDir.fileName
                    files = child
                    depth++
                }
            }
            if (files.isEmpty()) {
                PanShareBrowseResponse(errorMessage = "115 分享已失效或需要提取码")
            } else {
                PanShareBrowseResponse(shareTitle = shareTitle, pwdId = shareCode, stoken = passcode, files = files)
            }
        } catch (e: Exception) {
            Log.w(TAG, "browse115Share failed: ${e.message}")
            PanShareBrowseResponse(errorMessage = "读取 115 分享失败：${e.message}")
        }
    }

    private suspend fun ensure115TempFolder(cookie: String): String? {
        val cacheKey = "115_${cookie.hashCode()}"
        tempFolderCache[cacheKey]?.let { return it }
        return tempFolderMutex.withLock {
            tempFolderCache[cacheKey]?.let { return@withLock it }
            val listReq = Request.Builder()
                .url("https://webapi.115.com/files?aid=1&cid=0&o=user_ptime&asc=0&offset=0&show_dir=1&limit=100&format=json")
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            runCatching {
                httpClient.newCall(listReq).execute().use { resp ->
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("fid").isBlank() && o.optString("n") == TEMP_DIR_NAME) {
                            val cid = o.optString("cid").trim()
                            if (cid.isNotBlank()) {
                                tempFolderCache[cacheKey] = cid
                                return@withLock cid
                            }
                        }
                    }
                }
            }
            val form = FormBody.Builder()
                .add("pid", "0")
                .add("cname", TEMP_DIR_NAME)
                .build()
            val createReq = Request.Builder()
                .url("https://webapi.115.com/files/add")
                .post(form)
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            runCatching {
                httpClient.newCall(createReq).execute().use { resp ->
                    val cid = JSONObject(resp.body?.string().orEmpty()).optString("cid").trim()
                    if (cid.isNotBlank()) {
                        tempFolderCache[cacheKey] = cid
                        return@withLock cid
                    }
                }
            }
            null
        }
    }

    private fun list115TempFolder(cookie: String, tempCid: String): List<TempFileEntry> = runCatching {
        val req = Request.Builder()
            .url("https://webapi.115.com/files?aid=1&cid=$tempCid&o=user_ptime&asc=0&offset=0&show_dir=0&limit=50&format=json")
            .get()
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://115.com/")
            .header("Cookie", cookie)
            .build()
        val out = mutableListOf<TempFileEntry>()
        httpClient.newCall(req).execute().use { resp ->
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fid = o.optString("fid").trim()
                val name = o.optString("n").trim()
                val pc = o.optString("pc").trim()
                if (fid.isNotBlank() && name.isNotBlank()) {
                    out.add(TempFileEntry(fid = fid, name = name, sizeBytes = o.optLong("s", 0L), pickCode = pc))
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private suspend fun resolve115Stream(
        cookie: String,
        shareCode: String,
        passcode: String,
        fileId: String,
        fileName: String,
        fileSize: Long,
        preferTranscode: Boolean
    ): PanResolveResult {
        val tempCid = ensure115TempFolder(cookie)
            ?: return PanResolveResult(errorMessage = "115 登录态失效或无法创建临时目录，请重新粘贴 115 Cookie")

        var existing = list115TempFolder(cookie, tempCid)
        fun findEntry(): TempFileEntry? =
            if (fileSize > 0L) existing.firstOrNull { it.name == fileName && it.sizeBytes == fileSize }
            else existing.firstOrNull { it.name == fileName }

        var entry = findEntry()
        if (entry == null) {
            // Prune oldest half if temp dir exceeds MAX_TEMP_FILES
            if (existing.size >= MAX_TEMP_FILES) {
                val toDel = existing.drop(MAX_TEMP_FILES / 2)
                runCatching {
                    val fb = FormBody.Builder().add("pid", tempCid)
                    toDel.forEachIndexed { idx, it -> fb.add("fid[$idx]", it.fid) }
                    val dr = Request.Builder()
                        .url("https://webapi.115.com/rb/delete")
                        .post(fb.build())
                        .header("User-Agent", BROWSER_UA)
                        .header("Referer", "https://115.com/")
                        .header("Cookie", cookie)
                        .build()
                    httpClient.newCall(dr).execute().close()
                }
            }
            val recvForm = FormBody.Builder()
                .add("share_code", shareCode)
                .add("receive_code", passcode)
                .add("file_id", fileId)
                .add("cid", tempCid)
                .build()
            val recvReq = Request.Builder()
                .url("https://webapi.115.com/share/receive")
                .post(recvForm)
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            val savedOk = runCatching {
                httpClient.newCall(recvReq).execute().use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optBoolean("state", false)
                }
            }.getOrDefault(false)
            if (!savedOk) {
                return PanResolveResult(errorMessage = "115 自动转存失败（分享失效、需要提取码或 Cookie 过期）")
            }
            delay(350L)
            existing = list115TempFolder(cookie, tempCid)
            entry = findEntry() ?: existing.firstOrNull()
        }

        val pc = entry?.pickCode.orEmpty()
        if (pc.isBlank()) return PanResolveResult(errorMessage = "115 转存后未获取到文件 pick_code")
        val safeCookie = cookie.replace("|", "%7C")

        fun fetch115Direct(): String? = runCatching {
            val req = Request.Builder()
                .url("https://webapi.115.com/files/download?pickcode=$pc")
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val u = JSONObject(resp.body?.string().orEmpty()).optString("file_url").trim()
                u.takeIf { it.startsWith("http") }
            }
        }.getOrNull()

        fun fetch115VideoM3u8(): String? = runCatching {
            val req = Request.Builder()
                .url("https://webapi.115.com/files/video?pickcode=$pc&share_id=0&local=1")
                .get()
                .header("User-Agent", BROWSER_UA)
                .header("Referer", "https://115.com/")
                .header("Cookie", cookie)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val u = j.optString("video_url").trim()
                u.takeIf { it.startsWith("http") }
            }
        }.getOrNull()

        val (chosen, isTranscode) = if (preferTranscode) {
            val m3u8 = fetch115VideoM3u8()
            if (!m3u8.isNullOrBlank()) m3u8 to true else fetch115Direct() to false
        } else {
            val direct = fetch115Direct()
            if (!direct.isNullOrBlank()) direct to false else fetch115VideoM3u8() to true
        }
        return if (!chosen.isNullOrBlank()) {
            val proxyFlag = if (isTranscode) "|NoProxy=1" else ""
            PanResolveResult(playableRawUrl = "$chosen|Referer=https://115.com/|User-Agent=$BROWSER_UA|Cookie=$safeCookie$proxyFlag")
        } else {
            PanResolveResult(errorMessage = "获取 115 播放直链失败，请检查 115 账号登录态或 VIP 权限")
        }
    }

    // ==================== 123 云盘引擎：不限速免登录逛目录 + 账号:密码/Token 零转存直链 4K ====================

    private fun ensure123BearerToken(credential: String, forceRefresh: Boolean = false): String? {
        val clean = credential.trim()
        if (clean.isBlank()) return null
        val rawNoPrefix = clean.removePrefix("Bearer ").removePrefix("bearer ").trim()
        // If user entered "phone:password", sign in to obtain JWT token
        if (!rawNoPrefix.contains(":")) return rawNoPrefix

        val key = rawNoPrefix.hashCode()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            pan123AuthCache[key]?.let { if (it.expiresAtMs > now) return it.bearerToken }
        }
        val passport = rawNoPrefix.substringBefore(':').trim()
        val password = rawNoPrefix.substringAfter(':')
        val body = JSONObject().apply {
            put("passport", passport)
            put("password", password)
            put("remember", true)
        }.toString()
        val req = Request.Builder()
            .url("https://login.123pan.com/api/user/sign_in")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.123pan.com/")
            .header("platform", "android")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val tk = j.optJSONObject("data")?.optString("token").orEmpty().trim()
                if (tk.isNotBlank()) {
                    pan123AuthCache[key] = Pan123AuthSession(tk, now + 12 * 3600 * 1000L)
                    tk
                } else null
            }
        }.getOrNull()
    }

    private fun browse123Share(
        shareKey: String,
        passcode: String,
        pdirId: String,
        autoDescend: Boolean
    ): PanShareBrowseResponse {
        return try {
            var shareTitle = ""
            fun fetchLevel(parentId: String): List<PanShareFile> {
                val pid = parentId.ifBlank { "0" }
                val list = mutableListOf<PanShareFile>()
                val seen = HashSet<String>()
                var page = 1
                while (page <= 6) {
                    val url = "https://www.123pan.com/b/api/share/get?limit=100&next=1&orderBy=file_name&orderDirection=asc" +
                        "&shareKey=${URLEncoder.encode(shareKey, "UTF-8")}" +
                        "&SharePwd=${URLEncoder.encode(passcode, "UTF-8")}" +
                        "&ParentFileId=$pid&Page=$page"
                    val req = Request.Builder()
                        .url(url)
                        .get()
                        .header("User-Agent", BROWSER_UA)
                        .header("Referer", "https://www.123pan.com/")
                        .header("platform", "android")
                        .build()
                    var pageSize = 0
                    fastBrowseClient.newCall(req).execute().use { resp ->
                        val j = JSONObject(resp.body?.string().orEmpty())
                        if (j.optInt("code", -1) != 0) return@use
                        val arr = j.optJSONObject("data")?.optJSONArray("InfoList") ?: JSONArray()
                        pageSize = arr.length()
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val fid = o.optLong("FileId", 0L).takeIf { it > 0L }?.toString().orEmpty()
                            val name = o.optString("FileName").trim()
                            if (fid.isBlank() || name.isBlank() || !seen.add(fid)) continue
                            val isDir = o.optInt("Type", 0) == 1
                            val s3Flag = o.optString("S3KeyFlag").trim()
                            val etag = o.optString("Etag").trim()
                            // Pack S3KeyFlag + Etag into shareFidToken for zero-save direct 4K download
                            val metaToken = "$s3Flag::$etag"
                            list.add(
                                PanShareFile(
                                    fid = fid,
                                    fileName = name,
                                    isDir = isDir,
                                    sizeBytes = o.optLong("Size", 0L),
                                    shareFidToken = metaToken,
                                    pwdId = shareKey,
                                    stoken = passcode,
                                    provider = NetdiskProvider.PAN123
                                )
                            )
                        }
                    }
                    if (pageSize < 100) break
                    page++
                }
                return list.sortedWith(
                    compareBy<PanShareFile> { !it.isDir }
                        .thenComparator { a, b -> naturalCompare(a.fileName, b.fileName) }
                )
            }

            var files = fetchLevel(pdirId)
            if (autoDescend && (pdirId == "0" || pdirId.isBlank())) {
                var depth = 0
                while (depth < 4 && files.none { it.isVideo } && files.count { it.isDir } == 1) {
                    val onlyDir = files.first { it.isDir }
                    val child = fetchLevel(onlyDir.fid)
                    if (child.isEmpty()) break
                    if (shareTitle.isBlank()) shareTitle = onlyDir.fileName
                    files = child
                    depth++
                }
            }
            if (files.isEmpty()) {
                PanShareBrowseResponse(errorMessage = "123 云盘分享已失效或需要提取码")
            } else {
                PanShareBrowseResponse(shareTitle = shareTitle, pwdId = shareKey, stoken = passcode, files = files)
            }
        } catch (e: Exception) {
            Log.w(TAG, "browse123Share failed: ${e.message}")
            PanShareBrowseResponse(errorMessage = "读取 123 云盘分享失败：${e.message}")
        }
    }

    private fun fetch123DirectUrl(
        bearerToken: String,
        shareKey: String,
        fileIdStr: String,
        metaToken: String,
        sizeBytes: Long
    ): String? {
        val fidLong = fileIdStr.toLongOrNull() ?: return null
        val s3Flag = metaToken.substringBefore("::")
        val etag = metaToken.substringAfter("::", "")
        val body = JSONObject().apply {
            put("ShareKey", shareKey)
            put("FileID", fidLong)
            put("S3keyFlag", s3Flag)
            put("Size", sizeBytes)
            put("Etag", etag)
        }.toString()
        val rb = Request.Builder()
            .url("https://www.123pan.com/b/api/share/download/info")
            .post(body.toRequestBody(JSON_MT))
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.123pan.com/")
            .header("platform", "android")
        if (bearerToken.isNotBlank()) rb.header("Authorization", "Bearer $bearerToken")
        return runCatching {
            httpClient.newCall(rb.build()).execute().use { resp ->
                val j = JSONObject(resp.body?.string().orEmpty())
                val rawUrl = j.optJSONObject("data")?.optString("DownloadURL").orEmpty().trim()
                if (!rawUrl.startsWith("http")) return@use null
                // Decode base64 "params=" redirect URL if 123 returns a jump wrapper
                if (rawUrl.contains("params=")) {
                    val b64 = rawUrl.substringAfter("params=").substringBefore('&')
                    val decoded = runCatching {
                        String(Base64.decode(URLDecoder.decode(b64, "UTF-8"), Base64.DEFAULT), Charsets.UTF_8).trim()
                    }.getOrDefault("")
                    if (decoded.startsWith("http")) return@use decoded
                }
                rawUrl
            }
        }.getOrNull()
    }

    private fun resolve123Stream(
        credential: String,
        shareKey: String,
        fileId: String,
        metaToken: String,
        fileSize: Long,
        subFid: String?,
        subMetaToken: String?,
        subSize: Long
    ): PanResolveResult {
        val token = ensure123BearerToken(credential)
            ?: return PanResolveResult(errorMessage = "123 云盘登录凭证无效，请填「手机号:密码」或有效 Bearer Token")
        val vidUrl = fetch123DirectUrl(token, shareKey, fileId, metaToken, fileSize)
            ?: return PanResolveResult(errorMessage = "获取 123 云盘直链失败，请检查账号或换一条分享")
        val subUrl = if (!subFid.isNullOrBlank() && !subMetaToken.isNullOrBlank()) {
            fetch123DirectUrl(token, shareKey, subFid, subMetaToken, subSize)
        } else null
        return PanResolveResult(
            playableRawUrl = "$vidUrl|Referer=https://www.123pan.com/|User-Agent=$BROWSER_UA",
            subtitleUrl = subUrl
        )
    }

    // ==================== 官方 App 直接扫码登录引擎（夸克 / UC / 阿里云盘 / 115） ====================

    /** 申请指定网盘的官方 App 扫码登录二维码会话 */
    suspend fun createQrLoginSession(provider: NetdiskProvider): Result<PanQrSession> =
        withContext(Dispatchers.IO) {
            runCatching {
                when (provider) {
                    NetdiskProvider.QUARK -> {
                        val rid = java.util.UUID.randomUUID().toString()
                        val url = "https://uop.quark.cn/cas/ajax/getTokenForQrcodeLogin?client_id=532&v=1.2&request_id=$rid"
                        val req = Request.Builder()
                            .url(url)
                            .get()
                            .header("User-Agent", BROWSER_UA)
                            .header("Referer", "https://pan.quark.cn/")
                            .build()
                        fastBrowseClient.newCall(req).execute().use { resp ->
                            val j = JSONObject(resp.body?.string().orEmpty())
                            val token = j.optJSONObject("data")?.optJSONObject("members")?.optString("token").orEmpty().trim()
                            require(token.isNotBlank()) { "夸克二维码申请失败（${j.optString("message")}）" }
                            val qrUrl = "https://su.quark.cn/4_eMHBJ?token=$token&client_id=532&ssb=weblogin&uc_param_str=&uc_biz_str=S%3Acustom%7COPT%3ASAREA%400%7COPT%3AIMMERSIVE%401%7COPT%3ABACK_BTN_STYLE%400"
                            PanQrSession(NetdiskProvider.QUARK, qrUrl, token, extra1 = rid)
                        }
                    }

                    NetdiskProvider.UC -> {
                        val rid = java.util.UUID.randomUUID().toString()
                        val url = "https://api.open.uc.cn/cas/ajax/getTokenForQrcodeLogin?client_id=381&v=1.2&request_id=$rid"
                        val req = Request.Builder()
                            .url(url)
                            .get()
                            .header("User-Agent", BROWSER_UA)
                            .header("Referer", "https://drive.uc.cn/")
                            .build()
                        fastBrowseClient.newCall(req).execute().use { resp ->
                            val j = JSONObject(resp.body?.string().orEmpty())
                            val token = j.optJSONObject("data")?.optJSONObject("members")?.optString("token").orEmpty().trim()
                            require(token.isNotBlank()) { "UC 二维码申请失败（${j.optString("message")}）" }
                            val qrUrl = "https://su.uc.cn/1_n0ZCv?uc_param_str=dsdnfrpfbivesscpgimibtbmnijblauputogpintnwktprchmt&token=$token&client_id=381&uc_biz_str=S%3Acustom%7CC%3Atitlebar_fix"
                            PanQrSession(NetdiskProvider.UC, qrUrl, token, extra1 = rid)
                        }
                    }

                    NetdiskProvider.ALIYUN -> {
                        val url = "https://passport.aliyundrive.com/newlogin/qrcode/generate.do?appName=aliyun_drive&fromSite=52&appEntrance=web"
                        val req = Request.Builder()
                            .url(url)
                            .get()
                            .header("User-Agent", BROWSER_UA)
                            .header("Referer", "https://www.alipan.com/")
                            .build()
                        fastBrowseClient.newCall(req).execute().use { resp ->
                            val data = JSONObject(resp.body?.string().orEmpty())
                                .optJSONObject("content")?.optJSONObject("data")
                            val codeContent = data?.optString("codeContent").orEmpty().trim()
                            val ck = data?.optString("ck").orEmpty().trim()
                            val t = data?.optLong("t", 0L)?.toString().orEmpty()
                            require(codeContent.isNotBlank() && ck.isNotBlank()) { "阿里云盘二维码申请失败" }
                            PanQrSession(NetdiskProvider.ALIYUN, codeContent, token = ck, extra1 = t)
                        }
                    }

                    NetdiskProvider.PAN115 -> {
                        val req = Request.Builder()
                            .url("https://qrcodeapi.115.com/api/1.0/web/1.0/token")
                            .get()
                            .header("User-Agent", BROWSER_UA)
                            .header("Referer", "https://115.com/")
                            .build()
                        fastBrowseClient.newCall(req).execute().use { resp ->
                            val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                            val uid = data?.optString("uid").orEmpty().trim()
                            val time = data?.optLong("time", 0L)?.toString().orEmpty()
                            val sign = data?.optString("sign").orEmpty().trim()
                            val qr = data?.optString("qrcode").orEmpty().trim().ifBlank { "https://115.com/scan/dg-$uid" }
                            require(uid.isNotBlank() && sign.isNotBlank()) { "115 二维码申请失败" }
                            PanQrSession(NetdiskProvider.PAN115, qr, token = uid, extra1 = time, extra2 = sign)
                        }
                    }

                    NetdiskProvider.PAN123 -> error("123 云盘请直接输入「手机号:密码」或手机局域网推送")
                }
            }
        }

    /** 轮询一次官方 App 扫码状态；确认登录后自动换取完整 Cookie / Refresh Token */
    suspend fun pollQrLogin(session: PanQrSession): PanQrPollResult =
        withContext(Dispatchers.IO) {
            try {
                when (session.provider) {
                    NetdiskProvider.QUARK -> pollQuarkOrUcQr(session, isQuark = true)
                    NetdiskProvider.UC -> pollQuarkOrUcQr(session, isQuark = false)
                    NetdiskProvider.ALIYUN -> pollAliyunQr(session)
                    NetdiskProvider.PAN115 -> poll115Qr(session)
                    NetdiskProvider.PAN123 -> PanQrPollResult(PanQrPollState.ERROR, message = "暂不支持")
                }
            } catch (e: Exception) {
                Log.w(TAG, "pollQrLogin(${session.provider.id}) error: ${e.message}")
                PanQrPollResult(PanQrPollState.WAITING, message = "等待扫码中…")
            }
        }

    private fun mergeSetCookies(target: LinkedHashMap<String, String>, headers: List<String>) {
        headers.forEach { raw ->
            val pair = raw.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq).trim()
                val v = pair.substring(eq + 1).trim()
                if (k.isNotBlank() && v.isNotBlank() && !v.equals("deleted", ignoreCase = true)) {
                    target[k] = v
                }
            }
        }
    }

    private fun pollQuarkOrUcQr(session: PanQrSession, isQuark: Boolean): PanQrPollResult {
        val pollUrl = if (isQuark) {
            "https://uop.quark.cn/cas/ajax/getServiceTicketByQrcodeToken?client_id=532&v=1.2&token=${session.token}&request_id=${session.extra1}"
        } else {
            "https://api.open.uc.cn/cas/ajax/getServiceTicketByQrcodeToken?client_id=381&v=1.2&token=${session.token}&request_id=${session.extra1}"
        }
        val referer = if (isQuark) "https://pan.quark.cn/" else "https://drive.uc.cn/"
        val req = Request.Builder()
            .url(pollUrl)
            .get()
            .header("User-Agent", BROWSER_UA)
            .header("Referer", referer)
            .build()
        val serviceTicket = fastBrowseClient.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string().orEmpty())
            val st = j.optInt("status", -1)
            when (st) {
                2000000 -> j.optJSONObject("data")?.optJSONObject("members")?.optString("service_ticket").orEmpty().trim()
                50004002 -> return PanQrPollResult(PanQrPollState.EXPIRED, message = "二维码已过期，请点击「刷新二维码」")
                else -> return PanQrPollResult(PanQrPollState.WAITING, message = "等待手机 ${session.provider.label} App 扫码确认…")
            }
        }
        if (serviceTicket.isBlank()) {
            return PanQrPollResult(PanQrPollState.WAITING, message = "等待手机扫码确认…")
        }

        // Step 1: 用 service_ticket 换取主站账号 Cookie（__pus 等）与昵称
        val cookieMap = LinkedHashMap<String, String>()
        var nickname = ""
        val infoUrl = if (isQuark) {
            "https://pan.quark.cn/account/info?st=${URLEncoder.encode(serviceTicket, "UTF-8")}&lw=scan"
        } else {
            "https://drive.uc.cn/account/info?st=${URLEncoder.encode(serviceTicket, "UTF-8")}&lw=scan"
        }
        val infoReq = Request.Builder()
            .url(infoUrl)
            .get()
            .header("User-Agent", BROWSER_UA)
            .header("Referer", referer)
            .build()
        httpClient.newCall(infoReq).execute().use { resp ->
            mergeSetCookies(cookieMap, resp.headers("Set-Cookie"))
            val j = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            nickname = j?.optJSONObject("data")?.optString("nickname").orEmpty().trim()
        }

        // Step 2: 携带主站 Cookie 访问网盘 API，换取网盘核心 Cookie（__puus）
        val driveHost = if (isQuark) "https://drive-pc.quark.cn" else "https://pc-api.uc.cn"
        val pr = if (isQuark) "ucpro" else "UCBrowser"
        val pcUa = if (isQuark) QUARK_PC_UA else UC_PC_UA
        listOf(
            "$driveHost/1/clouddrive/config?pr=$pr&fr=pc&uc_param_str=",
            "$driveHost/1/clouddrive/file/sort?pr=$pr&fr=pc&pdir_fid=0&_page=1&_size=1"
        ).forEach { apiUrl ->
            val ckStr = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            if (ckStr.isBlank()) return@forEach
            val r = Request.Builder()
                .url(apiUrl)
                .get()
                .header("User-Agent", pcUa)
                .header("Referer", referer)
                .header("Cookie", ckStr)
                .build()
            runCatching {
                httpClient.newCall(r).execute().use { resp ->
                    mergeSetCookies(cookieMap, resp.headers("Set-Cookie"))
                }
            }
        }

        val finalCookie = cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return if (finalCookie.isNotBlank()) {
            PanQrPollResult(
                state = PanQrPollState.CONFIRMED,
                credential = finalCookie,
                nickname = nickname,
                message = "扫码登录成功！已登录 ${session.provider.label}${if (nickname.isNotBlank()) "：$nickname" else ""}"
            )
        } else {
            PanQrPollResult(PanQrPollState.ERROR, message = "扫码已确认但未收到 Cookie，请点击刷新重试")
        }
    }

    private fun pollAliyunQr(session: PanQrSession): PanQrPollResult {
        val form = FormBody.Builder()
            .add("t", session.extra1)
            .add("ck", session.token)
            .add("appName", "aliyun_drive")
            .add("appEntrance", "web")
            .add("isMobile", "false")
            .add("lang", "zh_CN")
            .add("returnUrl", "")
            .add("fromSite", "52")
            .add("bizParams", "")
            .add("navlanguage", "zh-CN")
            .add("navPlatform", "MacIntel")
            .build()
        val req = Request.Builder()
            .url("https://passport.aliyundrive.com/newlogin/qrcode/query.do?appName=aliyun_drive&fromSite=52")
            .post(form)
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://www.alipan.com/")
            .build()
        fastBrowseClient.newCall(req).execute().use { resp ->
            val data = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("content")?.optJSONObject("data")
                ?: return PanQrPollResult(PanQrPollState.WAITING, message = "等待阿里云盘 App 扫码…")
            return when (data.optString("qrCodeStatus").uppercase()) {
                "NEW" -> PanQrPollResult(PanQrPollState.WAITING, message = "请打开手机「阿里云盘 App」扫一扫二维码")
                "SCANED" -> PanQrPollResult(PanQrPollState.SCANNED, message = "已扫码！请在手机阿里云盘 App 点「确认登录」")
                "EXPIRED", "CANCELED" -> PanQrPollResult(PanQrPollState.EXPIRED, message = "二维码已过期，请点击「刷新二维码」")
                "CONFIRMED" -> {
                    val bizExt = data.optString("bizExt").trim()
                    val decodedBytes = runCatching { Base64.decode(bizExt, Base64.DEFAULT) }.getOrNull()
                        ?: return PanQrPollResult(PanQrPollState.ERROR, message = "解析阿里云盘登录数据失败")
                    val jsonStr = runCatching { String(decodedBytes, java.nio.charset.Charset.forName("GBK")) }
                        .getOrElse { String(decodedBytes, Charsets.UTF_8) }
                    val bizJson = JSONObject(jsonStr)
                    val pds = bizJson.optJSONObject("pds_login_result")
                    val rt = pds?.optString("refreshToken").orEmpty().trim()
                    val nick = pds?.optString("nickName").orEmpty().trim().ifBlank { pds?.optString("userName").orEmpty().trim() }
                    if (rt.isNotBlank()) {
                        PanQrPollResult(
                            state = PanQrPollState.CONFIRMED,
                            credential = rt,
                            nickname = nick,
                            message = "扫码登录成功！已登录阿里云盘${if (nick.isNotBlank()) "：$nick" else ""}"
                        )
                    } else {
                        PanQrPollResult(PanQrPollState.ERROR, message = "登录成功但未拿到 Refresh Token，请重试")
                    }
                }
                else -> PanQrPollResult(PanQrPollState.WAITING, message = "等待扫码中…")
            }
        }
    }

    private fun poll115Qr(session: PanQrSession): PanQrPollResult {
        val statusUrl = "https://qrcodeapi.115.com/get/status/?uid=${URLEncoder.encode(session.token, "UTF-8")}" +
            "&time=${session.extra1}&sign=${session.extra2}&_=${System.currentTimeMillis()}"
        val req = Request.Builder()
            .url(statusUrl)
            .get()
            .header("User-Agent", BROWSER_UA)
            .header("Referer", "https://115.com/")
            .build()
        val status = fastBrowseClient.newCall(req).execute().use { resp ->
            val j = JSONObject(resp.body?.string().orEmpty())
            if (j.optInt("state", 0) != 1) return PanQrPollResult(PanQrPollState.EXPIRED, message = "二维码已过期，请点击「刷新二维码」")
            j.optJSONObject("data")?.optInt("status", 0) ?: 0
        }
        return when (status) {
            0 -> PanQrPollResult(PanQrPollState.WAITING, message = "请打开手机「115 App」扫一扫二维码")
            1 -> PanQrPollResult(PanQrPollState.SCANNED, message = "已扫码！请在手机 115 App 点「确认登录」")
            -1, -2 -> PanQrPollResult(PanQrPollState.EXPIRED, message = "二维码已取消或过期，请点击「刷新二维码」")
            2 -> {
                val form = FormBody.Builder()
                    .add("account", session.token)
                    .add("app", "web")
                    .build()
                val loginReq = Request.Builder()
                    .url("https://passportapi.115.com/app/1.0/web/1.0/login/qrcode")
                    .post(form)
                    .header("User-Agent", BROWSER_UA)
                    .header("Referer", "https://115.com/")
                    .build()
                httpClient.newCall(loginReq).execute().use { resp ->
                    val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    val ckObj = data?.optJSONObject("cookie")
                    val parts = mutableListOf<String>()
                    if (ckObj != null) {
                        val keys = ckObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = ckObj.optString(k).trim()
                            if (k.isNotBlank() && v.isNotBlank()) parts.add("$k=$v")
                        }
                    }
                    val cookieStr = parts.joinToString("; ")
                    val nick = data?.optString("user_name").orEmpty().trim()
                    if (cookieStr.isNotBlank()) {
                        PanQrPollResult(
                            state = PanQrPollState.CONFIRMED,
                            credential = cookieStr,
                            nickname = nick,
                            message = "扫码登录成功！已登录 115 网盘${if (nick.isNotBlank()) "：$nick" else ""}"
                        )
                    } else {
                        PanQrPollResult(PanQrPollState.ERROR, message = "115 登录确认失败，请刷新重试")
                    }
                }
            }
            else -> PanQrPollResult(PanQrPollState.WAITING, message = "等待扫码中…")
        }
    }
}
