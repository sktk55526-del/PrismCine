package com.cinedeck.app.bridge

import android.content.Context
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

enum class NetdiskProvider(val id: String, val label: String) {
    QUARK("quark", "夸克网盘"),
    UC("uc", "UC 网盘");

    companion object {
        fun fromId(id: String?): NetdiskProvider =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: QUARK

        fun detectFromUrl(url: String): NetdiskProvider? {
            val lower = url.lowercase()
            return when {
                lower.contains("pan.quark.cn/s/") -> QUARK
                lower.contains("drive.uc.cn/s/") -> UC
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
    private const val KEY_PANSOU_URL = "netdisk_pansou_url"
    private const val KEY_PREFER_TRANSCODE = "netdisk_prefer_transcode"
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
    private data class TempFileEntry(val fid: String, val name: String, val sizeBytes: Long)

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

        // 优先探测片名相关且画质评分最高的 4 条分享（并发竞速，最快那条立刻上屏）
        val normTitle = cleanTitle.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
        val prioritized = searchRes.results
            .sortedByDescending { r ->
                val nr = r.title.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
                val titleBonus = if (normTitle.length >= 2 && nr.contains(normTitle)) 100 else 0
                titleBonus + scoreSearchResult(r)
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
                    val provShort = if (share.provider == NetdiskProvider.QUARK) "夸克" else "UC"
                    val lineName = "⚡ ${provShort}$qTag·线${idx + 1}"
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

    fun getCookie(context: Context, provider: NetdiskProvider): String {
        val key = if (provider == NetdiskProvider.QUARK) KEY_QUARK_COOKIE else KEY_UC_COOKIE
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty().trim()
    }

    fun saveCookie(context: Context, provider: NetdiskProvider, cookie: String) {
        val key = if (provider == NetdiskProvider.QUARK) KEY_QUARK_COOKIE else KEY_UC_COOKIE
        val cleaned = cookie.trim().replace("\r", "").replace("\n", "")
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(key, cleaned)
            .apply()
        tempFolderCache.keys.filter { it.startsWith("${provider.id}_") }.forEach { tempFolderCache.remove(it) }
        resolveCache.clear()
    }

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

    private fun scoreSearchResult(r: PanSearchResult): Int {
        var score = 0
        val lower = r.title.lowercase()
        if (lower.contains("4k") || lower.contains("2160p") || lower.contains("uhd")) score += 50
        if (lower.contains("杜比") || lower.contains("dv") || lower.contains("hdr")) score += 25
        if (lower.contains("原盘") || lower.contains("remux") || lower.contains("蓝光")) score += 20
        if (lower.contains("2k") || lower.contains("1080p")) score += 10
        if (r.provider == NetdiskProvider.QUARK) score += 8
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
                        put("cloud_types", JSONArray(listOf("quark", "uc")))
                        put("res", "merge")
                        put("refresh", false)
                        if (srcMode != "all") put("src", srcMode)
                    }.toString()

                    for ((mIdx, base) in mirrorList.withIndex()) {
                        val getUrl = "$base/api/search?kw=$encKw&cloud_types=quark,uc&res=merge&refresh=false" +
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
                                    listOf("quark" to NetdiskProvider.QUARK, "uc" to NetdiskProvider.UC).forEach { (key, prov) ->
                                        val arr = merged.optJSONArray(key) ?: return@forEach
                                        for (i in 0 until arr.length()) {
                                            val o = arr.optJSONObject(i) ?: continue
                                            val url = o.optString("url").trim()
                                            if (url.isBlank()) continue
                                            val pwdId = extractPwdId(url)
                                            if (pwdId.isBlank()) continue
                                            val note = o.optString("note").trim().ifBlank { kw }
                                            if (!isSafeTitle(note)) continue
                                            val passcode = o.optString("password").trim().ifBlank { extractPasscode(note) }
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
                                        .sortedByDescending { scoreSearchResult(it) }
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

    /** 2) 验证夸克 / UC Cookie 是否有效 */
    suspend fun verifyAccount(provider: NetdiskProvider, cookie: String): PanAccountInfo =
        withContext(Dispatchers.IO) {
            val clean = cookie.trim()
            if (clean.isBlank()) return@withContext PanAccountInfo(false, message = "请先粘贴 ${provider.label} Cookie")
            val url = if (provider == NetdiskProvider.QUARK) {
                "https://pan.quark.cn/account/info?fr=pc&platform=pc"
            } else {
                "https://drive.uc.cn/account/info?fr=pc&platform=pc"
            }
            val ref = if (provider == NetdiskProvider.QUARK) "https://pan.quark.cn/" else "https://drive.uc.cn/"
            return@withContext try {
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
                        PanAccountInfo(true, nick, "验证成功 · 已登录账号：$nick")
                    } else {
                        PanAccountInfo(false, message = "Cookie 无效或已过期，请重新从网页版复制完整 Cookie")
                    }
                }
            } catch (e: Exception) {
                PanAccountInfo(false, message = "校验失败：${e.message}")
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

    /** 3) 展开夸克 / UC 分享链接里的文件列表（免 Cookie 可直接看目录、4K 标签与体积；若根目录仅 1 个套娃文件夹则自动进一层） */
    suspend fun browseShare(
        context: Context,
        shareUrl: String,
        passcode: String = "",
        pdirFid: String = "0",
        existingStoken: String = "",
        autoDescend: Boolean = true
    ): PanShareBrowseResponse = withContext(Dispatchers.IO) {
        val provider = NetdiskProvider.detectFromUrl(shareUrl)
            ?: return@withContext PanShareBrowseResponse(errorMessage = "暂仅支持夸克（pan.quark.cn）与 UC（drive.uc.cn）分享链接")
        val pwdId = extractPwdId(shareUrl)
        if (pwdId.isBlank()) return@withContext PanShareBrowseResponse(errorMessage = "无法识别分享链接 ID")

        val dirCacheKey = "${provider.id}_${pwdId}_$pdirFid"
        val nowMs = System.currentTimeMillis()
        shareDirCache[dirCacheKey]?.let { cached ->
            if (cached.expiresAtMs > nowMs) return@withContext cached.response
            shareDirCache.remove(dirCacheKey)
        }

        val (host, pr, fr) = shareApiHost(provider)
        val (origin, referer) = shareOriginAndReferer(provider, pwdId)
        val cookie = getCookie(context, provider)

        try {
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
                        return@withContext PanShareBrowseResponse(errorMessage = "打开分享失败：$msg")
                    }
                    val d = j.optJSONObject("data") ?: JSONObject()
                    stoken = d.optString("stoken").trim()
                    shareTitle = d.optString("title").trim()
                }
            }
            if (stoken.isBlank()) {
                return@withContext PanShareBrowseResponse(errorMessage = "分享已失效或被取消，请换一条资源")
            }

            fun fetchLevel(dirFid: String): List<PanShareFile> {
                val list = mutableListOf<PanShareFile>()
                val seenFids = HashSet<String>()
                var page = 1
                var total = Int.MAX_VALUE
                // Paginate up to 10 pages (1,000 files) so 200+ episode dramas/anime are never truncated at 100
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
            // 如果根目录只有单个套娃文件夹且没有视频，最多自动穿透 4 层直达可播视频，省去反复点遥控器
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

            val browseResp = PanShareBrowseResponse(
                shareTitle = shareTitle,
                pwdId = pwdId,
                stoken = stoken,
                files = files
            )
            if (files.isNotEmpty()) {
                shareDirCache[dirCacheKey] = ShareDirCacheEntry(browseResp, System.currentTimeMillis() + 2 * 60 * 1000L)
            }
            browseResp
        } catch (e: Exception) {
            Log.w(TAG, "browseShare failed: ${e.message}")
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
                    errorMessage = "未设置 ${provider.label} Cookie：请点「网盘 -> 账号配置」用手机扫码粘贴一次即可秒播真 4K"
                )
            }
            if (pwdId.isBlank() || stoken.isBlank() || fid.isBlank()) {
                return@withContext PanResolveResult(errorMessage = "网盘视频参数不完整")
            }

            val (host, pr, fr) = driveApiHost(provider)
            val pcUa = if (provider == NetdiskProvider.QUARK) QUARK_PC_UA else UC_PC_UA
            val referer = if (provider == NetdiskProvider.QUARK) "https://pan.quark.cn/" else "https://drive.uc.cn/"
            val safeCookie = cookie.replace("|", "%7C")
            val preferTranscode = getPreferTranscode(context)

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

                // Step D: 获取真实播放链接（默认优先真 4K 原画直链，失败或用户偏好时自动走云端转码流；统一 pcUa 保证视频与字幕头一致不 403）
                var playableUrl: String? = null
                if (preferTranscode) {
                    playableUrl = fetchTranscodePlayUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer, safeCookie)
                }
                if (playableUrl.isNullOrBlank()) {
                    val rawDownload = fetchRawDownloadUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer)
                    if (!rawDownload.isNullOrBlank()) {
                        playableUrl = "$rawDownload|Referer=$referer|User-Agent=$pcUa|Cookie=$safeCookie"
                    }
                }
                if (playableUrl.isNullOrBlank() && !preferTranscode) {
                    playableUrl = fetchTranscodePlayUrl(host, pr, fr, savedVideoFid, cookie, pcUa, referer, safeCookie)
                }

                if (playableUrl.isNullOrBlank()) {
                    return@withContext PanResolveResult(
                        errorMessage = "获取 ${provider.label} 4K 直链失败，请检查账号状态或切换「转码秒播」模式"
                    )
                }

                val subUrl = savedSubFid?.let { sf ->
                    fetchRawDownloadUrl(host, pr, fr, sf, cookie, pcUa, referer)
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

        // Poll async save task until status == 2
        for (retry in 0 until 15) {
            delay(350L)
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
                bestUrl?.let { "$it|Referer=$referer|User-Agent=$pcUa|Cookie=$safeCookie" }
            }
        }.getOrNull()
    }
}
