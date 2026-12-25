package com.cinedeck.app.bridge

import android.content.Context
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import com.cinedeck.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import uniffi.cinedeck_core.CineDeckEngine
import uniffi.cinedeck_core.MovieSummary
import uniffi.cinedeck_core.WatchHistoryItem
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class UiMovie(
    val id: String,
    val siteKey: String,
    val siteName: String,
    val title: String,
    val posterUrl: String,
    val year: String,
    val category: String,
    val quality: String,
    val pingMs: Int?,
    val description: String,
    val accentHex: Long = 0xFFD47234,
    val episodeCount: Int = 1,
    val progressPercent: Int = 0,
    val lastTimeText: String = "",
    val preloadedLines: List<UiPlayLine> = emptyList()
)

data class UiPlayLine(
    val name: String,
    val pingMs: Int?,
    val healthy: Boolean,
    val episodes: List<UiEpisode>
)

data class UiEpisode(
    val index: Int,
    val title: String,
    val streamUrl: String
)

data class UiCategory(
    val id: String?,
    val name: String
)

data class UiMovieDetail(
    val description: String,
    val lines: List<UiPlayLine>
)

data class UiSiteStatus(
    val key: String,
    val name: String,
    val pingMs: Int?,
    val healthy: Boolean
)

/**
 * 正式接入 Rust 核心大脑 (uniffi.cinedeck_core.CineDeckEngine)：
 * - 本地 SQLite 存观看进度、收藏与 iOS 27 玻璃通透度
 * - 若已配置订阅 JSON 链接，则走 Rust 真实并发搜片、测速与解析
 * - 未配置时自动展示内置演示片单与公开测试流，确保开箱不白屏
 */
class CineDeckRepository(private val appContext: Context) {

    private val dbFile = File(appContext.filesDir, "cinedeck.db")
    private val engine: CineDeckEngine? = runCatching {
        CineDeckEngine(dbFile.absolutePath)
    }.getOrNull()

    var subscriptionUrl: String = BuildConfig.DEFAULT_SUBSCRIPTION_URL
        private set

    private val prefs = appContext.getSharedPreferences("prismcine_prefs", Context.MODE_PRIVATE)
    private val doubanClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    var hwDecode: Boolean = true
    var skipIntroSec: Int = 90
    var adFilterEnabled: Boolean = prefs.getBoolean("ad_filter_enabled", true)
    var useExoPlayer: Boolean = prefs.getBoolean("use_exo_player", true)
        private set
    var iptvM3uUrl: String = prefs.getString("iptv_m3u_url", "") ?: ""
    var updateFeedUrl: String = (prefs.getString("update_feed_url", "") ?: "").ifBlank { BuildConfig.DEFAULT_UPDATE_URL }
    var activeSiteKey: String? = prefs.getString("active_site_key", null)?.takeIf { it.isNotBlank() }
        private set
    var lanPushPort: Int? = null
        private set

    private val palette = listOf(0xFFD47234, 0xFF2D74B3, 0xFFD9933B, 0xFFB83B46, 0xFF3A8F85, 0xFF2D8A68)
    private val pageCache = ConcurrentHashMap<String, List<UiMovie>>()
    private val detailCache = ConcurrentHashMap<String, UiMovieDetail>()
    private val crossSiteLinesCache = ConcurrentHashMap<String, List<UiPlayLine>>()
    private val doubanCache = ConcurrentHashMap<String, List<UiMovie>>()
    private var cachedCategories: List<UiCategory>? = null
    @Volatile
    private var cachedOpenUhdMovies: List<UiMovie>? = null

    init {
        engine?.let { eng ->
            runCatching {
                val cfg = eng.getConfig()
                if (cfg.subscriptionUrl.isNotBlank()) {
                    subscriptionUrl = cfg.subscriptionUrl
                }
                hwDecode = cfg.hwDecode
                skipIntroSec = cfg.skipIntroSec.toInt()
            }
            // 启动电视/局域网扫码推源服务 (端口 9977)
            runCatching {
                lanPushPort = eng.startTvPushServer(9977u).toInt()
            }
        }
    }

