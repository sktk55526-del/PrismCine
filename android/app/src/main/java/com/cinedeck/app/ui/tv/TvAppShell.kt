package com.cinedeck.app.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinedeck.app.BuildConfig
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.DeviceAdaptationProfile
import com.cinedeck.app.bridge.IptvChannel
import com.cinedeck.app.bridge.IptvRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiCategory
import com.cinedeck.app.bridge.UiEpisode
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.CinePosterImage
import com.cinedeck.app.ui.theme.PosterImageLoader
import com.cinedeck.app.ui.theme.QrCodeImage
import com.cinedeck.app.ui.theme.liquidGlassPill
import com.cinedeck.app.ui.theme.liquidGlassSurface
import com.cinedeck.app.ui.theme.tvFocusClickable
import com.cinedeck.app.update.AppUpdater
import com.cinedeck.app.update.ReleaseUpdateInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class TvTab(val label: String) {
    Home("首页"),
    Library("片库"),
    Live("直播"),
    History("历史"),
    Settings("设置"),
    Search("搜索"),
    Detail("详情")
}

/**
 * 持久化 TV 端导航状态（进出全屏播放器时不会丢失当前页、选中的影片和返回栈）
 */
class TvNavState {
    var activeTab by mutableStateOf(TvTab.Home)
    val backStack = mutableStateListOf<TvTab>()
    var focusedIndex by mutableIntStateOf(0)
    var selectedMovie by mutableStateOf<UiMovie?>(null)
    var selectedEpisode by mutableIntStateOf(1)

    fun navigateTo(target: TvTab) {
        if (target == activeTab) return
        if (target == TvTab.Home) {
            backStack.clear()
        } else {
            if (backStack.lastOrNull() != activeTab) {
                backStack.add(activeTab)
            }
            // 防止返回栈无限增长
            if (backStack.size > 16) {
                backStack.removeAt(0)
            }
        }
        activeTab = target
    }

    fun openDetail(movie: UiMovie) {
        selectedMovie = movie
        navigateTo(TvTab.Detail)
    }

    /** 返回上一页；如果已在首页则返回 false */
    fun popBack(): Boolean {
        if (backStack.isNotEmpty()) {
            activeTab = backStack.removeAt(backStack.lastIndex)
            return true
        }
        if (activeTab != TvTab.Home) {
            activeTab = TvTab.Home
            return true
        }
        return false
    }
}