    private val demoMovies = listOf(
        UiMovie(
            id = "demo_1", siteKey = "main", siteName = "极速主线",
            title = "银翼杀手 2049", posterUrl = "", year = "2017",
            category = "电影", quality = "4K HDR", pingMs = 38,
            description = "新一代银翼杀手 K 在执行任务时，发掘出一个足以颠覆社会秩序的深埋秘密。",
            accentHex = 0xFFD47234, episodeCount = 1, progressPercent = 36,
            lastTimeText = "00:42:18 / 01:58:00"
        ),
        UiMovie(
            id = "demo_2", siteKey = "main", siteName = "蓝光主源",
            title = "三体", posterUrl = "", year = "2023",
            category = "剧集", quality = "4K HDR", pingMs = 29,
            description = "纳米科学家汪淼与刑警史强联手，在基础物理的异常扰动中逐步揭开三体文明的真相。",
            accentHex = 0xFF2D74B3, episodeCount = 30, progressPercent = 64,
            lastTimeText = "第 07 集 · 28:14"
        ),
        UiMovie(
            id = "demo_3", siteKey = "main", siteName = "极速主线",
            title = "沙丘 2", posterUrl = "", year = "2024",
            category = "电影", quality = "4K HDR", pingMs = 31,
            description = "保罗·厄崔迪与契妮和弗雷曼人联手，在沙漠星球厄拉科斯展开史诗般的复仇与觉醒。",
            accentHex = 0xFFD9933B, episodeCount = 1, progressPercent = 18,
            lastTimeText = "00:29:40 / 02:46:00"
        ),
        UiMovie(
            id = "demo_4", siteKey = "bak", siteName = "蓝光主源",
            title = "繁花", posterUrl = "", year = "2023",
            category = "剧集", quality = "4K", pingMs = 41,
            description = "九十年代的上海黄河路，阿宝在时代浪潮与商海沉浮之间，书写一段关于机遇与体面的年代往事。",
            accentHex = 0xFFB83B46, episodeCount = 30, progressPercent = 82,
            lastTimeText = "第 14 集 · 39:10"
        ),
        UiMovie(
            id = "demo_5", siteKey = "anime", siteName = "动漫专线",
            title = "葬送的芙莉莲", posterUrl = "", year = "2023",
            category = "动画", quality = "1080P", pingMs = 52,
            description = "打倒魔王之后，长生的精灵魔法使芙莉莲踏上重新认识人类与时光的缓慢旅程。",
            accentHex = 0xFF3A8F85, episodeCount = 28, progressPercent = 45,
            lastTimeText = "第 12 集 · 11:05"
        ),
        UiMovie(
            id = "demo_6", siteKey = "main", siteName = "极速主线",
            title = "地球脉动 3", posterUrl = "", year = "2023",
            category = "纪录片", quality = "4K HDR", pingMs = 36,
            description = "深入海岸、深海、沙漠与极地，记录地球生命在剧烈变化的世界中顽强求生的奇迹瞬间。",
            accentHex = 0xFF2D8A68, episodeCount = 8
        )
    )

    private fun MovieSummary.toUi(index: Int): UiMovie {
        val mappedLines = lines.map { line ->
            UiPlayLine(
                name = line.name,
                pingMs = line.latencyMs?.toInt(),
                healthy = line.healthy,
                episodes = line.episodes.map { ep ->
                    UiEpisode(ep.index.toInt(), ep.title, ep.streamUrl)
                }
            )
        }
        val descText = description.ifBlank { remarks }
        if (mappedLines.isNotEmpty()) {
            detailCache["${siteKey}_${id}"] = UiMovieDetail(description = descText, lines = mappedLines)
        }
        return UiMovie(
            id = id,
            siteKey = siteKey,
            siteName = siteName,
            title = title,
            posterUrl = posterUrl,
            year = year.ifBlank { "2025" },
            category = category.ifBlank { "影视" },
            quality = quality.ifBlank { "HD" },
            pingMs = latencyMs?.toInt(),
            description = descText,
            accentHex = palette[index % palette.size],
            episodeCount = mappedLines.firstOrNull()?.episodes?.size?.coerceAtLeast(1) ?: 1,
            preloadedLines = mappedLines
        )
    }

    private val blockedCategoryKeywords = listOf("伦理", "福利", "里番", "写真", "擦边", "三级", "两性", "理论片")
    private fun isSafeCategory(category: String): Boolean =
        blockedCategoryKeywords.none { kw -> category.contains(kw) }

    suspend fun loadHomeFeed(pages: Int = 2): List<UiMovie> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext demoMovies
        // 1) 如果已配置远程订阅链接且本地无站点，优先拉取远程
        if (subscriptionUrl.isNotBlank()) {
            runCatching {
                if (eng.getConfig().sites.isEmpty()) {
                    eng.loadSubscription(subscriptionUrl)
                }
            }
        }
        // 2) 如果本地无站点，或 APK 升级后内置的 cinedeck.json 有更新/源数量更多（且用户未配私有订阅），自动导入最新开箱纯净源
        runCatching {
            val bundled = appContext.assets.open("cinedeck.json").bufferedReader().use { it.readText() }
            val bundledHash = bundled.hashCode()
            val bundledCount = Regex("\"(?:api|base_url)\"\\s*:\\s*\"(?:http|webrule)").findAll(bundled).count()
            val savedHash = prefs.getInt("bundled_sources_hash", 0)
            val currentSites = eng.getConfig().sites
            if (currentSites.isEmpty() || (subscriptionUrl.isBlank() && (bundledHash != savedHash || currentSites.size < bundledCount))) {
                eng.importSubscriptionJson(bundled)
                prefs.edit().putInt("bundled_sources_hash", bundledHash).apply()
            }
        }
        val merged = mutableListOf<UiMovie>()
        val seenIds = mutableSetOf<String>()
        val pageResults = coroutineScope {
            (1..pages.coerceAtLeast(1)).map { pg ->
                async(Dispatchers.IO) {
                    runCatching { eng.fetchHomeFeed(activeSiteKey, pg.toUInt()) }.getOrNull().orEmpty()
                }
            }.awaitAll()
        }
        pageResults.forEach { pageList ->
            pageList.forEach { m ->
                if (isSafeCategory(m.category) && seenIds.add("${m.siteKey}_${m.id}")) {
                    merged.add(m.toUi(merged.size))
                }
            }
        }
        if (merged.isNotEmpty()) merged else demoMovies
    }

    suspend fun loadCategories(): List<UiCategory> = withContext(Dispatchers.IO) {
        cachedCategories?.let { if (it.size > 1) return@withContext it }
        val all = mutableListOf(UiCategory(null, "全部"))
        val eng = engine ?: return@withContext all
        var remote = runCatching { eng.fetchCategories(activeSiteKey) }.getOrNull().orEmpty()
        if (remote.isEmpty()) {
            kotlinx.coroutines.delay(400)
            remote = runCatching { eng.fetchCategories(activeSiteKey) }.getOrNull().orEmpty()
        }
        val blocked = listOf("伦理", "福利", "里番", "写真", "解说", "擦边", "三级", "两性", "资讯", "公告", "头条")
        remote
            .filter { c -> blocked.none { kw -> c.name.contains(kw) } }
            .forEach { c -> all.add(UiCategory(c.id, c.name)) }
        if (all.size > 1) cachedCategories = all
        all
    }

    suspend fun loadCategoryPage(categoryId: String?, page: Int): List<UiMovie> = withContext(Dispatchers.IO) {
        val cacheKey = "cat_${activeSiteKey ?: "default"}_${categoryId ?: "all"}_$page"
        pageCache[cacheKey]?.let { return@withContext it }
        val eng = engine ?: return@withContext emptyList()
        val list = runCatching {
            eng.fetchCategoryFeed(activeSiteKey, categoryId, page.toUInt())
                .filter { isSafeCategory(it.category) }
                .mapIndexed { idx, m -> m.toUi(idx + page * 20) }
        }.getOrDefault(emptyList())
        if (list.isNotEmpty()) pageCache[cacheKey] = list
        list
    }

    /**
     * 最优大类分页策略（1 请求极速出片 + 翻页轮转各子分类）：
     * - 每次只向采集站发 1 个单请求（~1.0s 出 20 部），绝不并发打爆同一 PHP 采集站
     * - 第 1 页拉核心子分类（如动作片/国产剧），往下翻页自动轮转其余子分类（喜剧/科幻/美剧/韩剧等）
     * - 结果写入 pageCache，切回已看分类 0ms 秒开
     */
    suspend fun loadMultiCategoryPage(categoryIds: List<String>, page: Int): List<UiMovie> = withContext(Dispatchers.IO) {
        if (categoryIds.isEmpty()) return@withContext loadCategoryPage(null, page)
        val targets = categoryIds.take(6)
        val startSlot = (page - 1).coerceAtLeast(0) % targets.size
        val subPage = ((page - 1).coerceAtLeast(0) / targets.size) + 1
        // 若某个子分类恰好为空（例如空壳父目录），自动顺延尝试下一个子分类，绝不返回空页
        for (offset in targets.indices) {
            val idx = (startSlot + offset) % targets.size
            val res = loadCategoryPage(targets[idx], subPage)
            if (res.isNotEmpty()) return@withContext res
        }
        emptyList()
    }

    suspend fun loadMorePage(page: Int): List<UiMovie> = loadCategoryPage(null, page)

    suspend fun searchAll(keyword: String): List<UiMovie> = withContext(Dispatchers.IO) {
        val q = keyword.trim()
        val eng = engine
        if (eng != null && q.isNotEmpty()) {
            addSearchHistory(q)
            val rawHits = runCatching {
                eng.searchAll(q).mapIndexed { idx, m -> m.toUi(idx) }
            }.getOrNull().orEmpty()

            if (rawHits.isNotEmpty()) {
                // 1. 自动过滤解说/预告/花絮/抢先版等低质条目
                val noiseKeywords = listOf("解说", "预告", "花絮", "抢先", "先导片", "宣传片", "特辑", "幕后")
                val cleanHits = rawHits.filter { hit ->
                    noiseKeywords.none { nk -> hit.title.contains(nk) || hit.category.contains(nk) }
                }.ifEmpty { rawHits }

                // 2. 同名影片合并为单张海报，预聚合各站线路并标注源数量
                val grouped = linkedMapOf<String, MutableList<UiMovie>>()
                cleanHits.forEach { m ->
                    val norm = m.title.trim().replace(Regex("[\\s:：·\\-—_()（）《》]"), "").lowercase()
                    grouped.getOrPut(norm) { mutableListOf() }.add(m)
                }

                return@withContext grouped.values.map { list ->
                    val primary = list.first()
                    if (list.size == 1) {
                        primary
                    } else {
                        val mergedLines = list.flatMap { item ->
                            item.preloadedLines.map { line ->
                                val labeled = if (line.name.contains("·")) line.name else "${item.siteName} · ${line.name}"
                                line.copy(name = labeled)
                            }
                        }.distinctBy { it.name }
                        val distinctSites = list.map { it.siteKey }.distinct().size
                        primary.copy(
                            siteName = if (distinctSites > 1) "${distinctSites} 个源" else primary.siteName,
                            preloadedLines = mergedLines.ifEmpty { primary.preloadedLines }
                        )
                    }
                }
            }
        }
        if (q.isEmpty()) demoMovies
        else demoMovies.filter { it.title.contains(q, ignoreCase = true) || it.category.contains(q) }
    }

    fun getSearchHistory(): List<String> {
        val raw = prefs.getString("search_history", "") ?: ""
        return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }.take(10)
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = getSearchHistory().filterNot { it.equals(kw, ignoreCase = true) }.toMutableList()
        list.add(0, kw)
        prefs.edit().putString("search_history", list.take(10).joinToString("\u001F")).apply()
    }

    fun clearSearchHistory() {
        prefs.edit().remove("search_history").apply()
    }

    /** 按剧名记住专属跳过片头/片尾秒数（借鉴 tvbox-desktop / FongMi） */
    private fun normTitleKey(title: String): String =
        title.trim().replace(Regex("[\\s:：·\\-—_()（）《》]"), "").lowercase()

    fun getSeriesSkipIntro(title: String): Long =
        prefs.getLong("skip_intro_${normTitleKey(title)}", 0L).coerceAtLeast(0L)

    fun setSeriesSkipIntro(title: String, sec: Long) {
        prefs.edit().putLong("skip_intro_${normTitleKey(title)}", sec.coerceAtLeast(0L)).apply()
    }

    fun getSeriesSkipOutro(title: String): Long =
        prefs.getLong("skip_outro_${normTitleKey(title)}", 0L).coerceAtLeast(0L)

    fun setSeriesSkipOutro(title: String, secFromEnd: Long) {
        prefs.edit().putLong("skip_outro_${normTitleKey(title)}", secFromEnd.coerceAtLeast(0L)).apply()
    }

    /** 一键并发测速所有片源站并返回按延迟升序排列的实时状态 */
    suspend fun benchmarkAllSites(): List<UiSiteStatus> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext emptyList()
        val sites = runCatching { eng.getConfig().sites }.getOrDefault(emptyList())
        val probeClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()

        coroutineScope {
            sites.map { site ->
                async(Dispatchers.IO) {
                    val base = site.apiUrl.substringBefore("?")
                    val testUrl = "$base?ac=list"
                    val t0 = System.currentTimeMillis()
                    val ok = runCatching {
                        val req = Request.Builder()
                            .url(testUrl)
                            .header("User-Agent", "Mozilla/5.0 PrismCine/1.0")
                            .build()
                        probeClient.newCall(req).execute().use { it.isSuccessful }
                    }.getOrDefault(false)
                    val ms = (System.currentTimeMillis() - t0).toInt()
                    UiSiteStatus(
                        key = site.key,
                        name = site.name,
                        pingMs = if (ok) ms else null,
                        healthy = ok
                    )
                }
            }.awaitAll()
        }.sortedWith(compareByDescending<UiSiteStatus> { it.healthy }.thenBy { it.pingMs ?: Int.MAX_VALUE })
    }

    suspend fun loadMovieDetail(movie: UiMovie): UiMovieDetail = withContext(Dispatchers.IO) {
        if (movie.siteKey == "douban") {
            val cross = loadCrossSiteLines(movie, emptyList())
            if (cross.isNotEmpty()) {
                return@withContext UiMovieDetail(description = movie.description, lines = cross)
            }
        }
        if (movie.preloadedLines.isNotEmpty()) {
            return@withContext UiMovieDetail(description = movie.description, lines = movie.preloadedLines)
        }
        if (movie.siteKey == "open_uhd") {
            val found = loadOpenUhdMovies().firstOrNull { it.id == movie.id || it.title == movie.title }
            if (found != null && found.preloadedLines.isNotEmpty()) {
                return@withContext UiMovieDetail(
                    description = found.description.ifBlank { movie.description },
                    lines = found.preloadedLines
                )
            }
        }
        val key = "${movie.siteKey}_${movie.id}"
        detailCache[key]?.let { return@withContext it }
        val eng = engine
        if (eng != null && !movie.id.startsWith("demo_")) {
            val detail = runCatching { eng.fetchMovieDetail(movie.siteKey, movie.id) }.getOrNull()
            if (detail != null && detail.lines.isNotEmpty()) {
                val ui = UiMovieDetail(
                    description = detail.description.ifBlank { movie.description },
                    lines = detail.lines.map { line ->
                        UiPlayLine(
                            name = line.name,
                            pingMs = line.latencyMs?.toInt(),
                            healthy = line.healthy,
                            episodes = line.episodes.map { ep ->
                                UiEpisode(ep.index.toInt(), ep.title, ep.streamUrl)
                            }
                        )
                    }
                )
                detailCache[key] = ui
                return@withContext ui
            }
        }
        UiMovieDetail(
            description = movie.description,
            lines = loadPlayLines(movie)
        )
    }

    suspend fun loadPlayLines(movie: UiMovie): List<UiPlayLine> = withContext(Dispatchers.IO) {
        if (movie.siteKey == "douban") {
            val cross = loadCrossSiteLines(movie, emptyList())
            if (cross.isNotEmpty()) return@withContext cross
        }
        if (movie.preloadedLines.isNotEmpty()) {
            return@withContext movie.preloadedLines
        }
        if (movie.siteKey == "open_uhd") {
            val found = loadOpenUhdMovies().firstOrNull { it.id == movie.id || it.title == movie.title }
            if (found != null && found.preloadedLines.isNotEmpty()) {
                return@withContext found.preloadedLines
            }
        }
        detailCache["${movie.siteKey}_${movie.id}"]?.lines?.takeIf { it.isNotEmpty() }?.let {
            return@withContext it
        }
        val eng = engine
        if (eng != null && !movie.id.startsWith("demo_")) {
            val detail = runCatching { eng.fetchMovieDetail(movie.siteKey, movie.id) }.getOrNull()
            if (detail != null && detail.lines.isNotEmpty()) {
                return@withContext detail.lines.map { line ->
                    UiPlayLine(
                        name = line.name,
                        pingMs = line.latencyMs?.toInt(),
                        healthy = line.healthy,
                        episodes = line.episodes.map { ep ->
                            UiEpisode(ep.index.toInt(), ep.title, ep.streamUrl)
                        }
                    )
                }
            }
        }

        val sampleHls = "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
        val eps = (1..movie.episodeCount.coerceAtMost(12)).map { idx ->
            UiEpisode(
                index = idx,
                title = "第 ${idx.toString().padStart(2, '0')} 集",
                streamUrl = sampleHls
            )
        }
        listOf(
            UiPlayLine("极速主线 · 4K HDR", 29, true, eps),
            UiPlayLine("蓝光备用 · 1080P", 58, true, eps),
            UiPlayLine("直链节点 C · 1080P", 84, true, eps)
        )
    }

    /**
     * 跨站聚合同名影片线路：
     * - 保留当前站点线路在最前面（不断流、不改变当前播放索引）
     * - 后台用 Rust 并发搜索其余 14 个片源站，把同名影片的直链线路全部汇总进“切换线路”抽屉
     */
    suspend fun loadCrossSiteLines(movie: UiMovie, baseLines: List<UiPlayLine>): List<UiPlayLine> = withContext(Dispatchers.IO) {
        val cacheKey = "${movie.siteKey}_${movie.id}_${movie.title}"
        crossSiteLinesCache[cacheKey]?.let { return@withContext it }

        val taggedBase = baseLines.map { line ->
            val labeledName = if (line.name.contains("·")) line.name else "${movie.siteName} · ${line.name}"
            line.copy(name = labeledName)
        }

        if (movie.siteKey == "open_uhd") return@withContext taggedBase

        val eng = engine ?: return@withContext taggedBase
        val cleanTitle = movie.title.trim()
        if (cleanTitle.isEmpty() || movie.id.startsWith("demo_")) return@withContext taggedBase

        val normTarget = cleanTitle.replace(Regex("[\\s:：·\\-—_()（）《》]"), "").lowercase()
        val hits = runCatching { eng.searchAll(cleanTitle) }.getOrNull().orEmpty()

        val matched = hits
            .filter { it.siteKey != movie.siteKey }
            .filter { hit ->
                val normHit = hit.title.trim().replace(Regex("[\\s:：·\\-—_()（）《》]"), "").lowercase()
                normHit == normTarget ||
                    (normTarget.length >= 2 && (normHit.startsWith(normTarget) || normTarget.startsWith(normHit)))
            }
            .distinctBy { it.siteKey }
            .take(14)

        val extraLines = coroutineScope {
            matched.map { hit ->
                async(Dispatchers.IO) {
                    val rawLines = if (hit.lines.isNotEmpty()) {
                        hit.lines
                    } else {
                        runCatching { eng.fetchMovieDetail(hit.siteKey, hit.id).lines }.getOrNull().orEmpty()
                    }
                    // 每个外部站点优先取直链 (.m3u8/.mp4) 线路
                    val direct = rawLines.filter { l ->
                        l.episodes.firstOrNull()?.streamUrl?.let { u ->
                            u.contains(".m3u8", ignoreCase = true) || u.contains(".mp4", ignoreCase = true)
                        } == true
                    }
                    val chosen = (if (direct.isNotEmpty()) direct else rawLines).take(1)
                    chosen.map { line ->
                        UiPlayLine(
                            name = "${hit.siteName} · ${line.name}",
                            pingMs = line.latencyMs?.toInt(),
                            healthy = line.healthy,
                            episodes = line.episodes.map { ep ->
                                UiEpisode(ep.index.toInt(), ep.title, ep.streamUrl)
                            }
                        )
                    }
                }
            }.awaitAll().flatten()
        }

        val combined = (taggedBase + extraLines).distinctBy { it.name }
        if (combined.size > taggedBase.size) {
            crossSiteLinesCache[cacheKey] = combined
        }
        combined
    }

    fun savePreferences(hw: Boolean, skipIntro: Int = skipIntroSec) {
        hwDecode = hw
        skipIntroSec = skipIntro
        engine?.let {
            runCatching {
                it.saveUiPreferences(50u, hw, skipIntro.toUInt(), 120u)
            }
        }
    }

    fun getConfiguredSites(): List<UiSiteStatus> {
        val eng = engine ?: return emptyList()
        val list = runCatching {
            eng.getConfig().sites.map { s ->
                UiSiteStatus(
                    key = s.key,
                    name = s.name,
                    pingMs = s.latencyMs?.toInt(),
                    healthy = s.healthy
                )
            }
        }.getOrDefault(emptyList())
        if (list.isNotEmpty() && activeSiteKey != null && list.none { it.key == activeSiteKey }) {
            activeSiteKey = null
            prefs.edit().remove("active_site_key").apply()
        }
        return list
    }

    fun selectActiveSite(siteKey: String?) {
        val cleaned = siteKey?.trim()?.takeIf { it.isNotEmpty() }
        activeSiteKey = cleaned
        prefs.edit().putString("active_site_key", cleaned ?: "").apply()
        pageCache.clear()
        cachedCategories = null
    }

    suspend fun loadWatchHistory(): List<UiMovie> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext emptyList()
        runCatching {
            eng.getWatchHistory(20u).filter { it.siteKey != "iptv" }.mapIndexed { idx, h ->
                UiMovie(
                    id = h.movieId,
                    siteKey = h.siteKey,
                    siteName = h.siteKey,
                    title = h.title,
                    posterUrl = h.posterUrl,
                    year = "",
                    category = "历史",
                    quality = h.episodeTitle,
                    pingMs = null,
                    description = "",
                    accentHex = palette[idx % palette.size],
                    episodeCount = h.episodeIndex.toInt().coerceAtLeast(1),
                    progressPercent = if (h.durationSec > 0u) ((h.positionSec * 100u) / h.durationSec).toInt().coerceIn(5, 100) else 20,
                    lastTimeText = h.episodeTitle
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun loadFavorites(): List<UiMovie> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext emptyList()
        runCatching {
            eng.getFavorites().mapIndexed { idx, m -> m.toUi(idx) }
        }.getOrDefault(emptyList())
    }

    suspend fun toggleFavorite(movie: UiMovie): Boolean = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext false
        runCatching {
            eng.toggleFavorite(
                MovieSummary(
                    id = movie.id,
                    siteKey = movie.siteKey,
                    siteName = movie.siteName,
                    title = movie.title,
                    posterUrl = movie.posterUrl,
                    year = movie.year,
                    category = movie.category,
                    quality = movie.quality,
                    remarks = movie.description,
                    description = movie.description,
                    lines = emptyList(),
                    latencyMs = movie.pingMs?.toUInt()
                )
            )
        }.getOrDefault(false)
    }

    /**
     * 借鉴 LibreTV：直连豆瓣公开榜单（电影热门 / 热播剧 / 热门动漫 / 热门综艺），点击后由 Rust 全网 15 站自动匹配播放线路
     */
    suspend fun loadDoubanHot(board: String): List<UiMovie> = withContext(Dispatchers.IO) {
        doubanCache[board]?.let { return@withContext it }
        val (type, tag) = when (board) {
            "豆瓣热剧" -> "tv" to "热门"
            "豆瓣动漫" -> "tv" to "日本动画"
            "豆瓣综艺" -> "tv" to "综艺"
            else -> "movie" to "热门"
        }
        val encodedTag = URLEncoder.encode(tag, "UTF-8")
        val url = "https://movie.douban.com/j/search_subjects?type=$type&tag=$encodedTag&sort=recommend&page_limit=24&page_start=0"
        val list = runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36")
                .header("Referer", "https://movie.douban.com/")
                .build()
            doubanClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val raw = resp.body?.string().orEmpty()
                val arr = JSONObject(raw).optJSONArray("subjects") ?: return@use emptyList()
                val out = mutableListOf<UiMovie>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val title = obj.optString("title").trim()
                    if (title.isEmpty()) continue
                    val rate = obj.optString("rate").ifBlank { "热映" }
                    val cover = obj.optString("cover")
                    val id = obj.optString("id", "db_$i")
                    out.add(
                        UiMovie(
                            id = "douban_$id",
                            siteKey = "douban",
                            siteName = "豆瓣榜单",
                            title = title,
                            posterUrl = cover,
                            year = board.removePrefix("豆瓣"),
                            category = board,
                            quality = "★ $rate",
                            pingMs = 32,
                            description = "豆瓣 $board 精选推荐 · 评分 $rate",
                            accentHex = palette[i % palette.size],
                            episodeCount = 1
                        )
                    )
                }
                out
            }
        }.getOrDefault(emptyList())
        if (list.isNotEmpty()) doubanCache[board] = list
        list
    }

    fun setAdFilter(enabled: Boolean) {
        adFilterEnabled = enabled
        prefs.edit().putBoolean("ad_filter_enabled", enabled).apply()
    }

    fun setUseExoPlayer(enabled: Boolean) {
        useExoPlayer = enabled
        prefs.edit().putBoolean("use_exo_player", enabled).apply()
    }

    fun saveIptvM3uUrl(url: String) {
        iptvM3uUrl = url.trim()
        prefs.edit().putString("iptv_m3u_url", iptvM3uUrl).apply()
    }

    fun saveUpdateFeedUrl(url: String) {
        updateFeedUrl = url.trim()
        prefs.edit().putString("update_feed_url", updateFeedUrl).apply()
    }

    @OptIn(ExperimentalCoilApi::class)
    suspend fun clearAllCaches(): String = withContext(Dispatchers.IO) {
        pageCache.clear()
        detailCache.clear()
        crossSiteLinesCache.clear()
        doubanCache.clear()
        cachedCategories = null
        val diskDir = File(appContext.cacheDir, "poster_disk_cache")
        val bytes = diskDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        runCatching {
            Coil.imageLoader(appContext).memoryCache?.clear()
            Coil.imageLoader(appContext).diskCache?.clear()
        }
        val mb = String.format("%.1f MB", bytes / (1024.0 * 1024.0))
        "已清理缓存 ($mb)"
    }

    private fun progressPrefKey(movie: UiMovie, episodeIndex: Int): String {
        return "prog_${movie.title.trim().lowercase()}_$episodeIndex"
    }

    fun getSavedProgressSec(movie: UiMovie, episodeIndex: Int): Long {
        return prefs.getLong(progressPrefKey(movie, episodeIndex), 0L).coerceAtLeast(0L)
    }

    fun saveWatchProgress(movie: UiMovie, episodeIndex: Int, positionSec: Long, durationSec: Long) {
        val pos = positionSec.coerceAtLeast(0L)
        val dur = durationSec.coerceAtLeast(0L)
        // 如果已播到片尾最后 5 秒，清空断点方便下次重看
        val toStore = if (dur > 30L && pos >= dur - 5L) 0L else pos
        prefs.edit().putLong(progressPrefKey(movie, episodeIndex), toStore).apply()

        val timeText = if (pos > 0L) {
            val m = pos / 60
            val s = pos % 60
            "第 ${episodeIndex.toString().padStart(2, '0')} 集 · ${String.format("%02d:%02d", m, s)}"
        } else {
            "第 ${episodeIndex.toString().padStart(2, '0')} 集"
        }

        engine?.let {
            runCatching {
                it.saveWatchProgress(
                    WatchHistoryItem(
                        movieId = movie.id,
                        siteKey = movie.siteKey,
                        title = movie.title,
                        posterUrl = movie.posterUrl,
                        episodeIndex = episodeIndex.toUInt(),
                        episodeTitle = timeText,
                        positionSec = pos.toULong(),
                        durationSec = dur.toULong(),
                        updatedAt = System.currentTimeMillis() / 1000L
                    )
                )
            }
        }
    }

    fun recordPlayStart(movie: UiMovie, episodeIndex: Int) {
        if (movie.siteKey == "iptv") return
        val saved = getSavedProgressSec(movie, episodeIndex)
        saveWatchProgress(movie, episodeIndex, saved, 0L)
    }

    suspend fun syncSubscription(newUrl: String): Result<Int> = withContext(Dispatchers.IO) {
        val cleaned = newUrl.trim()
        if (!cleaned.startsWith("http://") && !cleaned.startsWith("https://")) {
            return@withContext Result.failure(IllegalArgumentException("请输入以 http:// 或 https:// 开头的 TVBox 订阅链接"))
        }
        subscriptionUrl = cleaned
        val eng = engine ?: return@withContext Result.failure(IllegalStateException("片源服务初始化中，请稍后再试"))
        runCatching {
            val sites = eng.loadSubscription(cleaned)
            sites.count { it.healthy }
        }
    }

    suspend fun refreshFromLatestSavedUrl(): Result<Int> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext Result.failure(IllegalStateException("片源服务初始化中，请稍后再试"))
        val latest = runCatching { eng.getConfig().subscriptionUrl }.getOrDefault(subscriptionUrl)
        if (latest.isBlank()) {
            return@withContext syncCloudDailySources(force = true)
        }
        syncSubscription(latest)
    }

    /**
     * 每天自动从 GitHub 仓库拉取 GitHub Actions 定时测活维护好的最新 sources/cinedeck.json
     * （自带 jsDelivr / ghfast 国内高速镜像回退，免重装 App 永久保持片源新鲜）
     */
    suspend fun syncCloudDailySources(force: Boolean = false): Result<Int> = withContext(Dispatchers.IO) {
        val eng = engine ?: return@withContext Result.failure(IllegalStateException("片源服务初始化中，请稍后再试"))
        // 如果用户自己配了私有订阅地址且非强制刷新，不覆盖用户自定义源
        if (!force && subscriptionUrl.isNotBlank()) {
            return@withContext Result.success(getConfiguredSites().size)
        }
        val now = System.currentTimeMillis()
        val lastSync = prefs.getLong("last_cloud_source_sync_ms", 0L)
        if (!force && now - lastSync < 1L * 3600L * 1000L) {
            return@withContext Result.success(getConfiguredSites().size)
        }
        val bust = if (force) "?t=${now / 1000L}" else ""
        val mirrors = if (force) {
            listOf(
                "https://gh-proxy.com/https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/cinedeck.json$bust",
                "https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/cinedeck.json$bust",
                "https://cdn.jsdelivr.net/gh/sktk55526-del/PrismCine@main/sources/cinedeck.json$bust"
            )
        } else {
            listOf(
                "https://cdn.jsdelivr.net/gh/sktk55526-del/PrismCine@main/sources/cinedeck.json",
                "https://gh-proxy.com/https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/cinedeck.json",
                "https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/cinedeck.json"
            )
        }
        val localCount = getConfiguredSites().size
        var bestRaw = ""
        var bestCount = 0
        for (url in mirrors) {
            val raw = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "PrismCine/1.0")
                    .header("Cache-Control", "no-cache")
                    .build()
                doubanClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (raw.contains("\"sites\"") && (raw.contains("\"api\"") || raw.contains("\"rule\""))) {
                val remoteCount = Regex("\"(?:api|base_url)\"\\s*:\\s*\"(?:http|webrule)").findAll(raw).count()
                if (remoteCount >= 20) {
                    bestCount = remoteCount
                    bestRaw = raw
                    // 优先采纳首个最新镜像（gh-proxy / raw），避免被旧 CDN 缓存里“数量更多但含脏源”的旧清单反向覆盖
                    break
                }
            }
        }
        if (bestRaw.isNotEmpty() && bestCount >= 20 && (force || localCount == 0 || bestCount >= localCount)) {
            val count = runCatching {
                eng.importSubscriptionJson(bestRaw).count { it.healthy }
            }.getOrDefault(0)
            if (count > 0) {
                prefs.edit().putLong("last_cloud_source_sync_ms", now).apply()
                val newSites = getConfiguredSites()
                if (activeSiteKey != null && newSites.none { it.key == activeSiteKey }) {
                    selectActiveSite(newSites.firstOrNull()?.key)
                }
                pageCache.clear()
                detailCache.clear()
                crossSiteLinesCache.clear()
                cachedCategories = null
                runCatching { loadOpenUhdMovies(forceCloud = force) }
                return@withContext Result.success(count)
            }
        }
        if (localCount > 0) {
            return@withContext Result.success(localCount)
        }
        Result.failure(IllegalStateException("云端片源同步暂不可用，继续使用本地内置片源"))
    }

    /**
     * 加载真 2K/4K 开源超清专区（内置 42 部真 2K/4K 影片，支持云端增量刷新）：
     * - 优先返回内存缓存或本地缓存/assets 内置 `open_uhd_vod.json`，秒开不卡顿
     * - `forceCloud = true` 或触发云端同步时自动从 GitHub 镜像更新
     */
    suspend fun loadOpenUhdMovies(forceCloud: Boolean = false): List<UiMovie> = withContext(Dispatchers.IO) {
        if (!forceCloud) {
            cachedOpenUhdMovies?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        }
        val localFile = File(appContext.filesDir, "open_uhd_vod.json")
        if (forceCloud) {
            val urls = listOf(
                "https://gh-proxy.com/https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/open_uhd_vod.json",
                "https://raw.githubusercontent.com/sktk55526-del/PrismCine/main/sources/open_uhd_vod.json",
                "https://cdn.jsdelivr.net/gh/sktk55526-del/PrismCine@main/sources/open_uhd_vod.json"
            )
            for (url in urls) {
                val raw = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "PrismCine/1.0")
                        .build()
                    doubanClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                    }
                }.getOrDefault("")
                if (raw.contains("\"list\"") && raw.contains("\"vod_play_url\"")) {
                    val parsed = parseOpenUhdJson(raw)
                    if (parsed.isNotEmpty()) {
                        runCatching { localFile.writeText(raw, Charsets.UTF_8) }
                        cachedOpenUhdMovies = parsed
                        return@withContext parsed
                    }
                }
            }
        }

        if (localFile.exists()) {
            val parsed = runCatching { parseOpenUhdJson(localFile.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) {
                cachedOpenUhdMovies = parsed
                return@withContext parsed
            }
        }

        val bundledRaw = runCatching {
            appContext.assets.open("open_uhd_vod.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
        val parsed = parseOpenUhdJson(bundledRaw)
        if (parsed.isNotEmpty()) {
            cachedOpenUhdMovies = parsed
        }
        parsed
    }

    private fun parseOpenUhdJson(raw: String): List<UiMovie> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("list") ?: return@runCatching emptyList()
            val out = ArrayList<UiMovie>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("vod_id").ifBlank { "open_uhd_$i" }
                val title = obj.optString("vod_name").trim()
                if (title.isBlank()) continue
                val pic = obj.optString("vod_pic").trim()
                val year = obj.optString("vod_year").ifBlank { "4K" }
                val typeName = obj.optString("type_name").ifBlank { "真4K超清" }
                val area = obj.optString("vod_area").trim()
                val remarks = obj.optString("vod_remarks").ifBlank { "真 4K" }
                val content = obj.optString("vod_content").trim().let {
                    if (it.isBlank() || it == "[Unknown]") "$typeName · $area · $remarks" else it
                }
                val fromGroups = obj.optString("vod_play_from").split("$$$")
                val urlGroups = obj.optString("vod_play_url").split("$$$")
                val lines = urlGroups.mapIndexedNotNull { gIdx, group ->
                    val lineName = fromGroups.getOrNull(gIdx)?.trim().takeUnless { it.isNullOrBlank() } ?: "4K 直链 ${gIdx + 1}"
                    val eps = group.split("#").mapIndexedNotNull { eIdx, entry ->
                        val trimmed = entry.trim()
                        if (trimmed.isBlank()) return@mapIndexedNotNull null
                        val parts = trimmed.split("$", limit = 2)
                        val epTitle = if (parts.size == 2) parts[0].trim().ifBlank { "4K原画" } else "4K原画"
                        val epUrl = if (parts.size == 2) parts[1].trim() else parts[0].trim()
                        if (!epUrl.startsWith("http", ignoreCase = true)) return@mapIndexedNotNull null
                        UiEpisode(index = eIdx + 1, title = epTitle, streamUrl = epUrl)
                    }
                    if (eps.isEmpty()) null else UiPlayLine(name = lineName, pingMs = null, healthy = true, episodes = eps)
                }
                if (lines.isEmpty()) continue
                out.add(
                    UiMovie(
                        id = id,
                        siteKey = "open_uhd",
                        siteName = "真4K超清专区",
                        title = title,
                        posterUrl = pic,
                        year = year,
                        category = typeName,
                        quality = remarks,
                        pingMs = null,
                        description = content,
                        accentHex = palette[i % palette.size],
                        episodeCount = lines.first().episodes.size,
                        preloadedLines = lines
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    fun getLocalLanUrl(): String {
        val port = lanPushPort ?: 9977
        val ip = getLanIpv4()
        return "http://$ip:$port"
    }

    fun getLanRemoteUrl(): String {
        return "http://${getLanIpv4()}:${LanRemoteServer.PORT}"
    }

    private fun getLanIpv4(): String {
        return runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
                ?.hostAddress
        }.getOrNull() ?: "192.168.1.x"
    }
}