@Composable
fun TvAppShell(
    repo: CineDeckRepository,
    deviceProfile: DeviceAdaptationProfile? = null,
    navState: TvNavState = remember { TvNavState() },
    glassOpacity: Int,
    onGlassOpacityChange: (Int) -> Unit,
    onPlayMovie: (UiMovie, Int) -> Unit,
    onExitApp: () -> Unit = {},
    onHomeReady: () -> Unit = {}
) {
    val activeTab = navState.activeTab
    var movies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }
    var searchHint by remember { mutableStateOf("输入片名或点击热搜词，一键全站搜片") }
    var categories by remember { mutableStateOf(listOf(UiCategory(null, "全部"))) }
    var selectedGroup by remember { mutableStateOf("全部") }
    // null 表示当前大类下的“全部”（展示该大类所有子分类汇总）；非 null 表示选了第二排具体子分类
    var selectedSubCategory by remember { mutableStateOf<UiCategory?>(null) }
    var activeGroupSubIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var configuredSites by remember { mutableStateOf(repo.getConfiguredSites()) }
    var activeSiteKey by remember { mutableStateOf(repo.activeSiteKey ?: configuredSites.firstOrNull()?.key) }
    var showQuickSitePicker by remember { mutableStateOf(false) }
    var libraryMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var libraryPage by remember { mutableIntStateOf(1) }
    var hasMoreLibrary by remember { mutableStateOf(true) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var libraryLoadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var historyMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var favoriteMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var hwDecode by remember { mutableStateOf(repo.hwDecode) }
    var skipIntroSec by remember { mutableIntStateOf(repo.skipIntroSec) }
    var adFilterEnabled by remember { mutableStateOf(repo.adFilterEnabled) }
    var useExoPlayer by remember { mutableStateOf(repo.useExoPlayer) }
    var homeBoard by remember { mutableStateOf("豆瓣热门") }
    var siteLatestMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    val context = LocalContext.current
    var iptvPresetId by remember {
        mutableStateOf(
            if (repo.iptvM3uUrl.isNotBlank()) "custom" else IptvRepository.getSelectedPresetId(context)
        )
    }
    var iptvLoading by remember { mutableStateOf(false) }
    var iptvChannels by remember { mutableStateOf<List<IptvChannel>>(IptvRepository.defaultChannels) }
    var availableUpdate by remember { mutableStateOf<ReleaseUpdateInfo?>(null) }
    var updateDownloadProgress by remember { mutableIntStateOf(-1) }
    var updateDownloadStatus by remember { mutableStateOf("") }
    var updateDialogError by remember { mutableStateOf<String?>(null) }
    var expandedQrUrl by remember { mutableStateOf<String?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var showExitToast by remember { mutableStateOf(false) }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()

    fun triggerSearch(kw: String) {
        val cleaned = kw.trim()
        searchQuery = cleaned
        if (cleaned.isNotEmpty()) {
            scope.launch {
                isSearching = true
                searchHint = "正在全站搜索中..."
                val start = System.currentTimeMillis()
                val hits = repo.searchAll(cleaned)
                val elapsed = System.currentTimeMillis() - start
                searchResults = hits
                searchHint = "找到 ${hits.size} 条结果 · 耗时 ${elapsed}ms"
                PosterImageLoader.prefetch(context, hits.map { it.posterUrl }, maxCount = 18)
                isSearching = false
            }
        }
    }

    // 监听手机局域网无线遥控器发来的搜索与切页指令
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            when (cmd) {
                is RemoteCommand.Search -> {
                    navState.navigateTo(TvTab.Search)
                    triggerSearch(cmd.keyword)
                }
                is RemoteCommand.Navigate -> {
                    val target = TvTab.entries.find { it.name.equals(cmd.tabName, ignoreCase = true) }
                    if (target != null) navState.navigateTo(target)
                }
                is RemoteCommand.PushSubscription -> {
                    scope.launch {
                        repo.syncSubscription(cmd.url).onSuccess {
                            reloadTick++
                        }
                    }
                }
                is RemoteCommand.PushIptv -> {
                    repo.saveIptvM3uUrl(cmd.url)
                    val targetPreset = if (cmd.url.isNotBlank()) "custom" else "ipv4_fast"
                    iptvPresetId = targetPreset
                    IptvRepository.saveSelectedPresetId(context, targetPreset)
                    scope.launch {
                        iptvLoading = true
                        iptvChannels = IptvRepository.loadChannels(cmd.url, targetPreset)
                        iptvLoading = false
                    }
                }
                else -> Unit
            }
        }
    }

    // 遥控器返回键逐层回退：先关放大二维码弹窗 -> 详情 -> 上一页 -> 首页 -> 再按一次退出到桌面
    BackHandler(enabled = true) {
        if (expandedQrUrl != null) {
            expandedQrUrl = null
        } else if (!navState.popBack()) {
            val now = System.currentTimeMillis()
            if (now - lastBackPressMs < 2000L) {
                onExitApp()
            } else {
                lastBackPressMs = now
                showExitToast = true
            }
        }
    }

    LaunchedEffect(showExitToast) {
        if (showExitToast) {
            delay(2000L)
            showExitToast = false
        }
    }

    fun switchHomeBoard(board: String) {
        homeBoard = board
        navState.focusedIndex = 0
        scope.launch {
            if (board == "站内最新") {
                if (siteLatestMovies.isNotEmpty()) movies = siteLatestMovies
            } else {
                val douban = repo.loadDoubanHot(board)
                if (douban.isNotEmpty()) {
                    movies = douban
                    PosterImageLoader.prefetch(context, douban.map { it.posterUrl }, maxCount = 24)
                } else if (siteLatestMovies.isNotEmpty()) {
                    movies = siteLatestMovies
                }
            }
        }
    }

    fun reloadAllData() {
        selectedGroup = "全部"
        selectedSubCategory = null
        libraryPage = 1

        // 1) 豆瓣热门榜独立并发出发（~0.4s 极速出首页海报）
        scope.launch {
            if (homeBoard != "站内最新") {
                val doubanHot = repo.loadDoubanHot(homeBoard)
                if (doubanHot.isNotEmpty()) {
                    movies = doubanHot
                    PosterImageLoader.prefetch(context, doubanHot.map { it.posterUrl }, maxCount = 18)
                    onHomeReady()
                }
            }
        }

        // 2) 片库首屏先拉第 1 页立刻出画，再后台静默串行补齐到 80 部（不堵车、下翻丝滑不断档）
        scope.launch {
            val rawFeed = repo.loadHomeFeed(pages = 1)
            val filtered = rawFeed.filter { groupForCategoryName(it.category) != "体育" }
            siteLatestMovies = filtered
            if (selectedGroup == "全部" && selectedSubCategory == null) {
                libraryMovies = filtered
                libraryPage = 1
            }
            if (movies.isEmpty() || homeBoard == "站内最新") {
                movies = filtered
                PosterImageLoader.prefetch(context, filtered.map { it.posterUrl }, maxCount = 18)
            }
            onHomeReady()

            // 后台静默补齐「全部」片库到 80 部（串行单请求，绝不抢网）
            var acc = filtered
            var pg = 1
            while (acc.size < 80 && pg < 4) {
                delay(180)
                pg++
                val more = repo.loadCategoryPage(null, pg).filter { groupForCategoryName(it.category) != "体育" }
                if (more.isEmpty()) break
                val seen = acc.map { "${it.siteKey}_${it.id}" }.toSet()
                val fresh = more.filter { "${it.siteKey}_${it.id}" !in seen }
                if (fresh.isEmpty()) break
                acc = acc + fresh
                siteLatestMovies = acc
                if (selectedGroup == "全部" && selectedSubCategory == null) {
                    libraryMovies = acc
                    libraryPage = pg
                }
            }
        }

        // 3) 仅拉取分类列表，不做开机狂发后台预热，彻底避免与首页/海报/播放抢占采集站连接
        scope.launch {
            categories = repo.loadCategories()
        }

        // 4) 本地历史/收藏与直播源独立并发，绝不阻塞片库
        scope.launch {
            historyMovies = repo.loadWatchHistory()
            favoriteMovies = repo.loadFavorites()
            configuredSites = repo.getConfiguredSites()
            activeSiteKey = repo.activeSiteKey ?: configuredSites.firstOrNull()?.key
        }
        scope.launch {
            iptvChannels = IptvRepository.loadChannels(repo.iptvM3uUrl, iptvPresetId)
        }
    }

    LaunchedEffect(reloadTick) {
        if (reloadTick > 0) reloadAllData()
    }

    LaunchedEffect(Unit) {
        reloadAllData()
        // 后台静默同步 GitHub 每日自动维护的最新片源（免重装自动热更）
        repo.syncCloudDailySources(force = false)
        // 启动 2 秒后后台静默检测 GitHub / 云端 OTA 更新
        if (repo.updateFeedUrl.isNotBlank()) {
            delay(2000)
            AppUpdater.checkForUpdate(repo.updateFeedUrl).onSuccess { info ->
                if (info.hasUpdate) {
                    availableUpdate = info
                }
            }
        }
    }

    LaunchedEffect(activeTab) {
        if (activeTab == TvTab.History) {
            historyMovies = repo.loadWatchHistory()
            favoriteMovies = repo.loadFavorites()
            configuredSites = repo.getConfiguredSites()
            activeSiteKey = repo.activeSiteKey ?: configuredSites.firstOrNull()?.key
        }
    }

    // 片库不盲目后台预加载，把 100% 网络通道留给当前屏幕上肉眼可见的海报优先出图

    val heroMovie = movies.getOrNull(navState.focusedIndex) ?: movies.firstOrNull()
    val ambientColor = Color(heroMovie?.accentHex ?: 0xFFD47234)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        ambientColor.copy(alpha = 0.42f),
                        Color(0xFF141B29),
                        CineDeckColors.DeepNight
                    )
                )
            )
    ) {
        // 顶部悬浮液态玻璃胶囊导航栏 (tvOS 27 风格)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp, vertical = 20.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 左侧品牌胶囊 + 片库快捷换源胶囊（位于品牌与主导航之间的空位）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .height(44.dp)
                        .tvFocusClickable(shape = CircleShape) { navState.navigateTo(TvTab.Home) }
                        .liquidGlassPill(false)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(com.cinedeck.app.R.drawable.ic_prism_mark),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp)
                    )
                    Text("PrismCine", color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }

                if (activeTab == TvTab.Library) {
                    val activeSiteName = remember(configuredSites, activeSiteKey) {
                        configuredSites.find { it.key == activeSiteKey }?.name
                            ?: configuredSites.firstOrNull()?.name
                            ?: "换源"
                    }
                    Row(
                        modifier = Modifier
                            .height(44.dp)
                            .tvFocusClickable(shape = CircleShape) { showQuickSitePicker = true }
                            .liquidGlassPill(false)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "⇄ $activeSiteName",
                            color = Color(0xFF7DD3FC),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // 中间主导航胶囊（整合搜索）
            Row(
                modifier = Modifier
                    .height(44.dp)
                    .liquidGlassPill(false)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(TvTab.Home, TvTab.Library, TvTab.Live, TvTab.Search, TvTab.History, TvTab.Settings).forEach { tab ->
                    val isSelected = activeTab == tab || (activeTab == TvTab.Detail && tab == TvTab.Home)
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) { navState.navigateTo(tab) }
                            .liquidGlassPill(selected = isSelected)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tab.label,
                            color = if (isSelected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary.copy(alpha = 0.85f),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // 右侧线路状态胶囊
            Row(
                modifier = Modifier
                    .height(44.dp)
                    .liquidGlassPill(false)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(CineDeckColors.StatusHealthy)
                )
                Text(
                    text = "${heroMovie?.pingMs ?: 38}ms",
                    color = CineDeckColors.TextPrimary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 主内容区
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 84.dp, start = 32.dp, end = 32.dp, bottom = 24.dp)
        ) {
            when (activeTab) {
                TvTab.Home -> TvHomeContent(
                    movies = movies,
                    activeBoard = homeBoard,
                    onSelectBoard = { switchHomeBoard(it) },
                    focusedIndex = navState.focusedIndex,
                    onFocusChange = { navState.focusedIndex = it },
                    onOpenDetail = { movie -> navState.openDetail(movie) },
                    onPlay = { onPlayMovie(it, 1) }
                )

                TvTab.Live -> TvLiveContent(
                    channels = iptvChannels,
                    selectedPresetId = iptvPresetId,
                    hasCustomUrl = repo.iptvM3uUrl.isNotBlank(),
                    isSwitchingSource = iptvLoading,
                    onSelectPreset = { newPreset ->
                        iptvPresetId = newPreset
                        IptvRepository.saveSelectedPresetId(context, newPreset)
                        scope.launch {
                            iptvLoading = true
                            iptvChannels = IptvRepository.loadChannels(repo.iptvM3uUrl, newPreset)
                            iptvLoading = false
                        }
                    },
                    onPlayChannel = { groupChannels, idx ->
                        val ch = groupChannels[idx]
                        val liveEpisodes = groupChannels.mapIndexed { i, item ->
                            UiEpisode(index = i + 1, title = item.name, streamUrl = item.streamUrl)
                        }
                        val liveMovie = UiMovie(
                            id = "iptv_${ch.name}",
                            siteKey = "iptv",
                            siteName = "电视直播",
                            title = ch.group,
                            posterUrl = ch.logoUrl.orEmpty(),
                            year = "LIVE",
                            category = ch.group,
                            quality = "直播",
                            pingMs = 28,
                            description = "电视直播频道（清屏时按遥控器上下键直接换台）",
                            episodeCount = liveEpisodes.size,
                            preloadedLines = listOf(
                                UiPlayLine(
                                    name = "${ch.group} 直播线路",
                                    pingMs = 28,
                                    healthy = true,
                                    episodes = liveEpisodes
                                )
                            )
                        )
                        onPlayMovie(liveMovie, idx + 1)
                    }
                )

                TvTab.Library -> TvLibraryContent(
                    categories = categories,
                    selectedGroup = selectedGroup,
                    selectedSubCategory = selectedSubCategory,
                    movies = libraryMovies,
                    isLoadingMore = isLoadingMore,
                    sites = configuredSites,
                    activeSiteKey = activeSiteKey,
                    onSwitchSite = { key ->
                        activeSiteKey = key
                        repo.selectActiveSite(key)
                        libraryLoadJob?.cancel()
                        reloadAllData()
                    },
                    onSelectGroup = { group, subIds ->
                        selectedGroup = group
                        selectedSubCategory = null
                        activeGroupSubIds = subIds
                        libraryLoadJob?.cancel()
                        val instantPreview = if (group == "全部") {
                            siteLatestMovies
                        } else {
                            siteLatestMovies.filter { groupForCategoryName(it.category) == group }
                        }
                        if (instantPreview.isNotEmpty()) libraryMovies = instantPreview
                        libraryLoadJob = scope.launch {
                            isLoadingMore = true
                            libraryPage = 1
                            hasMoreLibrary = true
                            var acc = if (group == "全部") {
                                siteLatestMovies.ifEmpty {
                                    repo.loadCategoryPage(null, 1).filter { groupForCategoryName(it.category) != "体育" }
                                }
                            } else {
                                repo.loadMultiCategoryPage(subIds, 1)
                            }
                            if (acc.isNotEmpty()) libraryMovies = acc
                            hasMoreLibrary = acc.isNotEmpty()
                            isLoadingMore = false

                            // 首屏 20 部已秒出，后台静默串行补齐到 80 部，下翻连续丝滑
                            var pg = if (group == "全部" && acc.size >= 40) (acc.size / 20).coerceAtLeast(1) else 1
                            while (acc.size < 80 && pg < 4 && hasMoreLibrary) {
                                delay(140)
                                pg++
                                val more = if (group == "全部") {
                                    repo.loadCategoryPage(null, pg).filter { groupForCategoryName(it.category) != "体育" }
                                } else {
                                    repo.loadMultiCategoryPage(subIds, pg)
                                }
                                if (more.isEmpty()) {
                                    hasMoreLibrary = false
                                    break
                                }
                                val seen = acc.map { "${it.siteKey}_${it.id}" }.toSet()
                                val fresh = more.filter { "${it.siteKey}_${it.id}" !in seen }
                                if (fresh.isEmpty()) break
                                acc = acc + fresh
                                libraryMovies = acc
                                libraryPage = pg
                            }
                        }
                    },
                    onSelectSubCategory = { sub ->
                        if (sub?.id != selectedSubCategory?.id) {
                            selectedSubCategory = sub
                            libraryLoadJob?.cancel()
                            libraryLoadJob = scope.launch {
                                isLoadingMore = true
                                libraryPage = 1
                                hasMoreLibrary = true
                                var acc = if (sub == null) {
                                    if (selectedGroup == "全部") repo.loadCategoryPage(null, 1).filter { groupForCategoryName(it.category) != "体育" }
                                    else repo.loadMultiCategoryPage(activeGroupSubIds, 1)
                                } else {
                                    repo.loadCategoryPage(sub.id, 1)
                                }
                                libraryMovies = acc
                                hasMoreLibrary = acc.isNotEmpty()
                                isLoadingMore = false

                                var pg = 1
                                while (acc.size < 80 && pg < 4 && hasMoreLibrary) {
                                    delay(140)
                                    pg++
                                    val more = if (sub == null) {
                                        if (selectedGroup == "全部") repo.loadCategoryPage(null, pg).filter { groupForCategoryName(it.category) != "体育" }
                                        else repo.loadMultiCategoryPage(activeGroupSubIds, pg)
                                    } else {
                                        repo.loadCategoryPage(sub.id, pg)
                                    }
                                    if (more.isEmpty()) {
                                        hasMoreLibrary = false
                                        break
                                    }
                                    val seen = acc.map { "${it.siteKey}_${it.id}" }.toSet()
                                    val fresh = more.filter { "${it.siteKey}_${it.id}" !in seen }
                                    if (fresh.isEmpty()) break
                                    acc = acc + fresh
                                    libraryMovies = acc
                                    libraryPage = pg
                                }
                            }
                        }
                    },
                    onReachBottom = {
                        if (!isLoadingMore && hasMoreLibrary) {
                            scope.launch {
                                isLoadingMore = true
                                val next = libraryPage + 1
                                val more = when {
                                    selectedSubCategory != null -> repo.loadCategoryPage(selectedSubCategory?.id, next)
                                    selectedGroup == "全部" -> repo.loadCategoryPage(null, next).filter { groupForCategoryName(it.category) != "体育" }
                                    else -> repo.loadMultiCategoryPage(activeGroupSubIds, next)
                                }
                                if (more.isNotEmpty()) {
                                    libraryPage = next
                                    val existing = libraryMovies.map { "${it.siteKey}_${it.id}" }.toSet()
                                    val fresh = more.filter { "${it.siteKey}_${it.id}" !in existing }
                                    if (fresh.isNotEmpty()) {
                                        libraryMovies = libraryMovies + fresh
                                    } else {
                                        hasMoreLibrary = false
                                    }
                                } else {
                                    hasMoreLibrary = false
                                }
                                isLoadingMore = false
                            }
                        }
                    },
                    onOpenDetail = { movie -> navState.openDetail(movie) }
                )

                TvTab.Search -> TvSearchContent(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    isSearching = isSearching,
                    searchHint = searchHint,
                    results = searchResults,
                    searchHistory = repo.getSearchHistory(),
                    lanRemoteUrl = repo.getLanRemoteUrl(),
                    onExpandQr = { expandedQrUrl = it },
                    onClearHistory = {
                        repo.clearSearchHistory()
                        searchHint = "已清空搜索历史"
                    },
                    onSubmitSearch = { kw -> triggerSearch(kw) },
                    onOpenDetail = { movie -> navState.openDetail(movie) }
                )

                TvTab.Detail -> {
                    val m = navState.selectedMovie ?: heroMovie
                    if (m != null) {
                        val isFav = favoriteMovies.any { it.id == m.id && it.siteKey == m.siteKey }
                        TvDetailContent(
                            repo = repo,
                            movie = m,
                            isFavorite = isFav,
                            selectedEp = navState.selectedEpisode,
                            onSelectEp = { navState.selectedEpisode = it },
                            onToggleFavorite = {
                                scope.launch {
                                    repo.toggleFavorite(m)
                                    favoriteMovies = repo.loadFavorites()
                                }
                            },
                            onPlay = { epIdx, orderedLines ->
                                navState.selectedEpisode = epIdx
                                val playTarget = if (orderedLines.isNotEmpty()) {
                                    m.copy(preloadedLines = orderedLines)
                                } else m
                                onPlayMovie(playTarget, epIdx)
                            },
                            onBack = { navState.popBack() }
                        )
                    }
                }

                TvTab.History -> TvHistoryContent(
                    historyMovies = historyMovies,
                    favoriteMovies = favoriteMovies,
                    onPlay = { onPlayMovie(it, it.episodeCount.coerceAtLeast(1)) },
                    onOpenDetail = { movie -> navState.openDetail(movie) }
                )

                TvTab.Settings -> TvSettingsContent(
                    repo = repo,
                    deviceProfile = deviceProfile,
                    glassOpacity = glassOpacity,
                    onGlassOpacityChange = onGlassOpacityChange,
                    hwDecode = hwDecode,
                    skipIntroSec = skipIntroSec,
                    adFilterEnabled = adFilterEnabled,
                    useExoPlayer = useExoPlayer,
                    onToggleHwDecode = {
                        hwDecode = !hwDecode
                        repo.savePreferences(glassOpacity, hwDecode, skipIntroSec)
                    },
                    onToggleAdFilter = {
                        adFilterEnabled = !adFilterEnabled
                        repo.setAdFilter(adFilterEnabled)
                    },
                    onTogglePlayerCore = {
                        useExoPlayer = !useExoPlayer
                        repo.setUseExoPlayer(useExoPlayer)
                    },
                    onCycleSkipIntro = {
                        val opts = listOf(0, 60, 90, 120)
                        val next = opts[(opts.indexOf(skipIntroSec) + 1) % opts.size]
                        skipIntroSec = next
                        repo.savePreferences(glassOpacity, hwDecode, next)
                    },
                    onSaveIptvUrl = { newUrl ->
                        repo.saveIptvM3uUrl(newUrl)
                        val targetPreset = if (newUrl.isNotBlank()) "custom" else "ipv4_fast"
                        iptvPresetId = targetPreset
                        IptvRepository.saveSelectedPresetId(context, targetPreset)
                        scope.launch {
                            iptvLoading = true
                            iptvChannels = IptvRepository.loadChannels(newUrl, targetPreset)
                            iptvLoading = false
                        }
                    },
                    onUpdateFound = { info ->
                        updateDialogError = null
                        updateDownloadProgress = -1
                        availableUpdate = info
                    },
                    onExpandQr = { expandedQrUrl = it },
                    onRefreshFeed = { reloadAllData() }
                )
            }
        }

        // 片库顶部快捷换源弹窗
        if (showQuickSitePicker) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { showQuickSitePicker = false }) {
                Column(
                    modifier = Modifier
                        .width(560.dp)
                        .heightIn(max = 420.dp)
                        .liquidGlassSurface(RoundedCornerShape(26.dp), elevated = true)
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "快捷切换片源站（共 ${configuredSites.size} 个）",
                            color = CineDeckColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Box(
                            modifier = Modifier
                                .tvFocusClickable(shape = CircleShape) { showQuickSitePicker = false }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("关闭", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(4.dp),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        items(configuredSites) { site ->
                            val selected = site.key == activeSiteKey
                            Row(
                                modifier = Modifier
                                    .height(38.dp)
                                    .tvFocusClickable(shape = CircleShape, focusScale = 1.04f) {
                                        showQuickSitePicker = false
                                        activeSiteKey = site.key
                                        repo.selectActiveSite(site.key)
                                        libraryLoadJob?.cancel()
                                        reloadAllData()
                                    }
                                    .liquidGlassPill(selected = selected)
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(if (site.healthy) CineDeckColors.StatusHealthy else CineDeckColors.StatusError)
                                )
                                Text(
                                    site.name,
                                    color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        // 首页再按一次退出提示胶囊（深邃高对比玻璃底，浮在海报上清晰不透字）
        if (showExitToast) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 40.dp)
                    .clip(CircleShape)
                    .background(Color(0xEB0E1320))
                    .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                    .padding(horizontal = 24.dp, vertical = 11.dp)
            ) {
                Text(
                    "再按一次返回键退出 PrismCine",
                    color = CineDeckColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // 超大高清二维码放大弹窗（客厅 3~4 米外手机一扫秒识别）
        expandedQrUrl?.let { qrUrl ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .width(380.dp)
                        .liquidGlassSurface(RoundedCornerShape(30.dp), elevated = true)
                        .padding(26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("手机扫码无线遥控 & 搜片", color = CineDeckColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    QrCodeImage(content = qrUrl, size = 240.dp)
                    Text(qrUrl, color = Color(0xFF7DD3FC), fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    Text("同一 Wi-Fi 下微信或相机扫码，手机打字发给电视搜索", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .tvFocusClickable(shape = CircleShape) { expandedQrUrl = null }
                            .liquidGlassPill(selected = true),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("关闭（或按返回键）", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        // GitHub 云端 OTA 发现新版本弹窗（独立 Dialog 锁焦 + 首帧自动聚焦到「立即更新」按钮）
        availableUpdate?.let { info ->
            val updateBtnFocus = remember(info) { FocusRequester() }
            androidx.compose.ui.window.Dialog(
                onDismissRequest = {
                    if (updateDownloadProgress !in 0..99) {
                        availableUpdate = null
                        updateDownloadProgress = -1
                        updateDialogError = null
                    }
                }
            ) {
                LaunchedEffect(info) {
                    delay(60)
                    runCatching { updateBtnFocus.requestFocus() }
                }
                Column(
                    modifier = Modifier
                        .width(460.dp)
                        .liquidGlassSurface(RoundedCornerShape(28.dp), elevated = true)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        "发现新版本 PrismCine v${info.versionName}",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "当前版本 v${BuildConfig.VERSION_NAME} → 最新版本 v${info.versionName}",
                        color = Color(0xFF7DD3FC),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        info.notes,
                        color = CineDeckColors.TextSecondary,
                        fontSize = 13.sp,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (updateDownloadProgress in 0..100) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LinearProgressIndicator(
                                progress = { updateDownloadProgress / 100f },
                                color = Color(0xFF7DD3FC),
                                trackColor = Color.White.copy(alpha = 0.16f),
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)
                            )
                            Text(
                                updateDownloadStatus.ifBlank {
                                    if (updateDownloadProgress < 100) "正在下载更新包 $updateDownloadProgress%..." else "下载完成，正在拉起系统安装..."
                                },
                                color = CineDeckColors.TextSecondary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }

                    updateDialogError?.let { err ->
                        Text(err, color = CineDeckColors.StatusError, fontSize = 12.sp)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .focusRequester(updateBtnFocus)
                                .tvFocusClickable(shape = CircleShape, enabled = updateDownloadProgress !in 0..99) {
                                    scope.launch {
                                        updateDialogError = null
                                        updateDownloadProgress = 0
                                        updateDownloadStatus = "正在测速连接下载节点..."
                                        val dl = AppUpdater.downloadApk(
                                            context = context,
                                            apkUrl = info.apkUrl,
                                            onStatus = { st -> updateDownloadStatus = st },
                                            onProgress = { pct -> updateDownloadProgress = pct }
                                        )
                                        dl.fold(
                                            onSuccess = { file ->
                                                AppUpdater.triggerSystemInstall(context, file).fold(
                                                    onSuccess = { updateDownloadProgress = -1 },
                                                    onFailure = { e ->
                                                        updateDialogError = e.message
                                                        updateDownloadProgress = -1
                                                    }
                                                )
                                            },
                                            onFailure = { e ->
                                                updateDialogError = e.message ?: "下载失败，请稍后重试"
                                                updateDownloadProgress = -1
                                            }
                                        )
                                    }
                                }
                                .liquidGlassPill(selected = true),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (updateDownloadProgress in 0..99) "下载中..." else "立即更新",
                                color = CineDeckColors.DeepNight,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    availableUpdate = null
                                    updateDownloadProgress = -1
                                    updateDialogError = null
                                }
                                .liquidGlassPill(false),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("稍后再说", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvHomeContent(
    movies: List<UiMovie>,
    activeBoard: String,
    onSelectBoard: (String) -> Unit,
    focusedIndex: Int,
    onFocusChange: (Int) -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onPlay: (UiMovie) -> Unit
) {
    val boards = remember { listOf("豆瓣热门", "豆瓣热剧", "豆瓣动漫", "豆瓣综艺", "站内最新") }
    val hero = movies.getOrNull(focusedIndex) ?: return
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Hero 焦点介绍区
        Column(
            modifier = Modifier
                .fillMaxWidth(0.65f)
                .padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .liquidGlassPill(false)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                Text(
                    text = "${hero.quality} · ${hero.pingMs ?: 38}ms · ${hero.year} · ${hero.category}",
                    color = CineDeckColors.TextPrimary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            Text(hero.title, color = CineDeckColors.TextPrimary, fontSize = 34.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                cleanHtmlText(hero.description),
                color = CineDeckColors.TextSecondary,
                fontSize = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 4.dp)) {
                Box(
                    modifier = Modifier
                        .height(44.dp)
                        .tvFocusClickable(shape = CircleShape) { onPlay(hero) }
                        .liquidGlassPill(selected = true)
                        .padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("立即播放", color = CineDeckColors.DeepNight, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
                Box(
                    modifier = Modifier
                        .height(44.dp)
                        .tvFocusClickable(shape = CircleShape) { onOpenDetail(hero) }
                        .liquidGlassPill(selected = false)
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("详情与选集", color = CineDeckColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        // 榜单切换条 + 海报横排（支持豆瓣热门榜 / 站内最新）
        Column(
            modifier = Modifier.padding(top = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                boards.forEach { b ->
                    val selected = b == activeBoard
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .tvFocusClickable(shape = CircleShape) { onSelectBoard(b) }
                            .liquidGlassPill(selected = selected)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = b,
                            color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                        )
                    }
                }
            }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 10.dp)
            ) {
                itemsIndexed(movies) { index, item ->
                    val cardShape = RoundedCornerShape(18.dp)
                    Box(
                        modifier = Modifier
                            .width(142.dp)
                            .height(210.dp)
                            .tvFocusClickable(
                                shape = cardShape,
                                focusScale = 1.06f,
                                borderWidth = 2.8.dp,
                                onFocused = { onFocusChange(index) }
                            ) {
                                onFocusChange(index)
                                onOpenDetail(item)
                            }
                            .clip(cardShape)
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(item.accentHex), Color(0xFF141824))
                                )
                            )
                            .border(
                                width = 1.dp,
                                color = Color.White.copy(alpha = 0.16f),
                                shape = cardShape
                            )
                    ) {
                        CinePosterImage(
                            url = item.posterUrl,
                            contentDescription = item.title,
                            modifier = Modifier.fillMaxSize()
                        )
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.Transparent, Color(0xDD0A0C12))
                                    )
                                )
                                .padding(10.dp)
                        ) {
                            Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${item.year} · ${item.quality}", color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

private fun groupForCategoryName(name: String): String {
    val c = name.trim()
    return when {
        c.contains("体育") || c.contains("足球") || c.contains("篮球") || c.contains("台球") ||
            c.contains("赛事") || c.contains("网球") || c.contains("NBA") || c.contains("CBA") -> "体育"
        c.contains("短剧") || c.contains("漫剧") || c.contains("爽剧") || c.contains("仙侠") ||
            c.contains("都市") || c.contains("穿越") || c.contains("总裁") || c.contains("民国") ||
            c.contains("脑洞") || c.contains("女频") -> "短剧"
        c.contains("纪录") || c.contains("记录") -> "纪录片"
        c.contains("动漫") || c.contains("动画") || c.contains("番") || c.contains("儿歌") -> "动漫"
        c.contains("综艺") || c.contains("晚会") || c.contains("演唱会") -> "综艺"
        c.endsWith("片") || c.contains("电影") -> "电影"
        c.contains("剧") -> "剧集"
        else -> "其他"
    }
}

private fun isGenericParentLabel(group: String, rawName: String): Boolean {
    val n = rawName.trim()
    return when (group) {
        "电影" -> n == "电影" || n == "电影片" || n == "影片"
        "剧集" -> n == "剧集" || n == "连续剧" || n == "电视剧" || n == "剧"
        "动漫" -> n == "动漫" || n == "动画" || n == "动画片" || n == "动漫片"
        "综艺" -> n == "综艺" || n == "综艺片"
        "体育" -> n == "体育" || n == "体育赛事"
        "短剧" -> n == "短剧" || n == "短剧大全"
        "纪录片" -> n == "纪录片" || n == "记录片" || n == "纪录"
        else -> n == group
    }
}

@Composable
private fun TvLibraryContent(
    categories: List<UiCategory>,
    selectedGroup: String,
    selectedSubCategory: UiCategory?,
    movies: List<UiMovie>,
    isLoadingMore: Boolean,
    sites: List<com.cinedeck.app.bridge.UiSiteStatus> = emptyList(),
    activeSiteKey: String? = null,
    onSwitchSite: (String) -> Unit = {},
    onSelectGroup: (String, List<String>) -> Unit,
    onSelectSubCategory: (UiCategory?) -> Unit,
    onReachBottom: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit
) {
    val gridState = rememberLazyGridState()
    val grouped = remember(categories) {
        val map = linkedMapOf<String, MutableList<UiCategory>>(
            "电影" to mutableListOf(),
            "剧集" to mutableListOf(),
            "动漫" to mutableListOf(),
            "综艺" to mutableListOf(),
            "短剧" to mutableListOf(),
            "纪录片" to mutableListOf(),
            "体育" to mutableListOf()
        )
        categories.filter { it.id != null }.forEach { cat ->
            val g = groupForCategoryName(cat.name)
            map[g]?.add(cat)
        }
        map
    }
    val topGroups = remember(grouped) {
        listOf("全部") + grouped.filter { it.value.isNotEmpty() }.keys.toList()
    }
    val visibleSubCategories = remember(grouped, selectedGroup) {
        grouped[selectedGroup].orEmpty().filterNot { isGenericParentLabel(selectedGroup, it.name) }
    }

    var selectedYear by remember { mutableStateOf("全部年份") }
    var densityIdx by remember { mutableIntStateOf(0) } // 0=标准 140dp, 1=大图 178dp, 2=紧凑 114dp
    val densityLabels = remember { listOf("标准海报", "大图护眼", "紧凑多列") }
    val cardMinWidths = remember { listOf(140.dp, 178.dp, 114.dp) }
    val cardHeights = remember { listOf(210.dp, 256.dp, 174.dp) }
    val yearOptions = remember { listOf("全部年份", "2026", "2025", "2024", "2023", "更早") }

    val filteredMovies = remember(movies, selectedYear) {
        when (selectedYear) {
            "全部年份" -> movies
            "更早" -> movies.filter { m ->
                val y = m.year.take(4).toIntOrNull()
                y != null && y <= 2022
            }
            else -> movies.filter { it.year.contains(selectedYear) }
        }
    }

    // 当海报网格向下滚动离开顶部第一排时，自动丝滑折叠「年份 + 子分类」两排筛选栏，腾出更多海报视野
    val showFilterRows by remember {
        derivedStateOf {
            gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset <= 24
        }
    }

    // 滚动到接近底部时自动无缝加载下一页
    val shouldLoadMore by remember(movies.size) {
        derivedStateOf {
            val total = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible >= total - 15
        }
    }
    LaunchedEffect(shouldLoadMore, movies.size) {
        if (shouldLoadMore) {
            onReachBottom()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 第一排：精简的 6 大分类胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                topGroups.forEach { group ->
                    val active = group == selectedGroup
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                val rawList = grouped[group].orEmpty()
                                val realSubs = rawList.filterNot { isGenericParentLabel(group, it.name) }
                                val subIds = if (group == "全部") emptyList()
                                else (realSubs.ifEmpty { rawList }).mapNotNull { it.id }
                                onSelectGroup(group, subIds)
                            }
                            .liquidGlassPill(selected = active)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            group,
                            color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                        )
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isLoadingMore) {
                    Text(
                        text = "加载中...",
                        color = Color(0xFF7DD3FC),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (!showFilterRows) {
                    val activeFilterHint = buildList {
                        if (selectedYear != "全部年份") add(selectedYear)
                        selectedSubCategory?.name?.let { add(it) }
                    }.joinToString(" · ")
                    if (activeFilterHint.isNotEmpty()) {
                        Text(
                            text = activeFilterHint,
                            color = Color(0xFF7DD3FC),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .height(30.dp)
                        .tvFocusClickable(shape = CircleShape) {
                            densityIdx = (densityIdx + 1) % densityLabels.size
                        }
                        .liquidGlassPill(false)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(densityLabels[densityIdx], color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                }
                Text(
                    text = if (isLoadingMore) "自动加载中..." else "${filteredMovies.size} 部",
                    color = CineDeckColors.TextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 年份快捷筛选条 + 第二排子分类（向下逛海报时自动丝滑折叠收起，回到顶部自动展开）
        AnimatedVisibility(
            visible = showFilterRows,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    items(yearOptions) { yr ->
                        val active = yr == selectedYear
                        Box(
                            modifier = Modifier
                                .height(26.dp)
                                .tvFocusClickable(shape = CircleShape) { selectedYear = yr }
                                .liquidGlassPill(selected = active)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                yr,
                                color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                // 第二排：默认选中「全部」（展示该大类全部片源），点具体子分类才细化筛选
                if (selectedGroup != "全部" && visibleSubCategories.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) {
                        item {
                            val allSubActive = selectedSubCategory == null
                            Box(
                                modifier = Modifier
                                    .height(28.dp)
                                    .tvFocusClickable(shape = CircleShape) { onSelectSubCategory(null) }
                                    .liquidGlassPill(selected = allSubActive)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "全部$selectedGroup",
                                    color = if (allSubActive) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                        items(visibleSubCategories) { sub ->
                            val active = sub.id == selectedSubCategory?.id
                            Box(
                                modifier = Modifier
                                    .height(28.dp)
                                    .tvFocusClickable(shape = CircleShape) { onSelectSubCategory(sub) }
                                    .liquidGlassPill(selected = active)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    sub.name,
                                    color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(cardMinWidths[densityIdx]),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
        ) {
            items(filteredMovies) { item ->
                val cardShape = RoundedCornerShape(18.dp)
                Box(
                    modifier = Modifier
                        .height(cardHeights[densityIdx])
                        .tvFocusClickable(shape = cardShape, focusScale = 1.05f, borderWidth = 2.8.dp) { onOpenDetail(item) }
                        .clip(cardShape)
                        .background(Brush.linearGradient(listOf(Color(item.accentHex), Color(0xFF141824))))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), cardShape)
                ) {
                    CinePosterImage(
                        url = item.posterUrl,
                        contentDescription = item.title,
                        modifier = Modifier.fillMaxSize()
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD0A0C12))))
                            .padding(10.dp)
                    ) {
                        Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.year} · ${item.category}", color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSearchContent(
    query: String,
    onQueryChange: (String) -> Unit,
    isSearching: Boolean,
    searchHint: String,
    results: List<UiMovie>,
    searchHistory: List<String>,
    lanRemoteUrl: String,
    onExpandQr: (String) -> Unit,
    onClearHistory: () -> Unit,
    onSubmitSearch: (String) -> Unit,
    onOpenDetail: (UiMovie) -> Unit
) {
    val hotKeywords = listOf("三体", "沙丘", "庆余年", "柯南", "海贼王", "凡人修仙传")
    var localHistory by remember(searchHistory) { mutableStateOf(searchHistory) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
        // 搜索栏 + 搜索按钮 + 手机扫码搜片二维码
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("输入片名或右侧手机扫码打字搜片", color = CineDeckColors.TextMuted, fontSize = 13.sp) },
                singleLine = true,
                shape = CircleShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = CineDeckColors.TextPrimary,
                    unfocusedTextColor = CineDeckColors.TextPrimary,
                    focusedBorderColor = Color.White.copy(alpha = 0.7f),
                    unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
                    cursorColor = CineDeckColors.TextPrimary
                ),
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .height(48.dp)
                    .tvFocusClickable(shape = CircleShape, enabled = !isSearching) { onSubmitSearch(query) }
                    .liquidGlassPill(selected = true)
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (isSearching) "搜索中..." else "全站搜索",
                    color = CineDeckColors.DeepNight,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Row(
                modifier = Modifier
                    .tvFocusClickable(shape = RoundedCornerShape(18.dp)) { onExpandQr(lanRemoteUrl) }
                    .liquidGlassSurface(RoundedCornerShape(18.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                QrCodeImage(content = lanRemoteUrl, size = 54.dp)
                Column {
                    Text("手机扫码搜片", color = CineDeckColors.TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    Text("按 OK 放大扫码", color = Color(0xFF7DD3FC), fontSize = 10.sp)
                }
            }
        }

        // 热门快捷搜索胶囊 + 状态提示
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                hotKeywords.forEach { kw ->
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .tvFocusClickable(shape = CircleShape) { onSubmitSearch(kw) }
                            .liquidGlassPill(selected = query == kw)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            kw,
                            color = if (query == kw) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
            Text(searchHint, color = CineDeckColors.TextSecondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }

        // 最近搜索历史记录（点击秒搜）
        if (localHistory.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("最近搜索:", color = CineDeckColors.TextMuted, fontSize = 11.sp)
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    items(localHistory) { hist ->
                        Box(
                            modifier = Modifier
                                .height(26.dp)
                                .tvFocusClickable(shape = CircleShape) { onSubmitSearch(hist) }
                                .liquidGlassPill(false)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(hist, color = CineDeckColors.TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .height(26.dp)
                        .tvFocusClickable(shape = CircleShape) {
                            localHistory = emptyList()
                            onClearHistory()
                        }
                        .liquidGlassPill(false)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("清空历史", color = CineDeckColors.TextMuted, fontSize = 10.sp)
                }
            }
        }

        // 搜索结果海报网格
        LazyVerticalGrid(
            columns = GridCells.Adaptive(146.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(results) { item ->
                val cardShape = RoundedCornerShape(18.dp)
                Box(
                    modifier = Modifier
                        .height(215.dp)
                        .tvFocusClickable(shape = cardShape, focusScale = 1.05f, borderWidth = 2.8.dp) { onOpenDetail(item) }
                        .clip(cardShape)
                        .background(Brush.linearGradient(listOf(Color(item.accentHex), Color(0xFF141824))))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), cardShape)
                ) {
                    CinePosterImage(
                        url = item.posterUrl,
                        contentDescription = item.title,
                        modifier = Modifier.fillMaxSize()
                    )
                    // 右上角来源站点标签
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .liquidGlassPill(false)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(item.siteName, color = CineDeckColors.TextPrimary, fontSize = 10.sp)
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD0A0C12))))
                            .padding(10.dp)
                    ) {
                        Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.year} · ${item.quality}", color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                    }
                }
            }
        }
    }
}

private fun cleanHtmlText(raw: String): String {
    return raw
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#39;", "'")
        .replace(Regex("\\s+"), " ")
        .trim()
}

@Composable
private fun TvDetailContent(
    repo: CineDeckRepository,
    movie: UiMovie,
    isFavorite: Boolean,
    selectedEp: Int,
    onSelectEp: (Int) -> Unit,
    onToggleFavorite: () -> Unit,
    onPlay: (Int, List<com.cinedeck.app.bridge.UiPlayLine>) -> Unit,
    onBack: () -> Unit
) {
    var detailDesc by remember(movie.id) { mutableStateOf(cleanHtmlText(movie.description)) }
    var lines by remember(movie.id) { mutableStateOf(movie.preloadedLines) }
    var activeLineIdx by remember(movie.id) { mutableIntStateOf(0) }
    var isLoading by remember(movie.id) { mutableStateOf(movie.preloadedLines.isEmpty()) }
    var isDiscoveringLines by remember(movie.id) { mutableStateOf(true) }

    fun orderedLinesForPlay(): List<com.cinedeck.app.bridge.UiPlayLine> {
        if (lines.isEmpty()) return emptyList()
        val chosen = lines.getOrNull(activeLineIdx) ?: return lines
        return listOf(chosen) + lines.filterIndexed { idx, _ -> idx != activeLineIdx }
    }

    LaunchedEffect(movie.id) {
        val baseLines = if (movie.preloadedLines.isNotEmpty()) {
            val firstEpIndex = movie.preloadedLines.firstOrNull()?.episodes?.firstOrNull()?.index ?: 1
            onSelectEp(firstEpIndex)
            isLoading = false
            movie.preloadedLines
        } else {
            isLoading = true
            val detail = repo.loadMovieDetail(movie)
            detailDesc = cleanHtmlText(detail.description)
            lines = detail.lines
            activeLineIdx = 0
            val firstEpIndex = detail.lines.firstOrNull()?.episodes?.firstOrNull()?.index ?: 1
            onSelectEp(firstEpIndex)
            isLoading = false
            detail.lines
        }

        // 后台静默聚合全网 15 站同名直链线路，让详情页也能直接切换全网完整线路
        isDiscoveringLines = true
        val merged = runCatching { repo.loadCrossSiteLines(movie, baseLines) }.getOrNull()
        if (!merged.isNullOrEmpty()) {
            lines = merged
        }
        isDiscoveringLines = false
    }

    val currentEpisodes = lines.getOrNull(activeLineIdx)?.episodes ?: emptyList()

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .liquidGlassSurface(RoundedCornerShape(26.dp))
                .padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(120.dp)
                    .height(172.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Brush.linearGradient(listOf(Color(movie.accentHex), Color(0xFF141824))))
            ) {
                CinePosterImage(
                    url = movie.posterUrl,
                    contentDescription = movie.title,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(movie.title, color = CineDeckColors.TextPrimary, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    detailDesc.ifBlank { "${movie.year} · ${movie.category} · ${movie.quality}" },
                    color = CineDeckColors.TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .tvFocusClickable(shape = CircleShape) { onPlay(selectedEp, orderedLinesForPlay()) }
                            .liquidGlassPill(selected = true)
                            .padding(horizontal = 22.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val epLabel = currentEpisodes.find { it.index == selectedEp }?.title
                            ?: "第 ${selectedEp.toString().padStart(2, '0')} 集"
                        Text("播放 $epLabel", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .tvFocusClickable(shape = CircleShape) { onToggleFavorite() }
                            .liquidGlassPill(selected = isFavorite)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (isFavorite) "已收藏" else "加入收藏",
                            color = if (isFavorite) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (isFavorite) FontWeight.Medium else FontWeight.Normal
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .tvFocusClickable(shape = CircleShape) { onBack() }
                            .liquidGlassPill(false)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("返回", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    }
                }
            }
        }

        // 全网线路与真实选集区
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .liquidGlassSurface(RoundedCornerShape(24.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isDiscoveringLines) {
                        "全网线路（${lines.size} 条 · 正在聚合其他站点...）"
                    } else {
                        "全网线路（共 ${lines.size} 条 · 左右滚动切换）"
                    },
                    color = CineDeckColors.TextSecondary,
                    fontSize = 12.sp
                )
                Text(
                    if (isLoading) "正在拉取真实选集..." else "共 ${currentEpisodes.size} 集 · 点击直接播放",
                    color = CineDeckColors.TextMuted,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            if (lines.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    itemsIndexed(lines) { idx, line ->
                        val active = idx == activeLineIdx
                        Box(
                            modifier = Modifier
                                .height(32.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    activeLineIdx = idx
                                    val firstEp = line.episodes.firstOrNull()?.index ?: 1
                                    if (line.episodes.none { it.index == selectedEp }) {
                                        onSelectEp(firstEp)
                                    }
                                }
                                .liquidGlassPill(selected = active)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = line.name,
                                color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            LazyVerticalGrid(
                columns = GridCells.Adaptive(112.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(currentEpisodes) { ep ->
                    val isSelected = ep.index == selectedEp
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                onSelectEp(ep.index)
                                onPlay(ep.index, orderedLinesForPlay())
                            }
                            .liquidGlassPill(selected = isSelected)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = ep.title,
                            color = if (isSelected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TvHistoryContent(
    historyMovies: List<UiMovie>,
    favoriteMovies: List<UiMovie>,
    onPlay: (UiMovie) -> Unit,
    onOpenDetail: (UiMovie) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
        // 继续观看
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("继续观看（${historyMovies.size}）", color = CineDeckColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (historyMovies.isEmpty()) {
                Text("暂无观看记录，播放任意影片后会自动保存续播进度", color = CineDeckColors.TextMuted, fontSize = 12.sp)
            } else {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    items(historyMovies) { m ->
                        val cardShape = RoundedCornerShape(20.dp)
                        Column(
                            modifier = Modifier
                                .width(220.dp)
                                .tvFocusClickable(shape = cardShape, focusScale = 1.04f, borderWidth = 2.6.dp) { onPlay(m) }
                                .liquidGlassSurface(cardShape)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(104.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Brush.linearGradient(listOf(Color(m.accentHex), Color(0xFF141824))))
                            ) {
                                CinePosterImage(url = m.posterUrl, contentDescription = m.title, modifier = Modifier.fillMaxSize())
                            }
                            Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(m.lastTimeText.ifBlank { "续播" }, color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }

        // 我的收藏
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            Text("我的收藏（${favoriteMovies.size}）", color = CineDeckColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (favoriteMovies.isEmpty()) {
                Text("暂无收藏，在影片详情页点击「加入收藏」即可保存到这里", color = CineDeckColors.TextMuted, fontSize = 12.sp)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(140.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                ) {
                    items(favoriteMovies) { item ->
                        val cardShape = RoundedCornerShape(18.dp)
                        Box(
                            modifier = Modifier
                                .height(205.dp)
                                .tvFocusClickable(shape = cardShape, focusScale = 1.05f, borderWidth = 2.8.dp) { onOpenDetail(item) }
                                .clip(cardShape)
                                .background(Brush.linearGradient(listOf(Color(item.accentHex), Color(0xFF141824))))
                                .border(1.dp, Color.White.copy(alpha = 0.16f), cardShape)
                        ) {
                            CinePosterImage(url = item.posterUrl, contentDescription = item.title, modifier = Modifier.fillMaxSize())
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD0A0C12))))
                                    .padding(10.dp)
                            ) {
                                Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${item.year} · ${item.siteName}", color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvLiveContent(
    channels: List<IptvChannel>,
    selectedPresetId: String,
    hasCustomUrl: Boolean,
    isSwitchingSource: Boolean,
    onSelectPreset: (String) -> Unit,
    onPlayChannel: (List<IptvChannel>, Int) -> Unit
) {
    val context = LocalContext.current
    var favNames by remember { mutableStateOf(IptvRepository.getFavoriteChannelNames(context)) }
    var filterQuery by remember { mutableStateOf("") }
    val epgMap = remember { mutableStateMapOf<String, String>() }

    val groups = remember(channels, favNames) {
        buildList {
            if (favNames.isNotEmpty()) add("常用收藏")
            add("全部")
            addAll(channels.map { it.group }.distinct())
        }
    }
    var selectedGroup by remember(groups) { mutableStateOf(groups.firstOrNull() ?: "全部") }
    val visibleChannels = remember(channels, selectedGroup, favNames, filterQuery) {
        val base = when (selectedGroup) {
            "常用收藏" -> channels.filter { it.name in favNames }
            "全部" -> channels
            else -> channels.filter { it.group == selectedGroup }
        }
        val q = filterQuery.trim()
        if (q.isEmpty()) base else base.filter { it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true) }
    }

    // 后台并发拉取当前可见频道的 EPG 电子节目单
    LaunchedEffect(visibleChannels) {
        visibleChannels.take(12).forEach { ch ->
            if (!epgMap.containsKey(ch.name)) {
                val prog = IptvRepository.fetchCurrentEpgProgram(ch.name)
                if (prog.isNotEmpty()) epgMap[ch.name] = prog
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        // 直播源一键切换栏（内置 IPv4 极速源 + 虎牙/斗鱼 24H 电影轮播 + 游魂综合 + 自定义）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (isSwitchingSource) "切换中..." else "直播源",
                color = Color(0xFF7DD3FC),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(IptvRepository.builtInPresets) { preset ->
                    val active = preset.id == selectedPresetId
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .tvFocusClickable(shape = CircleShape) { onSelectPreset(preset.id) }
                            .liquidGlassPill(selected = active)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            preset.label,
                            color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
                if (hasCustomUrl) {
                    item {
                        val active = selectedPresetId == "custom"
                        Box(
                            modifier = Modifier
                                .height(30.dp)
                                .tvFocusClickable(shape = CircleShape) { onSelectPreset("custom") }
                                .liquidGlassPill(selected = active)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "自定义直播源",
                                color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
            Text(
                "${channels.size} 个频道",
                color = CineDeckColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(groups) { g ->
                    val active = g == selectedGroup
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) { selectedGroup = g }
                            .liquidGlassPill(selected = active)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (g == "常用收藏") "★ $g" else g,
                            color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal
                        )
                    }
                }
            }
            OutlinedTextField(
                value = filterQuery,
                onValueChange = { filterQuery = it },
                placeholder = { Text("搜索频道...", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                singleLine = true,
                shape = CircleShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = CineDeckColors.TextPrimary,
                    unfocusedTextColor = CineDeckColors.TextPrimary,
                    focusedBorderColor = Color.White.copy(alpha = 0.7f),
                    unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
                    cursorColor = CineDeckColors.TextPrimary
                ),
                modifier = Modifier.width(200.dp)
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(230.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            itemsIndexed(visibleChannels) { idx, ch ->
                val shape = RoundedCornerShape(20.dp)
                val isFav = ch.name in favNames
                val epgNow = epgMap[ch.name].orEmpty()
                Column(
                    modifier = Modifier
                        .height(106.dp)
                        .tvFocusClickable(shape = shape, focusScale = 1.04f, borderWidth = 2.6.dp) {
                            onPlayChannel(visibleChannels, idx)
                        }
                        .liquidGlassSurface(shape)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                            Text(ch.group, color = Color(0xFF7DD3FC), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                        Box(
                            modifier = Modifier
                                .tvFocusClickable(shape = CircleShape) {
                                    favNames = IptvRepository.toggleFavoriteChannel(context, ch.name)
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                if (isFav) "★ 已收藏" else "☆ 收藏",
                                color = if (isFav) Color(0xFFFBBF24) else CineDeckColors.TextMuted,
                                fontSize = 10.sp
                            )
                        }
                    }
                    Text(
                        ch.name,
                        color = CineDeckColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        epgNow.ifBlank { "LIVE · 播放清屏后上下键换台" },
                        color = if (epgNow.isNotEmpty()) Color(0xFF7DD3FC) else CineDeckColors.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun TvSettingsContent(
    repo: CineDeckRepository,
    deviceProfile: DeviceAdaptationProfile?,
    glassOpacity: Int,
    onGlassOpacityChange: (Int) -> Unit,
    hwDecode: Boolean,
    skipIntroSec: Int,
    adFilterEnabled: Boolean,
    useExoPlayer: Boolean,
    onToggleHwDecode: () -> Unit,
    onToggleAdFilter: () -> Unit,
    onTogglePlayerCore: () -> Unit,
    onCycleSkipIntro: () -> Unit,
    onSaveIptvUrl: (String) -> Unit,
    onUpdateFound: (ReleaseUpdateInfo) -> Unit,
    onExpandQr: (String) -> Unit,
    onRefreshFeed: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val lanUrl = remember { repo.getLocalLanUrl() }
    val lanRemoteUrl = remember { repo.getLanRemoteUrl() }
    var urlInput by remember { mutableStateOf(repo.subscriptionUrl) }
    var iptvInput by remember { mutableStateOf(repo.iptvM3uUrl) }
    var updateUrlInput by remember { mutableStateOf(repo.updateFeedUrl) }
    var updateStatus by remember { mutableStateOf("当前版本 v${BuildConfig.VERSION_NAME} · 支持填 GitHub 仓库或 version.json") }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("● 推源 $lanUrl  |  手机搜片遥控 $lanRemoteUrl") }
    var cacheStatus by remember { mutableStateOf("") }
    var isSyncing by remember { mutableStateOf(false) }
    var sites by remember { mutableStateOf(repo.getConfiguredSites()) }
    var activeSiteKey by remember { mutableStateOf(repo.activeSiteKey ?: sites.firstOrNull()?.key) }

    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
        // 左侧：订阅配置 + 切换主力片源站
        Column(
            modifier = Modifier
                .weight(0.48f)
                .liquidGlassSurface(RoundedCornerShape(26.dp))
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("TVBox 订阅与片源切换", color = CineDeckColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text("支持直接输入链接，或手机打开 $lanUrl 推送。", color = CineDeckColors.TextSecondary, fontSize = 12.sp)

            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                placeholder = { Text("输入或粘贴 https://...json", color = CineDeckColors.TextMuted, fontSize = 12.sp) },
                singleLine = true,
                shape = CircleShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = CineDeckColors.TextPrimary,
                    unfocusedTextColor = CineDeckColors.TextPrimary,
                    focusedBorderColor = Color.White.copy(alpha = 0.7f),
                    unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
                    cursorColor = CineDeckColors.TextPrimary
                ),
                modifier = Modifier.fillMaxWidth()
            )

            Text(statusText, color = CineDeckColors.StatusHealthy, fontSize = 11.sp, fontFamily = FontFamily.Monospace)

            Box(
                modifier = Modifier
                    .height(36.dp)
                    .tvFocusClickable(shape = CircleShape, enabled = !isSyncing) {
                        scope.launch {
                            isSyncing = true
                            statusText = "正在拉取并测速 TVBox 订阅..."
                            val res = if (urlInput.isNotBlank()) repo.syncSubscription(urlInput) else repo.refreshFromLatestSavedUrl()
                            isSyncing = false
                            statusText = res.fold(
                                onSuccess = { count ->
                                    sites = repo.getConfiguredSites()
                                    onRefreshFeed()
                                    "已载入 $count 个可用站点，首页已刷新"
                                },
                                onFailure = { err -> err.message ?: "拉取失败" }
                            )
                        }
                    }
                    .liquidGlassPill(selected = true)
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(if (isSyncing) "测速中..." else "保存并刷新片源", color = CineDeckColors.DeepNight, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }

            // 切换主力站点列表 + 一键全站测速体检
            var isBenchmarking by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (sites.size > 4) "切换主力片源站（共 ${sites.size} 个 · 左右滑动）" else "切换主力片源站（共 ${sites.size} 个）",
                    color = CineDeckColors.TextSecondary,
                    fontSize = 12.sp
                )
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .tvFocusClickable(shape = CircleShape, enabled = !isBenchmarking) {
                            scope.launch {
                                isBenchmarking = true
                                statusText = "正在并发测速全部 ${sites.size} 个片源站..."
                                val tested = repo.benchmarkAllSites()
                                if (tested.isNotEmpty()) {
                                    sites = tested
                                    val okCount = tested.count { it.healthy }
                                    val fastest = tested.firstOrNull { it.healthy }
                                    statusText = "测速完成：$okCount/${tested.size} 可用 · 最快 ${fastest?.name ?: "-"} (${fastest?.pingMs ?: 0}ms)"
                                }
                                isBenchmarking = false
                            }
                        }
                        .liquidGlassPill(false)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (isBenchmarking) "测速中..." else "⚡ 一键全站测速", color = Color(0xFF7DD3FC), fontSize = 11.sp)
                }
            }
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            ) {
                items(sites) { site ->
                    val selected = site.key == activeSiteKey
                    val pingLabel = when {
                        !site.healthy -> "超时"
                        site.pingMs != null -> "${site.pingMs}ms"
                        else -> ""
                    }
                    val dotColor = when {
                        !site.healthy -> CineDeckColors.StatusError
                        (site.pingMs ?: 0) > 800 -> Color(0xFFFBBF24)
                        else -> CineDeckColors.StatusHealthy
                    }
                    Row(
                        modifier = Modifier
                            .height(32.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                activeSiteKey = site.key
                                repo.selectActiveSite(site.key)
                                statusText = "已切换主力站：${site.name}"
                                onRefreshFeed()
                            }
                            .liquidGlassPill(selected = selected)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                        Text(
                            if (pingLabel.isNotEmpty()) "${site.name} · $pingLabel" else site.name,
                            color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // 手机扫码无线遥控 & 搜片二维码卡片（同一 Wi-Fi 下手机一扫秒连，按 OK 放大）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .tvFocusClickable(shape = RoundedCornerShape(18.dp), focusScale = 1.03f) { onExpandQr(lanRemoteUrl) }
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.05f))
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                QrCodeImage(content = lanRemoteUrl, size = 86.dp)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("手机扫码无线遥控 & 搜片（按 OK 放大）", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("微信或相机扫码，手机打字搜片、切页面、控播放", color = CineDeckColors.TextSecondary, fontSize = 11.sp)
                    Text(lanRemoteUrl, color = Color(0xFF7DD3FC), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        // 右侧：外观、MPV 引擎与缓存管理
        Column(
            modifier = Modifier
                .weight(0.52f)
                .liquidGlassSurface(RoundedCornerShape(26.dp))
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("外观、播放内核与云端更新", color = CineDeckColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)

            deviceProfile?.let { prof ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF38BDF8).copy(alpha = 0.12f))
                        .border(1.dp, Color(0xFF7DD3FC).copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                    Text(
                        "已智能适配：${prof.summaryText}",
                        color = Color(0xFFBAE6FD),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("液态玻璃通透度", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    Text("${glassOpacity}%", color = CineDeckColors.TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                }
                Slider(
                    value = glassOpacity.toFloat(),
                    onValueChange = { onGlassOpacityChange(it.toInt()) },
                    valueRange = 18f..82f
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("播放器内核（双核全能）", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    Text("ExoPlayer 原色极速（推荐） · IJK 专治奇葩直播/老格式", color = CineDeckColors.TextMuted, fontSize = 11.sp)
                }
                Box(
                    modifier = Modifier.height(34.dp).tvFocusClickable(shape = CircleShape) { onTogglePlayerCore() }.liquidGlassPill(selected = useExoPlayer).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (useExoPlayer) "ExoPlayer" else "IJKPlayer", color = if (useExoPlayer) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("M3U8 切片级去插播广告", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    Text("本地代理自动过滤采集源夹带的贴片广告", color = CineDeckColors.TextMuted, fontSize = 11.sp)
                }
                Box(
                    modifier = Modifier.height(34.dp).tvFocusClickable(shape = CircleShape) { onToggleAdFilter() }.liquidGlassPill(selected = adFilterEnabled).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (adFilterEnabled) "已开启" else "已关闭", color = if (adFilterEnabled) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp)
                }
            }

            if (!useExoPlayer) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column {
                        Text("IJK 硬件解码", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                        Text("仅在使用 IJKPlayer 时生效，关闭则走软解兜底", color = CineDeckColors.TextMuted, fontSize = 11.sp)
                    }
                    Box(
                        modifier = Modifier.height(34.dp).tvFocusClickable(shape = CircleShape) { onToggleHwDecode() }.liquidGlassPill(selected = hwDecode).padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (hwDecode) "已开启" else "已关闭", color = if (hwDecode) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp)
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = iptvInput,
                    onValueChange = { iptvInput = it },
                    placeholder = { Text("自定义 IPTV 直播源 (.m3u / .txt)", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                    singleLine = true,
                    shape = CircleShape,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = CineDeckColors.TextPrimary,
                        unfocusedTextColor = CineDeckColors.TextPrimary,
                        focusedBorderColor = Color.White.copy(alpha = 0.7f),
                        unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
                        cursorColor = CineDeckColors.TextPrimary
                    ),
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier.height(38.dp).tvFocusClickable(shape = CircleShape) {
                        onSaveIptvUrl(iptvInput)
                        statusText = if (iptvInput.isBlank()) "已恢复内置直播频道" else "已保存自定义直播源"
                    }.liquidGlassPill(selected = true).padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("保存直播源", color = CineDeckColors.DeepNight, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("跳过片头默认时长", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    Text("播放器内点击「跳过片头」快进的秒数", color = CineDeckColors.TextMuted, fontSize = 11.sp)
                }
                Box(
                    modifier = Modifier.height(34.dp).tvFocusClickable(shape = CircleShape) { onCycleSkipIntro() }.liquidGlassPill(selected = skipIntroSec > 0).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (skipIntroSec == 0) "关闭" else "${skipIntroSec} 秒",
                        color = if (skipIntroSec > 0) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column {
                    Text("清理海报与列表缓存", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    Text(cacheStatus.ifBlank { "释放本地海报磁盘缓存与内存分页缓存" }, color = CineDeckColors.TextMuted, fontSize = 11.sp)
                }
                Box(
                    modifier = Modifier.height(34.dp).tvFocusClickable(shape = CircleShape) {
                        scope.launch { cacheStatus = repo.clearAllCaches() }
                    }.liquidGlassPill(false).padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("一键清理", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                }
            }

            // GitHub / 云端 OTA 在线检查更新
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(updateStatus, color = Color(0xFF7DD3FC), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = updateUrlInput,
                        onValueChange = { updateUrlInput = it },
                        placeholder = { Text("填 GitHub 仓库 (如 user/PrismCine) 或 version.json", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                        singleLine = true,
                        shape = CircleShape,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = CineDeckColors.TextPrimary,
                            unfocusedTextColor = CineDeckColors.TextPrimary,
                            focusedBorderColor = Color.White.copy(alpha = 0.7f),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
                            cursorColor = CineDeckColors.TextPrimary
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier.height(38.dp).tvFocusClickable(shape = CircleShape, enabled = !isCheckingUpdate) {
                            repo.saveUpdateFeedUrl(updateUrlInput)
                            scope.launch {
                                isCheckingUpdate = true
                                updateStatus = "正在检查云端新版本..."
                                AppUpdater.checkForUpdate(updateUrlInput).fold(
                                    onSuccess = { info ->
                                        if (info.hasUpdate) {
                                            updateStatus = "发现新版本 v${info.versionName}！"
                                            onUpdateFound(info)
                                        } else {
                                            updateStatus = "当前 v${BuildConfig.VERSION_NAME} 已是最新版本"
                                        }
                                    },
                                    onFailure = { e ->
                                        updateStatus = e.message ?: "检查更新失败"
                                    }
                                )
                                isCheckingUpdate = false
                            }
                        }.liquidGlassPill(selected = true).padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isCheckingUpdate) "检查中..." else "检查更新", color = CineDeckColors.DeepNight, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
