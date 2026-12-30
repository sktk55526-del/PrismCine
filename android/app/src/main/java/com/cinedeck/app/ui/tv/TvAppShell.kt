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
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinedeck.app.BuildConfig
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.CloudDriveProtocol
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.CloudMountConfig
import com.cinedeck.app.bridge.DeviceAdaptationProfile
import com.cinedeck.app.bridge.IptvChannel
import com.cinedeck.app.bridge.IptvRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.NetdiskProvider
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiCategory
import com.cinedeck.app.bridge.UiEpisode
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.ui.cloud.PanAccountConfigDialog
import com.cinedeck.app.ui.cloud.TvCloudDriveContent
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.CinePosterImage
import com.cinedeck.app.ui.theme.KodakSprocketStrip
import com.cinedeck.app.ui.theme.PosterImageLoader
import com.cinedeck.app.ui.theme.QrCodeImage
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.darkroomChip
import com.cinedeck.app.ui.theme.darkroomPanel
import com.cinedeck.app.ui.theme.tvFocusClickable
import com.cinedeck.app.update.AppUpdater
import com.cinedeck.app.update.ReleaseUpdateInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class TvTab(val label: String) {
    Home("首页"),
    Library("片库"),
    Live("直播"),
    Cloud("网盘"),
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
    var lastOpenedMovieKey by mutableStateOf<String?>(null)
    var pendingRestoreFocus by mutableStateOf(false)
    val libraryGridState = androidx.compose.foundation.lazy.grid.LazyGridState()
    val homePosterRowState = androidx.compose.foundation.lazy.LazyListState()
    val searchGridState = androidx.compose.foundation.lazy.grid.LazyGridState()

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
        lastOpenedMovieKey = "${movie.siteKey}_${movie.id}"
        pendingRestoreFocus = false
        navigateTo(TvTab.Detail)
    }

    /** 返回上一页；如果已在首页则返回 false */
    fun popBack(): Boolean {
        val leavingDetail = (activeTab == TvTab.Detail)
        if (backStack.isNotEmpty()) {
            activeTab = backStack.removeAt(backStack.lastIndex)
            if (leavingDetail) pendingRestoreFocus = true
            return true
        }
        if (activeTab != TvTab.Home) {
            activeTab = TvTab.Home
            if (leavingDetail) pendingRestoreFocus = true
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
    isPlayerOpen: Boolean = false,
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
    var selectedYear by remember { mutableStateOf("全部年份") }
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
                is RemoteCommand.PushCloudMount -> {
                    CloudDriveRepository.upsertMount(
                        context,
                        CloudMountConfig(
                            id = "",
                            name = cmd.name,
                            baseUrl = cmd.baseUrl,
                            protocol = CloudDriveProtocol.fromId(cmd.protocolId),
                            username = cmd.username,
                            password = cmd.password,
                            rootPath = cmd.rootPath,
                            dirPassword = cmd.dirPassword
                        )
                    )
                    navState.navigateTo(TvTab.Cloud)
                }
                is RemoteCommand.PushNetdiskCookie -> {
                    NetdiskPanRepository.saveCookie(
                        context,
                        NetdiskProvider.fromId(cmd.providerId),
                        cmd.cookie
                    )
                    navState.navigateTo(TvTab.Cloud)
                }
                else -> Unit
            }
        }
    }

    // 遥控器返回键逐层回退：先关放大二维码弹窗 -> 详情 -> 上一页 -> 首页 -> 再按一次退出到桌面
    BackHandler(enabled = !isPlayerOpen) {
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
        selectedYear = "全部年份"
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
        // 后台静默同步 GitHub 每日自动维护的最新片源（免重装自动热更），同步完立刻刷新站点与分类
        repo.syncCloudDailySources(force = false).onSuccess {
            configuredSites = repo.getConfiguredSites()
            activeSiteKey = repo.activeSiteKey ?: configuredSites.firstOrNull()?.key
            if (categories.size <= 1) {
                categories = repo.loadCategories()
            }
        }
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

    LaunchedEffect(activeTab, isPlayerOpen) {
        if (!isPlayerOpen) {
            if (activeTab == TvTab.Home || activeTab == TvTab.History) {
                delay(250)
                historyMovies = repo.loadWatchHistory()
                favoriteMovies = repo.loadFavorites()
            }
            if (activeTab == TvTab.Library || activeTab == TvTab.History) {
                configuredSites = repo.getConfiguredSites()
                activeSiteKey = repo.activeSiteKey ?: configuredSites.firstOrNull()?.key
                if (activeTab == TvTab.Library && categories.size <= 1) {
                    categories = repo.loadCategories()
                }
            }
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
                        ambientColor.copy(alpha = 0.28f),
                        Color(0xFF1D1713),
                        CineDeckColors.DeepNight
                    )
                )
            )
    ) {
        // 顶部柯达 35mm 暗房通栏导航栏（带 1dp 胶片分割线 + 底部琥珀发光下划线页签 + 实时时钟）
        val clockText by produceState(initialValue = "") {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            while (true) {
                value = fmt.format(java.util.Date())
                delay(30_000L)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xF014110F))
        ) {
            KodakSprocketStrip()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左侧品牌徽章 + 片库快捷换源方标（位于品牌与主导航之间的空位）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val badgeShape = RoundedCornerShape(6.dp)
                    Row(
                        modifier = Modifier
                            .height(38.dp)
                            .tvFocusClickable(shape = badgeShape) { navState.navigateTo(TvTab.Home) }
                            .clip(badgeShape)
                            .background(CineDeckColors.FilmSurface)
                            .border(1.dp, CineDeckColors.HairlineBorder, badgeShape)
                            .padding(horizontal = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(com.cinedeck.app.R.drawable.ic_prism_mark),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Text("PrismCine", color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }

                    if (activeTab == TvTab.Library) {
                        val activeSiteName = remember(configuredSites, activeSiteKey) {
                            configuredSites.find { it.key == activeSiteKey }?.name
                                ?: configuredSites.firstOrNull()?.name
                                ?: "换源"
                        }
                        Row(
                            modifier = Modifier
                                .height(38.dp)
                                .tvFocusClickable(shape = badgeShape) { showQuickSitePicker = true }
                                .clip(badgeShape)
                                .background(CineDeckColors.AccentAmber.copy(alpha = 0.14f))
                                .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.55f), badgeShape)
                                .padding(horizontal = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "⇄ $activeSiteName",
                                color = CineDeckColors.AccentGold,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // 中间极简下划线导航页签（告别圆胶囊，选中态底部亮起 2.5dp 钨丝琥珀发光条）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val tabShape = RoundedCornerShape(6.dp)
                    listOf(TvTab.Home, TvTab.Library, TvTab.Live, TvTab.Cloud, TvTab.Search, TvTab.History, TvTab.Settings).forEach { tab ->
                        val isSelected = activeTab == tab || (activeTab == TvTab.Detail && tab == TvTab.Home)
                        Box(
                            modifier = Modifier
                                .height(38.dp)
                                .tvFocusClickable(shape = tabShape, focusScale = 1.04f) { navState.navigateTo(tab) }
                                .clip(tabShape)
                                .background(
                                    if (isSelected) CineDeckColors.AccentAmber.copy(alpha = 0.14f)
                                    else Color.Transparent
                                )
                                .padding(horizontal = 15.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tab.label,
                                color = if (isSelected) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 13.5.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            if (isSelected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(26.dp)
                                        .height(2.5.dp)
                                        .background(CineDeckColors.AccentAmber)
                                )
                            }
                        }
                    }
                }

                // 右侧暗房等宽状态读数（延迟 + 实时时钟）
                val hudShape = RoundedCornerShape(6.dp)
                Row(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(hudShape)
                        .background(CineDeckColors.FilmSurface)
                        .border(1.dp, CineDeckColors.HairlineBorder, hudShape)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (activeTab == TvTab.Live) CineDeckColors.DarkroomRuby else CineDeckColors.StatusHealthy)
                    )
                    Text(
                        text = "${heroMovie?.pingMs ?: 32}ms · $clockText",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(CineDeckColors.HairlineBorder)
            )
        }

        // 主内容区
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 74.dp, start = 32.dp, end = 32.dp, bottom = 18.dp)
        ) {
            when (activeTab) {
                TvTab.Home -> TvHomeContent(
                    movies = movies,
                    historyMovies = historyMovies,
                    activeBoard = homeBoard,
                    onSelectBoard = { switchHomeBoard(it) },
                    focusedIndex = navState.focusedIndex,
                    onFocusChange = { navState.focusedIndex = it },
                    posterRowState = navState.homePosterRowState,
                    pendingRestoreFocus = navState.pendingRestoreFocus,
                    onRestoreFocusConsumed = { navState.pendingRestoreFocus = false },
                    onOpenDetail = { movie -> navState.openDetail(movie) },
                    onPlay = { onPlayMovie(it, 1) },
                    onResumeHistory = { m -> onPlayMovie(m, m.episodeCount.coerceAtLeast(1)) }
                )

                TvTab.Live -> TvLiveContent(
                    isPlayerOpen = isPlayerOpen,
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
                        val (liveMovie, targetEpIdx) = IptvRepository.buildLiveMovieWithBackupLines(groupChannels, idx)
                        onPlayMovie(liveMovie, targetEpIdx)
                    }
                )

                TvTab.Cloud -> TvCloudDriveContent(
                    isPlayerOpen = isPlayerOpen,
                    lanRemoteUrl = repo.getLanRemoteUrl(),
                    onPlayMovie = onPlayMovie
                )

                TvTab.Library -> TvLibraryContent(
                    isPlayerOpen = isPlayerOpen,
                    gridState = navState.libraryGridState,
                    lastOpenedMovieKey = navState.lastOpenedMovieKey,
                    pendingRestoreFocus = navState.pendingRestoreFocus,
                    onRestoreFocusConsumed = { navState.pendingRestoreFocus = false },
                    categories = categories,
                    selectedGroup = selectedGroup,
                    selectedSubCategory = selectedSubCategory,
                    selectedYear = selectedYear,
                    onSelectYear = { selectedYear = it },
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
                            val reqGroup = selectedGroup
                            val reqSubId = selectedSubCategory?.id
                            val reqSite = activeSiteKey
                            libraryLoadJob = scope.launch {
                                isLoadingMore = true
                                val next = libraryPage + 1
                                val more = when {
                                    reqSubId != null -> repo.loadCategoryPage(reqSubId, next)
                                    reqGroup == "全部" -> repo.loadCategoryPage(null, next).filter { groupForCategoryName(it.category) != "体育" }
                                    else -> repo.loadMultiCategoryPage(activeGroupSubIds, next)
                                }
                                // 防止切换分类或切源后旧的分页请求回写污染当前列表
                                if (reqGroup == selectedGroup && reqSubId == selectedSubCategory?.id && reqSite == activeSiteKey) {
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
                                }
                                isLoadingMore = false
                            }
                        }
                    },
                    onOpenDetail = { movie -> navState.openDetail(movie) },
                    onBackToHome = { navState.navigateTo(TvTab.Home) }
                )

                TvTab.Search -> TvSearchContent(
                    isPlayerOpen = isPlayerOpen,
                    resultsGridState = navState.searchGridState,
                    lastOpenedMovieKey = navState.lastOpenedMovieKey,
                    pendingRestoreFocus = navState.pendingRestoreFocus,
                    onRestoreFocusConsumed = { navState.pendingRestoreFocus = false },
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
                        val histEp = historyMovies.firstOrNull { (it.id == m.id && it.siteKey == m.siteKey) || it.title == m.title }?.episodeCount
                        TvDetailContent(
                            repo = repo,
                            movie = m,
                            isPlayerOpen = isPlayerOpen,
                            isFavorite = isFav,
                            historyEpisodeIndex = histEp,
                            selectedEp = navState.selectedEpisode,
                            lanRemoteUrl = repo.getLanRemoteUrl(),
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
                    hwDecode = hwDecode,
                    skipIntroSec = skipIntroSec,
                    adFilterEnabled = adFilterEnabled,
                    useExoPlayer = useExoPlayer,
                    onToggleHwDecode = {
                        hwDecode = !hwDecode
                        repo.savePreferences(hwDecode, skipIntroSec)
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
                        repo.savePreferences(hwDecode, next)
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

        // 片库顶部快捷换源弹窗（打开默认聚焦第一个片源站）
        if (showQuickSitePicker) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { showQuickSitePicker = false }) {
                val firstSiteFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) {
                    delay(60)
                    runCatching { firstSiteFocus.requestFocus() }
                }
                Column(
                    modifier = Modifier
                        .width(560.dp)
                        .heightIn(max = 420.dp)
                        .darkroomPanel(elevated = true)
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
                                .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { showQuickSitePicker = false }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("关闭", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(6.dp),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        itemsIndexed(configuredSites) { sIdx, site ->
                            val selected = site.key == activeSiteKey
                            Row(
                                modifier = Modifier
                                    .height(38.dp)
                                    .then(if (sIdx == 0) Modifier.focusRequester(firstSiteFocus) else Modifier)
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.04f) {
                                        showQuickSitePicker = false
                                        activeSiteKey = site.key
                                        repo.selectActiveSite(site.key)
                                        libraryLoadJob?.cancel()
                                        reloadAllData()
                                    }
                                    .darkroomButton(selected = selected)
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
                    .background(Color(0xEB1A1512))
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
                        .darkroomPanel(elevated = true)
                        .padding(26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("手机扫码无线遥控 & 搜片", color = CineDeckColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    QrCodeImage(content = qrUrl, size = 240.dp)
                    Text(qrUrl, color = Color(0xFFFFD166), fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    Text("同一 Wi-Fi 下微信或相机扫码，手机打字发给电视搜索", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { expandedQrUrl = null }
                            .darkroomButton(selected = true),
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
                        .darkroomPanel(elevated = true)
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
                        color = Color(0xFFFFD166),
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
                                color = Color(0xFFFFD166),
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
                                .tvFocusClickable(shape = RoundedCornerShape(6.dp), enabled = updateDownloadProgress !in 0..99) {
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
                                .darkroomButton(selected = true),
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
                                .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                    availableUpdate = null
                                    updateDownloadProgress = -1
                                    updateDialogError = null
                                }
                                .darkroomButton(false),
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

@kotlin.OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TvHomeContent(
    movies: List<UiMovie>,
    historyMovies: List<UiMovie>,
    activeBoard: String,
    onSelectBoard: (String) -> Unit,
    focusedIndex: Int,
    onFocusChange: (Int) -> Unit,
    posterRowState: androidx.compose.foundation.lazy.LazyListState,
    pendingRestoreFocus: Boolean,
    onRestoreFocusConsumed: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onPlay: (UiMovie) -> Unit,
    onResumeHistory: (UiMovie) -> Unit
) {
    val boards = remember { listOf("豆瓣热门", "豆瓣热剧", "豆瓣动漫", "豆瓣综艺", "站内最新") }
    val hero = movies.getOrNull(focusedIndex) ?: return
    val recentContinue = remember(historyMovies) { historyMovies.take(6) }
    val heroPlayFocus = remember { FocusRequester() }
    val restorePosterFocus = remember { FocusRequester() }
    LaunchedEffect(pendingRestoreFocus) {
        if (pendingRestoreFocus) {
            val safeIdx = focusedIndex.coerceIn(0, (movies.size - 1).coerceAtLeast(0))
            runCatching { posterRowState.scrollToItem(safeIdx) }
            delay(80)
            runCatching { restorePosterFocus.requestFocus() }
            onRestoreFocusConsumed()
        }
    }
    val compactHero = recentContinue.isNotEmpty()
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(if (compactHero) 7.dp else 10.dp)
    ) {
        // 首页顶部「继续观看」横条（有观影记录时显示，按一下直达上次播放秒数）
        if (recentContinue.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "CONTINUE · 继续观看",
                    color = CineDeckColors.AccentGold,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold
                )
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 5.dp)
                ) {
                    itemsIndexed(recentContinue, key = { _, it -> "cw_${it.siteKey}_${it.id}" }) { cwIdx, item ->
                        val cwShape = RoundedCornerShape(6.dp)
                        val pct = item.progressPercent.coerceIn(0, 100)
                        Box(
                            modifier = Modifier
                                .width(204.dp)
                                .height(40.dp)
                                .focusProperties {
                                    down = heroPlayFocus
                                    if (cwIdx == 0) left = FocusRequester.Cancel
                                    if (cwIdx == recentContinue.lastIndex) right = FocusRequester.Cancel
                                }
                                .tvFocusClickable(shape = cwShape, focusScale = 1.03f, borderWidth = 1.5.dp) {
                                    onResumeHistory(item)
                                }
                                .clip(cwShape)
                                .background(CineDeckColors.FilmSurface)
                                .border(1.dp, CineDeckColors.HairlineBorder, cwShape)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 7.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(26.dp)
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(Color(item.accentHex))
                                ) {
                                    CinePosterImage(url = item.posterUrl, contentDescription = item.title, modifier = Modifier.fillMaxSize())
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = item.title,
                                        color = CineDeckColors.TextPrimary,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val epNote = if (item.episodeCount > 1) "第${item.episodeCount}集 · " else ""
                                    val timeNote = item.lastTimeText.substringBefore("/").trim().ifBlank { "${pct}%" }
                                    Text(
                                        text = "▶ ${epNote}$timeNote",
                                        color = CineDeckColors.AccentGold,
                                        fontSize = 9.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (pct > 0) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .height(2.dp)
                                        .background(Color(0x44FFFFFF))
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(pct / 100f)
                                            .fillMaxHeight()
                                            .background(CineDeckColors.AccentAmber)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        // 全幅无边框电影剧照 Hero（右侧电影剧照自然羽化融进暖炭暗房画布，完全无盒感）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            // 右半屏全幅电影剧照 + 左侧/底部柔和羽化暗角
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxWidth(0.64f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(8.dp))
            ) {
                CinePosterImage(
                    url = hero.posterUrl,
                    contentDescription = hero.title,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0.0f to CineDeckColors.DeepNight,
                                0.34f to CineDeckColors.DeepNight.copy(alpha = 0.78f),
                                0.72f to Color(0x2214110F),
                                1.0f to Color(0x8814110F)
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x4414110F),
                                0.55f to Color.Transparent,
                                1.0f to CineDeckColors.DeepNight
                            )
                        )
                )
            }

            // 左侧暗房剧照文案与操作区
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(0.56f)
                    .padding(vertical = if (compactHero) 2.dp else 8.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactHero) 5.dp else 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.AccentAmber))
                    Text(
                        text = "FRAME ${(focusedIndex + 1).toString().padStart(2, '0')}A · ${hero.quality} · ${hero.pingMs ?: 32}ms · ${hero.year} · ${hero.category}",
                        color = CineDeckColors.AccentGold,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Text(
                    hero.title,
                    color = CineDeckColors.TextPrimary,
                    fontSize = if (compactHero) 26.sp else 34.sp,
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    cleanHtmlText(hero.description),
                    color = CineDeckColors.TextSecondary,
                    fontSize = if (compactHero) 12.sp else 13.5.sp,
                    maxLines = if (compactHero) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )

                val btnShape = RoundedCornerShape(6.dp)
                val heroBtnH = if (compactHero) 34.dp else 40.dp
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 2.dp)) {
                    Box(
                        modifier = Modifier
                            .height(heroBtnH)
                            .focusRequester(heroPlayFocus)
                            .tvFocusClickable(shape = btnShape) { onPlay(hero) }
                            .darkroomButton(selected = true)
                            .padding(horizontal = 20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("▶ 立即播放", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        modifier = Modifier
                            .height(heroBtnH)
                            .tvFocusClickable(shape = btnShape) { onOpenDetail(hero) }
                            .darkroomButton(selected = false)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("详情与选集", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                    }
                }
            }
        }

        // 榜单切换条 + 35mm 接触印相海报横排（图与底栏彻底分离）
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val chipShape = RoundedCornerShape(5.dp)
                boards.forEach { b ->
                    val selected = b == activeBoard
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .tvFocusClickable(shape = chipShape) { onSelectBoard(b) }
                            .clip(chipShape)
                            .background(
                                if (selected) CineDeckColors.AccentAmber.copy(alpha = 0.20f)
                                else CineDeckColors.FilmSurface
                            )
                            .border(
                                1.dp,
                                if (selected) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder,
                                chipShape
                            )
                            .padding(horizontal = 13.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = b,
                            color = if (selected) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                            fontSize = 11.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }
            LazyRow(
                state = posterRowState,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
            ) {
                itemsIndexed(movies) { index, item ->
                    val cardShape = RoundedCornerShape(8.dp)
                    Column(
                        modifier = Modifier
                            .width(142.dp)
                            .height(if (compactHero) 194.dp else 216.dp)
                            .then(if (index == focusedIndex) Modifier.focusRequester(restorePosterFocus) else Modifier)
                            .tvFocusClickable(
                                shape = cardShape,
                                focusScale = 1.05f,
                                borderWidth = 2.dp,
                                onFocused = { onFocusChange(index) }
                            ) {
                                onFocusChange(index)
                                onOpenDetail(item)
                            }
                            .clip(cardShape)
                            .background(CineDeckColors.FilmSurface)
                            .border(1.dp, CineDeckColors.HairlineBorder, cardShape)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .background(Brush.linearGradient(listOf(Color(item.accentHex), CineDeckColors.FilmSurface)))
                        ) {
                            CinePosterImage(
                                url = item.posterUrl,
                                contentDescription = item.title,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color(0xD214110F))
                                    .border(0.6.dp, CineDeckColors.AccentGold.copy(alpha = 0.35f), RoundedCornerShape(3.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.5.dp)
                            ) {
                                Text(
                                    text = "${(index + 1).toString().padStart(2, '0')}A",
                                    color = CineDeckColors.AccentGold,
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(CineDeckColors.HairlineBorder)
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(CineDeckColors.FilmSurface)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${item.year} · ${item.quality}", color = CineDeckColors.TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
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
    isPlayerOpen: Boolean,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    lastOpenedMovieKey: String?,
    pendingRestoreFocus: Boolean,
    onRestoreFocusConsumed: () -> Unit,
    categories: List<UiCategory>,
    selectedGroup: String,
    selectedSubCategory: UiCategory?,
    selectedYear: String,
    onSelectYear: (String) -> Unit,
    movies: List<UiMovie>,
    isLoadingMore: Boolean,
    sites: List<com.cinedeck.app.bridge.UiSiteStatus> = emptyList(),
    activeSiteKey: String? = null,
    onSwitchSite: (String) -> Unit = {},
    onSelectGroup: (String, List<String>) -> Unit,
    onSelectSubCategory: (UiCategory?) -> Unit,
    onReachBottom: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onBackToHome: () -> Unit = {}
) {
    val libraryScope = rememberCoroutineScope()
    val firstGroupFocusRequester = remember { FocusRequester() }
    val selectedGroupFocusRequester = remember { FocusRequester() }
    val restoreCardFocusRequester = remember { FocusRequester() }
    var groupSwitchTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(groupSwitchTick) {
        if (groupSwitchTick > 0) {
            delay(50)
            runCatching { selectedGroupFocusRequester.requestFocus() }
        }
    }
    LaunchedEffect(pendingRestoreFocus, movies.size) {
        if (pendingRestoreFocus && lastOpenedMovieKey != null && movies.isNotEmpty()) {
            delay(80)
            runCatching { restoreCardFocusRequester.requestFocus() }
            onRestoreFocusConsumed()
        }
    }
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

    // 仅当真正向下翻过第一排海报后才收起筛选栏，避免在第一排左右切换焦点时因微小滚动偏移引起上下抖动
    val showFilterRows by remember {
        derivedStateOf {
            gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset <= 120
        }
    }

    // 切换大类、子分类、年份或片源站时自动回到网格顶部，避免停在半空或黑屏
    LaunchedEffect(selectedGroup, selectedSubCategory?.id, activeSiteKey, selectedYear) {
        gridState.scrollToItem(0)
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

    // 方案 1 片库逐层返回逻辑：
    // 1) 往下滚过 -> 丝滑回顶 + 自动展开筛选栏 + 焦点落回「全部」分类
    // 2) 已在顶部但选了分类/年份筛选 -> 重置回「全部 + 全部年份」
    // 3) 已在顶部且是默认状态 -> 直接返回首页
    BackHandler(enabled = !isPlayerOpen) {
        when {
            gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 24 -> {
                libraryScope.launch {
                    gridState.animateScrollToItem(0)
                    delay(60)
                    runCatching { selectedGroupFocusRequester.requestFocus() }
                }
            }
            selectedYear != "全部年份" || selectedSubCategory != null || selectedGroup != "全部" -> {
                onSelectYear("全部年份")
                if (selectedSubCategory != null || selectedGroup != "全部") {
                    onSelectGroup("全部", emptyList())
                }
                libraryScope.launch {
                    delay(50)
                    runCatching { firstGroupFocusRequester.requestFocus() }
                }
            }
            else -> onBackToHome()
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
                            .then(if (group == "全部") Modifier.focusRequester(firstGroupFocusRequester) else Modifier)
                            .then(if (active) Modifier.focusRequester(selectedGroupFocusRequester) else Modifier)
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) {
                                val rawList = grouped[group].orEmpty()
                                val realSubs = rawList.filterNot { isGenericParentLabel(group, it.name) }
                                val subIds = if (group == "全部") emptyList()
                                else (realSubs.ifEmpty { rawList }).mapNotNull { it.id }
                                onSelectGroup(group, subIds)
                                groupSwitchTick++
                            }
                            .darkroomButton(selected = active)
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
                if (!showFilterRows) {
                    val activeFilterHint = buildList {
                        if (selectedYear != "全部年份") add(selectedYear)
                        selectedSubCategory?.name?.let { add(it) }
                    }.joinToString(" · ")
                    if (activeFilterHint.isNotEmpty()) {
                        Text(
                            text = activeFilterHint,
                            color = Color(0xFFFFD166),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .height(30.dp)
                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) {
                            densityIdx = (densityIdx + 1) % densityLabels.size
                        }
                        .darkroomButton(false)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(densityLabels[densityIdx], color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                }
                Text(
                    text = if (isLoadingMore) "加载中..." else "${filteredMovies.size} 部",
                    color = if (isLoadingMore) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 筛选栏改为直接嵌入 LazyVerticalGrid 顶部表头（GridItemSpan），上下滚动自然滑走，彻底消除外部高度折叠造成的画面抖动
        if (filteredMovies.isEmpty() && !isLoadingMore) {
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
                                .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectYear(yr) }
                                .darkroomButton(selected = active)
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
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectSubCategory(null) }
                                    .darkroomButton(selected = allSubActive)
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
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectSubCategory(sub) }
                                    .darkroomButton(selected = active)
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
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "当前筛选条件下暂无影片",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "按返回键或点击下方按钮，一键恢复「全部」片库",
                        color = CineDeckColors.TextSecondary,
                        fontSize = 12.sp
                    )
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) {
                                onSelectYear("全部年份")
                                onSelectGroup("全部", emptyList())
                            }
                            .darkroomButton(selected = true)
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("恢复全部片库", color = CineDeckColors.DeepNight, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            LazyVerticalGrid(
            state = gridState,
            columns = GridCells.Adaptive(cardMinWidths[densityIdx]),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
        ) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "library_filter_header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 5.dp)
                    ) {
                        items(yearOptions, key = { it }) { yr ->
                            val active = yr == selectedYear
                            Box(
                                modifier = Modifier
                                    .height(26.dp)
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectYear(yr) }
                                    .darkroomButton(selected = active)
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
                    if (selectedGroup != "全部" && visibleSubCategories.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 5.dp)
                        ) {
                            item(key = "all_sub") {
                                val allSubActive = selectedSubCategory == null
                                Box(
                                    modifier = Modifier
                                        .height(28.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectSubCategory(null) }
                                        .darkroomButton(selected = allSubActive)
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
                            items(visibleSubCategories, key = { it.id ?: it.name }) { sub ->
                                val active = sub.id == selectedSubCategory?.id
                                Box(
                                    modifier = Modifier
                                        .height(28.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.0f) { onSelectSubCategory(sub) }
                                        .darkroomButton(selected = active)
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
            itemsIndexed(
                items = filteredMovies,
                key = { idx, item -> "${item.siteKey}_${item.id}_$idx" }
            ) { idx, item ->
                val cardShape = RoundedCornerShape(8.dp)
                val isRestoreTarget = "${item.siteKey}_${item.id}" == lastOpenedMovieKey
                Column(
                    modifier = Modifier
                        .height(cardHeights[densityIdx] + 22.dp)
                        .then(if (isRestoreTarget) Modifier.focusRequester(restoreCardFocusRequester) else Modifier)
                        .tvFocusClickable(shape = cardShape, focusScale = 1.0f, borderWidth = 2.2.dp) { onOpenDetail(item) }
                        .clip(cardShape)
                        .background(CineDeckColors.FilmSurface)
                        .border(1.dp, CineDeckColors.HairlineBorder, cardShape)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .background(Brush.linearGradient(listOf(Color(item.accentHex), CineDeckColors.FilmSurface)))
                    ) {
                        CinePosterImage(
                            url = item.posterUrl,
                            contentDescription = item.title,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xD214110F))
                                .border(0.6.dp, CineDeckColors.AccentGold.copy(alpha = 0.35f), RoundedCornerShape(3.dp))
                                .padding(horizontal = 5.dp, vertical = 1.5.dp)
                        ) {
                            Text(
                                text = "${(idx + 1).toString().padStart(2, '0')}A",
                                color = CineDeckColors.AccentGold,
                                fontSize = 9.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(CineDeckColors.HairlineBorder)
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(CineDeckColors.FilmSurface)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    ) {
                        Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.year} · ${item.category}", color = CineDeckColors.TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun TvSearchContent(
    isPlayerOpen: Boolean,
    resultsGridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    lastOpenedMovieKey: String?,
    pendingRestoreFocus: Boolean,
    onRestoreFocusConsumed: () -> Unit,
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
    val keyboardTabFocus = remember { FocusRequester() }
    val restoreSearchCardFocus = remember { FocusRequester() }
    var isFocusInResults by remember { mutableStateOf(false) }
    LaunchedEffect(pendingRestoreFocus, results.size) {
        if (pendingRestoreFocus && lastOpenedMovieKey != null && results.isNotEmpty()) {
            delay(80)
            runCatching { restoreSearchCardFocus.requestFocus() }
            onRestoreFocusConsumed()
        }
    }
    BackHandler(enabled = !isPlayerOpen && isFocusInResults) {
        isFocusInResults = false
        runCatching { keyboardTabFocus.requestFocus() }
    }
    val hotKeywords = listOf("三体", "沙丘", "庆余年", "柯南", "海贼王", "凡人修仙传")
    val pinyinSuggestions = remember {
        listOf(
            "ZT" to "遮天", "ST" to "三体", "SQ" to "沙丘", "QYN" to "庆余年",
            "KN" to "柯南", "HZW" to "海贼王", "FRXXZ" to "凡人修仙传",
            "WMSJ" to "完美世界", "DLDL" to "斗罗大陆", "DPCQ" to "斗破苍穹",
            "XN" to "仙逆", "JL" to "剑来", "TGM" to "吞噬星空", "TSXK" to "吞噬星空",
            "KB" to "狂飙", "FH" to "繁花", "LLG" to "流浪地球", "LLDQ" to "流浪地球",
            "NZ" to "哪吒", "XYY" to "西游记", "XYJ" to "西游记", "HYRZ" to "火影忍者",
            "JZ" to "咒术回战", "ZSHZ" to "咒术回战", "GMZR" to "鬼灭之刃",
            "JJS" to "进击的巨人", "JJDJR" to "进击的巨人", "SGY" to "三国演义",
            "XAJH" to "笑傲江湖", "TLBB" to "天龙八部", "SDYX" to "射雕英雄传",
            "ZSY" to "甄嬛传", "ZHZ" to "甄嬛传", "LYB" to "琅琊榜",
            "CQL" to "陈情令", "CYL" to "长相思", "CXS" to "长相思",
            "MGY" to "玫瑰的故事", "MGDS" to "玫瑰的故事", "SXZ" to "师兄啊师兄",
            "BZZ" to "不良人", "BLR" to "不良人", "WGG" to "武庚纪", "WGJ" to "武庚纪",
            "YY" to "永夜星河", "YYXH" to "永夜星河", "DDFG" to "大奉打更人", "DFDGR" to "大奉打更人",
            "SHZ" to "水浒传", "HLM" to "红楼梦", "WDB" to "我的阿勒泰", "WDALT" to "我的阿勒泰"
        )
    }
    var localHistory by remember(searchHistory) { mutableStateOf(searchHistory) }
    var leftModeKeyboard by remember { mutableStateOf(true) }
    val keyboardKeys = remember {
        listOf(
            "A", "B", "C", "D", "E", "F",
            "G", "H", "I", "J", "K", "L",
            "M", "N", "O", "P", "Q", "R",
            "S", "T", "U", "V", "W", "X",
            "Y", "Z", "1", "2", "3", "4",
            "5", "6", "7", "8", "9", "0"
        )
    }
    val matchedInitialTitles = remember(query) {
        val q = query.trim().uppercase()
        if (q.isEmpty() || !q.all { it in 'A'..'Z' || it in '0'..'9' }) emptyList()
        else pinyinSuggestions
            .filter { (abbr, _) -> abbr.startsWith(q) || abbr.contains(q) }
            .map { it.second }
            .distinct()
            .take(4)
    }

    // 柯达暗房两栏全站搜索：左栏（内置首字母遥控键盘 / 扫码热搜切换）+ 右栏（搜索栏 + 4 列接触印相多源结果）
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
        // 左侧操控栏（236dp：遥控键盘 / 扫码热搜双模式）
        Column(
            modifier = Modifier
                .width(236.dp)
                .fillMaxHeight()
                .darkroomPanel()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 模式切换：遥控键盘 | 扫码/热搜
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .focusRequester(keyboardTabFocus)
                        .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { leftModeKeyboard = true }
                        .darkroomChip(selected = leftModeKeyboard),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "⌨ 遥控键盘",
                        color = if (leftModeKeyboard) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = if (leftModeKeyboard) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { leftModeKeyboard = false }
                        .darkroomChip(selected = !leftModeKeyboard),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "扫码 / 热搜",
                        color = if (!leftModeKeyboard) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = if (!leftModeKeyboard) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }

            if (leftModeKeyboard) {
                Text(
                    "首字母联想（如 ZT→遮天 · ST→三体）",
                    color = CineDeckColors.TextMuted,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // 首字母联想结果条
                if (matchedInitialTitles.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        matchedInitialTitles.take(3).forEach { title ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(26.dp)
                                    .tvFocusClickable(shape = RoundedCornerShape(4.dp)) { onSubmitSearch(title) }
                                    .darkroomChip(selected = true)
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    title,
                                    color = CineDeckColors.AccentGold,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // 6×6 内置 A-Z + 0-9 遥控键盘
                Column(verticalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    keyboardKeys.chunked(6).forEach { rowKeys ->
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                            rowKeys.forEach { keyChar ->
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(29.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(4.dp), focusScale = 1.06f) {
                                            onQueryChange(query + keyChar)
                                        }
                                        .darkroomChip(false),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        keyChar,
                                        color = CineDeckColors.TextPrimary,
                                        fontSize = 11.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }
                    }
                }

                // 退格 / 清空 / 立即搜索
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp)) {
                                if (query.isNotEmpty()) onQueryChange(query.dropLast(1))
                            }
                            .darkroomChip(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("⌫ 退格", color = CineDeckColors.TextPrimary, fontSize = 10.5.sp)
                    }
                    Box(
                        modifier = Modifier
                            .weight(0.8f)
                            .height(30.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onQueryChange("") }
                            .darkroomChip(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("清空", color = CineDeckColors.TextSecondary, fontSize = 10.5.sp)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1.2f)
                            .height(30.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp), enabled = !isSearching) {
                                val target = matchedInitialTitles.firstOrNull() ?: query
                                if (target.isNotBlank()) onSubmitSearch(target)
                            }
                            .darkroomButton(selected = true),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("搜索", color = CineDeckColors.DeepNight, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // 底部快捷热词（2 个一排）
                Text("HOT · 快捷热搜", color = CineDeckColors.AccentGold, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    hotKeywords.take(4).chunked(2).forEach { rowKws ->
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                            rowKws.forEach { kw ->
                                val active = query == kw
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(25.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(4.dp)) { onSubmitSearch(kw) }
                                        .darkroomChip(selected = active)
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(kw, color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            } else {
                Text("LAN · 扫码打字", color = CineDeckColors.AccentGold, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.02f) { onExpandQr(lanRemoteUrl) }
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x8814110F))
                        .border(1.dp, CineDeckColors.HairlineBorder, RoundedCornerShape(6.dp))
                        .padding(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    QrCodeImage(content = lanRemoteUrl, size = 86.dp)
                    Text(lanRemoteUrl, color = CineDeckColors.AccentGold, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("扫码或按 OK 放大", color = CineDeckColors.TextMuted, fontSize = 9.5.sp)
                }

                Text("HOT · 大家都在搜", color = CineDeckColors.AccentGold, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    hotKeywords.chunked(2).forEach { rowKws ->
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            rowKws.forEach { kw ->
                                val active = query == kw
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(28.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onSubmitSearch(kw) }
                                        .darkroomChip(selected = active)
                                        .padding(horizontal = 4.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        kw,
                                        color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                if (localHistory.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("RECENT · 最近搜索", color = CineDeckColors.TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        Box(
                            modifier = Modifier
                                .tvFocusClickable(shape = RoundedCornerShape(4.dp)) {
                                    localHistory = emptyList()
                                    onClearHistory()
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text("清空", color = CineDeckColors.TextMuted, fontSize = 10.sp)
                        }
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.weight(1f)) {
                        items(localHistory) { hist ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(28.dp)
                                    .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onSubmitSearch(hist) }
                                    .darkroomChip(false)
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.CenterStart
                            ) {
                                Text(hist, color = CineDeckColors.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }

        // 右侧主检索与 4 列接触印相结果墙
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TvClickToEditTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = "输入片名、左侧按首字母(如 ZT)或扫码搜片...",
                    placeholderFontSize = 12.5.sp,
                    imeAction = ImeAction.Search,
                    onImeSubmit = { onSubmitSearch(query) },
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .height(48.dp)
                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), enabled = !isSearching) {
                            val target = matchedInitialTitles.firstOrNull() ?: query
                            onSubmitSearch(target)
                        }
                        .darkroomButton(selected = true)
                        .padding(horizontal = 22.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (isSearching) "搜索中..." else "全站搜索",
                        color = CineDeckColors.DeepNight,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Text(searchHint, color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)

            LazyVerticalGrid(
                state = resultsGridState,
                columns = GridCells.Fixed(4),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(results) { item ->
                    val cardShape = RoundedCornerShape(8.dp)
                    val isRestoreTarget = "${item.siteKey}_${item.id}" == lastOpenedMovieKey
                    Column(
                        modifier = Modifier
                            .height(206.dp)
                            .then(if (isRestoreTarget) Modifier.focusRequester(restoreSearchCardFocus) else Modifier)
                            .onFocusChanged { if (!it.isFocused) isFocusInResults = false }
                            .tvFocusClickable(
                                shape = cardShape,
                                focusScale = 1.04f,
                                borderWidth = 2.dp,
                                onFocused = { isFocusInResults = true }
                            ) { onOpenDetail(item) }
                            .clip(cardShape)
                            .background(CineDeckColors.FilmSurface)
                            .border(1.dp, CineDeckColors.HairlineBorder, cardShape)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .background(Brush.linearGradient(listOf(Color(item.accentHex), CineDeckColors.FilmSurface)))
                        ) {
                            CinePosterImage(url = item.posterUrl, contentDescription = item.title, modifier = Modifier.fillMaxSize())
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color(0xD814110F))
                                    .border(0.6.dp, CineDeckColors.AccentAmber.copy(alpha = 0.55f), RoundedCornerShape(3.dp))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            ) {
                                Text(item.siteName, color = CineDeckColors.AccentGold, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                            Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${item.year} · ${item.quality}", color = CineDeckColors.TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                        }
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
    isPlayerOpen: Boolean,
    isFavorite: Boolean,
    historyEpisodeIndex: Int?,
    selectedEp: Int,
    lanRemoteUrl: String = "",
    onSelectEp: (Int) -> Unit,
    onToggleFavorite: () -> Unit,
    onPlay: (Int, List<com.cinedeck.app.bridge.UiPlayLine>) -> Unit,
    onBack: () -> Unit
) {
    val detailContext = LocalContext.current
    var detailDesc by remember(movie.id) { mutableStateOf(cleanHtmlText(movie.description)) }
    var lines by remember(movie.id) { mutableStateOf(movie.preloadedLines) }
    var activeLineIdx by remember(movie.id) { mutableIntStateOf(0) }
    var isLoading by remember(movie.id) { mutableStateOf(movie.preloadedLines.isEmpty()) }
    var isDiscoveringLines by remember(movie.id) { mutableStateOf(true) }
    var isSearchingPan4k by remember(movie.id) { mutableStateOf(false) }
    var pan4kTip by remember(movie.id) { mutableStateOf<String?>(null) }
    var prefetchedPanLines by remember(movie.id) {
        mutableStateOf(NetdiskPanRepository.getCachedPanPlayLines(movie.title).orEmpty())
    }
    var showPanCookieDialog by remember(movie.id) { mutableStateOf(false) }
    var panCookieNotice by remember(movie.id) { mutableStateOf<String?>(null) }
    var panCookieProvider by remember(movie.id) { mutableStateOf(NetdiskProvider.QUARK) }
    var pendingPanPlay by remember(movie.id) { mutableStateOf<(() -> Unit)?>(null) }

    // 进详情页 700ms 后后台静默预搜真 4K 网盘线：用户点按钮时直接 0ms 瞬出选集
    LaunchedEffect(movie.id) {
        if (movie.siteKey.startsWith("cloud_") || movie.siteKey == "iptv") return@LaunchedEffect
        if (prefetchedPanLines.isNotEmpty()) return@LaunchedEffect
        delay(700)
        val collected = mutableListOf<com.cinedeck.app.bridge.UiPlayLine>()
        NetdiskPanRepository.discoverPanPlayLines(
            context = detailContext,
            movieTitle = movie.title,
            onLineDiscovered = { line ->
                if (collected.none { it.name == line.name }) {
                    collected.add(line)
                    prefetchedPanLines = collected.toList()
                }
            }
        )
    }

    fun orderedLinesForPlay(): List<com.cinedeck.app.bridge.UiPlayLine> {
        if (lines.isEmpty()) return emptyList()
        val chosen = lines.getOrNull(activeLineIdx) ?: return lines
        return listOf(chosen) + lines.filterIndexed { idx, _ -> idx != activeLineIdx }
    }

    fun playEpisodeWithPanGuard(epIdx: Int) {
        val ordered = orderedLinesForPlay()
        val epUrl = ordered.firstOrNull()?.episodes?.find { it.index == epIdx }?.streamUrl
            ?: ordered.firstOrNull()?.episodes?.getOrNull((epIdx - 1).coerceAtLeast(0))?.streamUrl
        val missingProv = NetdiskPanRepository.requiredMissingCookieProvider(detailContext, epUrl)
        if (missingProv != null) {
            pendingPanPlay = { onPlay(epIdx, ordered) }
            panCookieProvider = missingProv
            panCookieNotice = "播放 ${missingProv.label} 真 4K 原画前，请先配置 ${missingProv.label} ${missingProv.credentialName}（手机扫码 10 秒完成，配完自动起播）"
            showPanCookieDialog = true
        } else {
            onPlay(epIdx, ordered)
        }
    }

    LaunchedEffect(movie.id) {
        val baseLines = if (movie.preloadedLines.isNotEmpty()) {
            val eps = movie.preloadedLines.firstOrNull()?.episodes.orEmpty()
            val targetEp = historyEpisodeIndex?.takeIf { h -> eps.any { it.index == h } }
                ?: eps.firstOrNull()?.index ?: 1
            onSelectEp(targetEp)
            isLoading = false
            movie.preloadedLines
        } else {
            isLoading = true
            val detail = repo.loadMovieDetail(movie)
            detailDesc = cleanHtmlText(detail.description)
            lines = detail.lines
            activeLineIdx = 0
            val eps = detail.lines.firstOrNull()?.episodes.orEmpty()
            val targetEp = historyEpisodeIndex?.takeIf { h -> eps.any { it.index == h } }
                ?: eps.firstOrNull()?.index ?: 1
            onSelectEp(targetEp)
            isLoading = false
            detail.lines
        }

        // 后台静默聚合全网 15 站同名直链线路，让详情页也能直接切换全网完整线路（保留已挂载的真 4K 网盘线）
        isDiscoveringLines = true
        val merged = runCatching { repo.loadCrossSiteLines(movie, baseLines) }.getOrNull()
        if (!merged.isNullOrEmpty()) {
            val existingPan = lines.filter { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
            lines = existingPan + merged
        }
        isDiscoveringLines = false
    }

    var reverseEpisodes by remember(movie.id) { mutableStateOf(false) }
    val currentEpisodes = lines.getOrNull(activeLineIdx)?.episodes ?: emptyList()
    val latestEp = currentEpisodes.lastOrNull()
    val hasMultipleEpisodes = currentEpisodes.size > 1 && latestEp != null
    val displayedEpisodes = if (reverseEpisodes) currentEpisodes.asReversed() else currentEpisodes
    val episodeGroupSize = 50
    val episodeGroups = remember(displayedEpisodes) {
        if (displayedEpisodes.size > episodeGroupSize) displayedEpisodes.chunked(episodeGroupSize)
        else emptyList()
    }
    val epGridState = rememberLazyGridState()
    val epGroupRowState = rememberLazyListState()
    val detailScope = rememberCoroutineScope()
    var pendingFocusEpGridIdx by remember(movie.id) { mutableIntStateOf(-1) }
    val targetEpFocus = remember { FocusRequester() }
    val activeGroupTabFocus = remember { FocusRequester() }
    var isFocusInEpisodeGrid by remember(movie.id) { mutableStateOf(false) }
    val safeEpGroup by remember(episodeGroups) {
        derivedStateOf {
            if (episodeGroups.isEmpty()) 0
            else (epGridState.firstVisibleItemIndex / episodeGroupSize).coerceIn(0, episodeGroups.lastIndex)
        }
    }
    LaunchedEffect(movie.id, activeLineIdx, reverseEpisodes, currentEpisodes.size) {
        val histPos = historyEpisodeIndex?.let { h -> displayedEpisodes.indexOfFirst { it.index == h } } ?: -1
        if (histPos > 0) {
            epGridState.scrollToItem((histPos - 5).coerceAtLeast(0))
        } else {
            epGridState.scrollToItem(0)
        }
    }
    LaunchedEffect(safeEpGroup, episodeGroups.size) {
        if (episodeGroups.isNotEmpty()) {
            runCatching { epGroupRowState.animateScrollToItem(safeEpGroup) }
        }
    }

    // 显式详情页遥控焦点路由（均为常驻节点，零越界风险）：
    // 1) 进入详情页默认聚焦「▶ 第01集」主操作钮
    // 2) 「← 返回」按下键 ↓ 直达「▶ 第01集」（避免中间 360dp 简介区空白导致焦点被右栏截胡）
    // 3) 底部三按钮按上键 ↑ 直回「← 返回」
    // 4) 右栏线路首位按左键 ← 回「← 返回」；选集左边缘列按左键 ← 回「☆ 收藏」
    val backBtnFocus = remember { FocusRequester() }
    val playBtnFocus = remember { FocusRequester() }
    val favBtnFocus = remember { FocusRequester() }
    var wasPlayerOpen by remember(movie.id) { mutableStateOf(false) }
    LaunchedEffect(movie.id) {
        delay(80)
        runCatching { playBtnFocus.requestFocus() }
    }
    // 从全屏播放器按返回退回详情页时，自动滚到刚才播放的那一集并把焦点框精准落在该集上
    LaunchedEffect(isPlayerOpen) {
        if (isPlayerOpen) {
            wasPlayerOpen = true
        } else if (wasPlayerOpen) {
            wasPlayerOpen = false
            val targetIdx = displayedEpisodes.indexOfFirst { it.index == selectedEp }
            if (targetIdx >= 0) {
                pendingFocusEpGridIdx = targetIdx
                epGridState.scrollToItem((targetIdx - 5).coerceAtLeast(0))
                delay(80)
                runCatching { targetEpFocus.requestFocus() }
                delay(120)
                if (pendingFocusEpGridIdx == targetIdx) {
                    pendingFocusEpGridIdx = -1
                }
            }
        }
    }

    // 详情页智能逐层返回：焦点在选集矩阵里时按返回 -> 一键弹回当前分组页签（如 1-50 / 101-150），短剧回主播放按钮；再按返回退出详情
    BackHandler(enabled = !isPlayerOpen && isFocusInEpisodeGrid) {
        isFocusInEpisodeGrid = false
        if (episodeGroups.isNotEmpty()) {
            detailScope.launch {
                runCatching { epGroupRowState.scrollToItem(safeEpGroup) }
                delay(40)
                runCatching { activeGroupTabFocus.requestFocus() }
            }
        } else {
            runCatching { playBtnFocus.requestFocus() }
        }
    }

    // 柯达 35mm 左右双栏胶片档案详情页（左 42% 影片档案卡 · 右 58% 聚合线路与 5 列选集矩阵）
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxSize()) {
        // 左栏（42%）：返回条 + 海报/大标题 + 完整简介 + 底部主操作钮
        Column(
            modifier = Modifier
                .weight(0.42f)
                .fillMaxHeight()
                .darkroomPanel()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 顶部返回与档案编号
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .focusRequester(backBtnFocus)
                            .focusProperties { down = playBtnFocus }
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp), onFocused = { isFocusInEpisodeGrid = false }) { onBack() }
                            .darkroomChip(false)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("← 返回", color = CineDeckColors.TextPrimary, fontSize = 11.5.sp)
                    }
                    Text(
                        text = "ARCHIVE · ${movie.siteName.ifBlank { "片源站" }}",
                        color = CineDeckColors.AccentGold,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // 海报 + 标题/元数据
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
                    Box(
                        modifier = Modifier
                            .width(114.dp)
                            .height(162.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Brush.linearGradient(listOf(Color(movie.accentHex), CineDeckColors.FilmSurface)))
                            .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    ) {
                        CinePosterImage(url = movie.posterUrl, contentDescription = movie.title, modifier = Modifier.fillMaxSize())
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Color(0xD814110F))
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text("01A", color = CineDeckColors.AccentGold, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(
                            movie.title,
                            color = CineDeckColors.TextPrimary,
                            fontSize = 22.sp,
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${movie.year} · ${movie.category}",
                            color = CineDeckColors.AccentGold,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            "${movie.quality} · ${movie.pingMs ?: 28}ms",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            if (isLoading) "拉取选集中..." else "共 ${currentEpisodes.size} 集",
                            color = CineDeckColors.TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

                // 完整剧情简介（5~6 行不截断）
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("SYNOPSIS · 剧情简介", color = CineDeckColors.TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    Text(
                        detailDesc.ifBlank { "${movie.year} · ${movie.category} · ${movie.quality}" },
                        color = CineDeckColors.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 底部通栏等宽主操作按钮（单集电影 2 钮 / 多集剧番 3 钮等宽：播放 + 追最新 + 收藏）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .focusRequester(playBtnFocus)
                        .focusProperties { up = backBtnFocus }
                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), onFocused = { isFocusInEpisodeGrid = false }) { playEpisodeWithPanGuard(selectedEp) }
                        .darkroomButton(selected = true)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val epLabel = currentEpisodes.find { it.index == selectedEp }?.title
                        ?: "第 ${selectedEp.toString().padStart(2, '0')} 集"
                    val isResumeHistory = historyEpisodeIndex != null && historyEpisodeIndex == selectedEp
                    Text(
                        when {
                            isResumeHistory -> "▶ 续播 $epLabel"
                            hasMultipleEpisodes -> "▶ $epLabel"
                            else -> "▶ 播放 $epLabel"
                        },
                        color = CineDeckColors.DeepNight,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (hasMultipleEpisodes && latestEp != null) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(40.dp)
                            .focusProperties { up = backBtnFocus }
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp), onFocused = { isFocusInEpisodeGrid = false }) {
                                onSelectEp(latestEp.index)
                                playEpisodeWithPanGuard(latestEp.index)
                            }
                            .darkroomChip(selected = true)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "最新 ${latestEp.title}",
                            color = CineDeckColors.AccentGold,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .focusRequester(favBtnFocus)
                        .focusProperties { up = backBtnFocus }
                        .tvFocusClickable(shape = RoundedCornerShape(6.dp), onFocused = { isFocusInEpisodeGrid = false }) { onToggleFavorite() }
                        .darkroomChip(selected = isFavorite)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (isFavorite) "★ 已收藏" else "☆ 收藏",
                        color = if (isFavorite) CineDeckColors.AccentGold else CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // 右栏（58%）：顶部全网聚合线路 + 胶片分割线 + 5 列暗房选集矩阵
        Column(
            modifier = Modifier
                .weight(0.58f)
                .fillMaxHeight()
                .darkroomPanel()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 聚合线路区（支持一键追加「⚡ 真 4K 网盘线」直连夸克/UC 原画）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    if (isDiscoveringLines) "PLAY LINES · 正在聚合全网线路..." else "PLAY LINES · 全网线路（共 ${lines.size} 条）",
                    color = CineDeckColors.AccentGold,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!pan4kTip.isNullOrBlank()) {
                        Text(
                            text = pan4kTip.orEmpty(),
                            color = CineDeckColors.StatusHealthy,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(26.dp)
                            .tvFocusClickable(
                                shape = RoundedCornerShape(5.dp),
                                enabled = !isSearchingPan4k,
                                onFocused = { isFocusInEpisodeGrid = false }
                            ) {
                                // 若后台已静默预搜就绪，直接 0ms 瞬切上屏！
                                if (prefetchedPanLines.isNotEmpty()) {
                                    val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                                    lines = prefetchedPanLines + nonPan
                                    activeLineIdx = 0
                                    val firstEp = prefetchedPanLines.first().episodes.firstOrNull()?.index ?: 1
                                    if (prefetchedPanLines.first().episodes.none { it.index == selectedEp }) {
                                        onSelectEp(firstEp)
                                    }
                                    pan4kTip = "已秒切 ${prefetchedPanLines.size} 条真 4K 网盘线"
                                } else {
                                    detailScope.launch {
                                        isSearchingPan4k = true
                                        pan4kTip = "极速搜 4K 网盘中…"
                                        val streamed = mutableListOf<com.cinedeck.app.bridge.UiPlayLine>()
                                        val (panLines, err) = NetdiskPanRepository.discoverPanPlayLines(
                                            context = detailContext,
                                            movieTitle = movie.title,
                                            onLineDiscovered = { line ->
                                                if (streamed.none { it.name == line.name }) {
                                                    streamed.add(line)
                                                    prefetchedPanLines = streamed.toList()
                                                    val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                                                    lines = streamed.toList() + nonPan
                                                    if (streamed.size == 1) {
                                                        activeLineIdx = 0
                                                        val firstEp = line.episodes.firstOrNull()?.index ?: 1
                                                        if (line.episodes.none { it.index == selectedEp }) {
                                                            onSelectEp(firstEp)
                                                        }
                                                    }
                                                    pan4kTip = "已就绪 ${streamed.size} 条真 4K 线"
                                                }
                                            }
                                        )
                                        isSearchingPan4k = false
                                        if (panLines.isNotEmpty()) {
                                            prefetchedPanLines = panLines
                                            val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                                            lines = panLines + nonPan
                                            if (streamed.isEmpty()) {
                                                activeLineIdx = 0
                                                val firstEp = panLines.first().episodes.firstOrNull()?.index ?: 1
                                                if (panLines.first().episodes.none { it.index == selectedEp }) {
                                                    onSelectEp(firstEp)
                                                }
                                            }
                                            pan4kTip = "已找到 ${panLines.size} 条真 4K 网盘线"
                                        } else if (streamed.isEmpty()) {
                                            pan4kTip = err ?: "暂未搜到该片 4K 网盘线"
                                        }
                                    }
                                }
                            }
                            .darkroomButton(selected = true)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = when {
                                isSearchingPan4k -> "极速搜 4K 中…"
                                prefetchedPanLines.isNotEmpty() -> "⚡ 真 4K 网盘线 · ${prefetchedPanLines.size}条就绪"
                                else -> "⚡ 真 4K 网盘线"
                            },
                            color = CineDeckColors.DeepNight,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (lines.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    itemsIndexed(lines) { idx, line ->
                        val active = idx == activeLineIdx
                        Row(
                            modifier = Modifier
                                .height(32.dp)
                                .then(
                                    if (idx == 0) Modifier.focusProperties { left = backBtnFocus }
                                    else Modifier
                                )
                                .tvFocusClickable(shape = RoundedCornerShape(5.dp), onFocused = { isFocusInEpisodeGrid = false }) {
                                    activeLineIdx = idx
                                    val firstEp = line.episodes.firstOrNull()?.index ?: 1
                                    if (line.episodes.none { it.index == selectedEp }) {
                                        onSelectEp(firstEp)
                                    }
                                }
                                .darkroomChip(selected = active)
                                .padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(if (line.healthy) CineDeckColors.StatusHealthy else CineDeckColors.DarkroomRuby))
                            Text(
                                text = "${line.name} · ${line.episodes.size}集",
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

            // 选集矩阵区（5 列高密度铺满）
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("EPISODES · 选集矩阵", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (isLoading) "正在拉取真实选集..." else "共 ${currentEpisodes.size} 集 · 点击直连播放",
                        color = CineDeckColors.TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    if (hasMultipleEpisodes) {
                        Box(
                            modifier = Modifier
                                .height(26.dp)
                                .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { reverseEpisodes = !reverseEpisodes }
                                .darkroomChip(selected = reverseEpisodes)
                                .padding(horizontal = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (reverseEpisodes) "⇅ 正序" else "⇅ 倒序",
                                color = if (reverseEpisodes) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }

            if (episodeGroups.isNotEmpty()) {
                LazyRow(
                    state = epGroupRowState,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    itemsIndexed(episodeGroups) { gIdx, chunk ->
                        val active = gIdx == safeEpGroup
                        val firstNum = chunk.firstOrNull()?.let { Regex("\\d+").find(it.title)?.value?.toIntOrNull() ?: it.index } ?: (gIdx * episodeGroupSize + 1)
                        val lastNum = chunk.lastOrNull()?.let { Regex("\\d+").find(it.title)?.value?.toIntOrNull() ?: it.index } ?: ((gIdx + 1) * episodeGroupSize)
                        Box(
                            modifier = Modifier
                                .height(28.dp)
                                .then(if (active) Modifier.focusRequester(activeGroupTabFocus) else Modifier)
                                .tvFocusClickable(
                                    shape = RoundedCornerShape(5.dp),
                                    onFocused = {
                                        isFocusInEpisodeGrid = false
                                        val targetIdx = gIdx * episodeGroupSize
                                        if (epGridState.firstVisibleItemIndex / episodeGroupSize != gIdx) {
                                            detailScope.launch { epGridState.scrollToItem(targetIdx) }
                                        }
                                    }
                                ) {
                                    val targetIdx = gIdx * episodeGroupSize
                                    pendingFocusEpGridIdx = targetIdx
                                    detailScope.launch {
                                        epGridState.scrollToItem(targetIdx)
                                        delay(60)
                                        runCatching { targetEpFocus.requestFocus() }
                                        delay(120)
                                        if (pendingFocusEpGridIdx == targetIdx) {
                                            pendingFocusEpGridIdx = -1
                                        }
                                    }
                                }
                                .darkroomChip(selected = active)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "$firstNum-$lastNum",
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            LazyVerticalGrid(
                state = epGridState,
                columns = GridCells.Fixed(5),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(6.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(displayedEpisodes, key = { _, ep -> ep.index }) { idx, ep ->
                    val isSelected = ep.index == selectedEp
                    val isWatched = historyEpisodeIndex != null && ep.index < historyEpisodeIndex
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .then(
                                if (idx == pendingFocusEpGridIdx) Modifier.focusRequester(targetEpFocus)
                                else Modifier
                            )
                            .then(
                                if (idx % 5 == 0) Modifier.focusProperties { left = favBtnFocus }
                                else Modifier
                            )
                            .onFocusChanged { if (!it.isFocused && idx == pendingFocusEpGridIdx) isFocusInEpisodeGrid = false }
                            .tvFocusClickable(
                                shape = RoundedCornerShape(5.dp),
                                onFocused = { isFocusInEpisodeGrid = true }
                            ) {
                                onSelectEp(ep.index)
                                playEpisodeWithPanGuard(ep.index)
                            }
                            .darkroomButton(selected = isSelected)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isWatched && !isSelected) "✓ ${ep.title}" else ep.title,
                            color = when {
                                isSelected -> CineDeckColors.DeepNight
                                isWatched -> CineDeckColors.TextMuted
                                else -> CineDeckColors.TextPrimary
                            },
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }

    if (showPanCookieDialog) {
        PanAccountConfigDialog(
            isTv = true,
            lanRemoteUrl = lanRemoteUrl,
            notice = panCookieNotice,
            initialProvider = panCookieProvider,
            onDismiss = {
                showPanCookieDialog = false
                pendingPanPlay = null
            },
            onSaved = {
                showPanCookieDialog = false
                val next = pendingPanPlay
                pendingPanPlay = null
                next?.invoke()
            }
        )
    }
}

@kotlin.OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun TvHistoryContent(
    historyMovies: List<UiMovie>,
    favoriteMovies: List<UiMovie>,
    onPlay: (UiMovie) -> Unit,
    onOpenDetail: (UiMovie) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
        // 继续观看（宽幅暗房剧照卡 + 钨丝琥珀进度条）
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("CONTINUE WATCHING · 继续观看（${historyMovies.size}）", color = CineDeckColors.AccentGold, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            if (historyMovies.isEmpty()) {
                Text("暂无观看记录，播放任意影片后会自动保存续播进度", color = CineDeckColors.TextMuted, fontSize = 12.sp)
            } else {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) {
                    itemsIndexed(historyMovies) { hIdx, m ->
                        val cardShape = RoundedCornerShape(8.dp)
                        Column(
                            modifier = Modifier
                                .width(250.dp)
                                .focusProperties {
                                    if (hIdx == 0) left = FocusRequester.Cancel
                                    if (hIdx == historyMovies.lastIndex) right = FocusRequester.Cancel
                                }
                                .tvFocusClickable(shape = cardShape, focusScale = 1.04f, borderWidth = 2.dp) { onPlay(m) }
                                .clip(cardShape)
                                .background(CineDeckColors.FilmSurface)
                                .border(1.dp, CineDeckColors.HairlineBorder, cardShape)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(106.dp)
                                    .background(Brush.linearGradient(listOf(Color(m.accentHex), CineDeckColors.FilmSurface)))
                            ) {
                                CinePosterImage(url = m.posterUrl, contentDescription = m.title, modifier = Modifier.fillMaxSize())
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(7.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(Color(0xD214110F))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(m.lastTimeText.ifBlank { "续播" }, color = CineDeckColors.AccentGold, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                                }
                            }
                            // 钨丝琥珀真实续播进度条（读取 SQLite 保存的真实百分比）
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .background(CineDeckColors.HairlineBorder)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth((m.progressPercent / 100f).coerceIn(0.04f, 1f))
                                        .fillMaxHeight()
                                        .background(CineDeckColors.AccentAmber)
                                )
                            }
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(m.siteName.ifBlank { "本地记录" }, color = CineDeckColors.TextSecondary, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }

        // 我的收藏（35mm 接触印相海报卡）
        Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            Text("MY COLLECTION · 我的收藏（${favoriteMovies.size}）", color = CineDeckColors.AccentGold, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            if (favoriteMovies.isEmpty()) {
                Text("暂无收藏，在影片详情页点击「加入收藏」即可保存到这里", color = CineDeckColors.TextMuted, fontSize = 12.sp)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(140.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                ) {
                    itemsIndexed(favoriteMovies) { idx, item ->
                        val cardShape = RoundedCornerShape(8.dp)
                        Column(
                            modifier = Modifier
                                .height(216.dp)
                                .tvFocusClickable(shape = cardShape, focusScale = 1.04f, borderWidth = 2.dp) { onOpenDetail(item) }
                                .clip(cardShape)
                                .background(CineDeckColors.FilmSurface)
                                .border(1.dp, CineDeckColors.HairlineBorder, cardShape)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                                    .background(Brush.linearGradient(listOf(Color(item.accentHex), CineDeckColors.FilmSurface)))
                            ) {
                                CinePosterImage(url = item.posterUrl, contentDescription = item.title, modifier = Modifier.fillMaxSize())
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(6.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(Color(0xD214110F))
                                        .padding(horizontal = 5.dp, vertical = 1.5.dp)
                                ) {
                                    Text("${(idx + 1).toString().padStart(2, '0')}A", color = CineDeckColors.AccentGold, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                                }
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))
                            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                                Text(item.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${item.year} · ${item.siteName}", color = CineDeckColors.TextSecondary, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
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
    isPlayerOpen: Boolean,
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
    val activeGroupFocus = remember { FocusRequester() }
    var isFocusInChannelList by remember { mutableStateOf(false) }

    BackHandler(enabled = !isPlayerOpen && isFocusInChannelList) {
        isFocusInChannelList = false
        runCatching { activeGroupFocus.requestFocus() }
    }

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
                color = Color(0xFFFFD166),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(IptvRepository.builtInPresets) { preset ->
                    val active = preset.id == selectedPresetId
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { onSelectPreset(preset.id) }
                            .darkroomButton(selected = active)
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
                                .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { onSelectPreset("custom") }
                                .darkroomButton(selected = active)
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

        // 柯达暗房三栏广播监看台：左分组栏 / 中等宽编号频道表 / 右 ON AIR 实时预览卡
        var focusedChannelIdx by remember(visibleChannels) { mutableIntStateOf(0) }
        val previewChannel = visibleChannels.getOrNull(focusedChannelIdx) ?: visibleChannels.firstOrNull()
        val panelShape = RoundedCornerShape(8.dp)

        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 左栏：频道分组
            Column(
                modifier = Modifier
                    .width(172.dp)
                    .fillMaxHeight()
                    .clip(panelShape)
                    .background(CineDeckColors.FilmSurface)
                    .border(1.dp, CineDeckColors.HairlineBorder, panelShape)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("GROUPS · 分组", color = CineDeckColors.AccentGold, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(groups) { g ->
                        val active = g == selectedGroup
                        val rowShape = RoundedCornerShape(6.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .then(if (active) Modifier.focusRequester(activeGroupFocus) else Modifier)
                                .tvFocusClickable(
                                    shape = rowShape,
                                    focusScale = 1.03f,
                                    onFocused = { isFocusInChannelList = false }
                                ) {
                                    selectedGroup = g
                                    focusedChannelIdx = 0
                                }
                                .clip(rowShape)
                                .background(if (active) CineDeckColors.AccentAmber.copy(alpha = 0.20f) else Color(0x8814110F))
                                .border(1.dp, if (active) CineDeckColors.AccentAmber else Color.Transparent, rowShape)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                if (g == "常用收藏") "★ $g" else g,
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 中栏：等宽编号频道表
            Column(
                modifier = Modifier
                    .width(288.dp)
                    .fillMaxHeight()
                    .clip(panelShape)
                    .background(CineDeckColors.FilmSurface)
                    .border(1.dp, CineDeckColors.HairlineBorder, panelShape)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("CHANNELS · 频道", color = CineDeckColors.AccentGold, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    Text("${visibleChannels.size} 台", color = CineDeckColors.TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(visibleChannels) { idx, ch ->
                        val active = idx == focusedChannelIdx
                        val rowShape = RoundedCornerShape(6.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .tvFocusClickable(
                                    shape = rowShape,
                                    focusScale = 1.02f,
                                    onFocused = {
                                        isFocusInChannelList = true
                                        focusedChannelIdx = idx
                                    }
                                ) {
                                    focusedChannelIdx = idx
                                    onPlayChannel(visibleChannels, idx)
                                }
                                .clip(rowShape)
                                .background(if (active) CineDeckColors.AccentAmber.copy(alpha = 0.16f) else Color(0x8814110F))
                                .border(1.dp, if (active) CineDeckColors.AccentAmber.copy(alpha = 0.7f) else CineDeckColors.HairlineBorder, rowShape)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    (idx + 1).toString().padStart(2, '0'),
                                    color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    ch.name,
                                    color = if (active) CineDeckColors.TextPrimary else CineDeckColors.TextSecondary,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (active) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.DarkroomRuby))
                            }
                        }
                    }
                }
            }

            // 右栏：ON AIR 广播监看器预览卡 + 搜台 + 全屏观看（显式上下焦点路由，避免跳过 300dp 预览区）
            val liveFilterFocus = remember { FocusRequester() }
            val liveWatchBtnFocus = remember { FocusRequester() }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(panelShape)
                    .background(CineDeckColors.FilmSurface)
                    .border(1.dp, CineDeckColors.HairlineBorder, panelShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TvClickToEditTextField(
                    value = filterQuery,
                    onValueChange = { filterQuery = it },
                    placeholder = "输入关键词快速筛台...",
                    placeholderFontSize = 11.sp,
                    imeAction = ImeAction.Done,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(liveFilterFocus)
                        .focusProperties { if (previewChannel != null) down = liveWatchBtnFocus }
                )

                if (previewChannel != null) {
                    val isFav = previewChannel.name in favNames
                    val epgNow = epgMap[previewChannel.name].orEmpty()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                Brush.radialGradient(
                                    listOf(CineDeckColors.DarkroomRuby.copy(alpha = 0.22f), CineDeckColors.DeepNight)
                                )
                            )
                            .border(1.dp, CineDeckColors.HairlineBorder, RoundedCornerShape(8.dp))
                            .padding(18.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(CineDeckColors.DarkroomRuby.copy(alpha = 0.18f))
                                    .border(1.dp, CineDeckColors.DarkroomRuby.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.DarkroomRuby))
                                Text("ON AIR · ${previewChannel.group}", color = Color(0xFFFFB4A9), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                            Text("LIVE · 1080P", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                previewChannel.name,
                                color = CineDeckColors.TextPrimary,
                                fontSize = 26.sp,
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                epgNow.ifBlank { "清屏全屏播放时，直接按遥控器上下键秒换台" },
                                color = CineDeckColors.TextSecondary,
                                fontSize = 12.5.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                modifier = Modifier
                                    .height(40.dp)
                                    .focusRequester(liveWatchBtnFocus)
                                    .focusProperties { up = liveFilterFocus }
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                        onPlayChannel(visibleChannels, focusedChannelIdx.coerceIn(0, (visibleChannels.size - 1).coerceAtLeast(0)))
                                    }
                                    .darkroomButton(selected = true)
                                    .padding(horizontal = 22.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("▶ 全屏观看", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                            Box(
                                modifier = Modifier
                                    .height(40.dp)
                                    .focusProperties { up = liveFilterFocus }
                                    .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                        favNames = IptvRepository.toggleFavoriteChannel(context, previewChannel.name)
                                    }
                                    .darkroomButton(selected = false)
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (isFav) "★ 已收藏频道" else "☆ 收藏频道",
                                    color = if (isFav) CineDeckColors.AccentGold else CineDeckColors.TextPrimary,
                                    fontSize = 12.5.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSettingsContent(
    repo: CineDeckRepository,
    deviceProfile: DeviceAdaptationProfile?,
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

    // 柯达暗房双栏相机菜单式系统设置（彻底移除液态玻璃滑块）
    val rowShape = RoundedCornerShape(6.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxSize()) {
        // 左栏：PLAYBACK · 播放与画质控制
        Column(
            modifier = Modifier
                .weight(0.48f)
                .fillMaxHeight()
                .darkroomPanel()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("PLAYBACK · 播放与画质控制", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)

            deviceProfile?.let { prof ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(rowShape)
                        .background(CineDeckColors.AccentAmber.copy(alpha = 0.12f))
                        .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.4f), rowShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                    Text("设备适配：${prof.summaryText}", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) { onTogglePlayerCore() }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("播放内核引擎", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("ExoPlayer 原色极速 · IJK 兼容老格式", color = CineDeckColors.TextMuted, fontSize = 10.5.sp)
                }
                Box(modifier = Modifier.darkroomChip(selected = useExoPlayer).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(if (useExoPlayer) "ExoPlayer 优先" else "IJKPlayer", color = if (useExoPlayer) CineDeckColors.AccentGold else CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) { onToggleAdFilter() }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("智能切片去广告", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("自动过滤采集源夹带的贴片广告", color = CineDeckColors.TextMuted, fontSize = 10.5.sp)
                }
                Box(modifier = Modifier.darkroomChip(selected = adFilterEnabled).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(if (adFilterEnabled) "已开启" else "已关闭", color = if (adFilterEnabled) CineDeckColors.AccentGold else CineDeckColors.TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) { onToggleHwDecode() }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("视频硬件解码", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("4K 流畅硬解，老盒子可切换软解兜底", color = CineDeckColors.TextMuted, fontSize = 10.5.sp)
                }
                Box(modifier = Modifier.darkroomChip(selected = hwDecode).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(if (hwDecode) "开启 · 4K 硬解" else "软解模式", color = if (hwDecode) CineDeckColors.AccentGold else CineDeckColors.TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) { onCycleSkipIntro() }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("自动跳过片头", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text("播放页一键跳片头步进时长", color = CineDeckColors.TextMuted, fontSize = 10.5.sp)
                }
                Box(modifier = Modifier.darkroomChip(selected = skipIntroSec > 0).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(if (skipIntroSec == 0) "关闭" else "${skipIntroSec} 秒", color = if (skipIntroSec > 0) CineDeckColors.AccentGold else CineDeckColors.TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) {
                        scope.launch { cacheStatus = repo.clearAllCaches() }
                    }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("清理海报与接口缓存", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(cacheStatus.ifBlank { "释放本地海报与分页缓存" }, color = CineDeckColors.TextMuted, fontSize = 10.5.sp)
                }
                Box(modifier = Modifier.darkroomChip(false).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text("一键清理", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) { onExpandQr(lanRemoteUrl) }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("手机扫码无线遥控 & 推源", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(lanRemoteUrl, color = CineDeckColors.AccentGold, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                }
                Box(modifier = Modifier.darkroomChip(true).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text("打开二维码", color = CineDeckColors.AccentGold, fontSize = 11.sp)
                }
            }
        }

        // 右栏：SOURCES & OTA · 片源池与云端更新
        Column(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxHeight()
                .darkroomPanel()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            var isBenchmarking by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("SOURCES & OTA · 片源与更新（${sites.size} 源）", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp), enabled = !isSyncing) {
                                scope.launch {
                                    isSyncing = true
                                    statusText = "正在从云端同步最新片源与全球直播源..."
                                    val res = if (urlInput.isBlank()) {
                                        repo.syncCloudDailySources(force = true)
                                    } else {
                                        repo.syncSubscription(urlInput)
                                    }
                                    IptvRepository.clearCache()
                                    onSaveIptvUrl(repo.iptvM3uUrl)
                                    sites = repo.getConfiguredSites()
                                    if (activeSiteKey == null || sites.none { it.key == activeSiteKey }) {
                                        activeSiteKey = sites.firstOrNull()?.key
                                    }
                                    statusText = res.fold(
                                        onSuccess = {
                                            onRefreshFeed()
                                            "更新完成：已同步 ${sites.size} 个点播源并刷新全球直播"
                                        },
                                        onFailure = { "同步失败：${it.message ?: "请检查网络"}" }
                                    )
                                    isSyncing = false
                                }
                            }
                            .darkroomButton(selected = true)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (isSyncing) "更新中..." else "↻ 更新并刷新源",
                            color = CineDeckColors.DeepNight,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp), enabled = !isBenchmarking) {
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
                            .darkroomChip(true)
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isBenchmarking) "测速中..." else "⚡ 全站测速", color = CineDeckColors.AccentGold, fontSize = 10.5.sp)
                    }
                }
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
            ) {
                items(sites) { site ->
                    val selected = site.key == activeSiteKey
                    val pingLabel = when {
                        !site.healthy -> "超时"
                        site.pingMs != null -> "${site.pingMs}ms"
                        else -> ""
                    }
                    val dotColor = when {
                        !site.healthy -> CineDeckColors.DarkroomRuby
                        (site.pingMs ?: 0) > 800 -> CineDeckColors.AccentAmber
                        else -> CineDeckColors.StatusHealthy
                    }
                    Row(
                        modifier = Modifier
                            .height(30.dp)
                            .tvFocusClickable(shape = RoundedCornerShape(5.dp)) {
                                activeSiteKey = site.key
                                repo.selectActiveSite(site.key)
                                statusText = "已切换主力站：${site.name}"
                                onRefreshFeed()
                            }
                            .darkroomChip(selected = selected)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                        Text(
                            if (pingLabel.isNotEmpty()) "${site.name} · $pingLabel" else site.name,
                            color = if (selected) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            Text(statusText, color = CineDeckColors.StatusHealthy, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)

            // OK影视风格可点击配置行（点击后弹出左侧二维码 + 右侧输入框 + 恢复默认/确定/取消 独立弹窗）
            var activeConfigDialog by remember { mutableStateOf<String?>(null) } // "vod" | "iptv" | "ota"
            var dialogDraftUrl by remember { mutableStateOf("") }

            // 1) 点播订阅配置行
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) {
                        dialogDraftUrl = urlInput
                        activeConfigDialog = "vod"
                    }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("点播订阅接口（TVBox / MoonTV）", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        urlInput.ifBlank { "内置 63 仓库云端测速池（点击扫码或输入自定义链接）" },
                        color = CineDeckColors.TextMuted,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(modifier = Modifier.darkroomChip(true).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text(if (isSyncing) "同步中..." else "扫码 / 配置", color = CineDeckColors.AccentGold, fontSize = 11.sp)
                }
            }

            // 2) 自定义直播源配置行
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusClickable(shape = rowShape, focusScale = 1.02f) {
                        dialogDraftUrl = iptvInput
                        activeConfigDialog = "iptv"
                    }
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("直播源接口（IPTV .m3u / .txt）", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        iptvInput.ifBlank { "内置 5 大直播预设源（点击扫码或输入自定义直播源）" },
                        color = CineDeckColors.TextMuted,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(modifier = Modifier.darkroomChip(false).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    Text("扫码 / 配置", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                }
            }

            // 3) 醒目琥珀边框 OTA 云端自动更新卡片
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(rowShape)
                    .background(Color(0x9914110F))
                    .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.55f), rowShape)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("云端自动更新（4 节点极速）", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("v${BuildConfig.VERSION_NAME}", color = CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
                Text(updateStatus, color = CineDeckColors.TextSecondary, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .tvFocusClickable(shape = rowShape, enabled = !isCheckingUpdate) {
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
                            }
                            .darkroomButton(selected = true),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isCheckingUpdate) "检查中..." else "立即检查更新", color = CineDeckColors.DeepNight, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        modifier = Modifier
                            .height(38.dp)
                            .tvFocusClickable(shape = rowShape) {
                                dialogDraftUrl = updateUrlInput
                                activeConfigDialog = "ota"
                            }
                            .darkroomChip(false)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("修改更新源", color = CineDeckColors.TextPrimary, fontSize = 11.5.sp)
                    }
                }
            }

            // 模仿 OK影视 经典左右双栏配置弹窗（左：高对比扫码推源二维码 | 右：局域网地址 + 输入框 + 恢复默认/确定/取消）
            activeConfigDialog?.let { dlgType ->
                val confirmFocus = remember(dlgType) { FocusRequester() }
                val dlgTitle = when (dlgType) {
                    "vod" -> "配置点播订阅接口"
                    "iptv" -> "配置自定义直播源"
                    else -> "配置云端更新源"
                }
                val dlgPlaceholder = when (dlgType) {
                    "vod" -> "https://...json（留空则使用内置云端片源池）"
                    "iptv" -> "https://...m3u / .txt（留空则恢复内置直播源）"
                    else -> "owner/repo 或 version.json 地址"
                }
                val qrTargetUrl = if (dlgType == "vod") lanUrl else lanRemoteUrl

                androidx.compose.ui.window.Dialog(
                    onDismissRequest = { activeConfigDialog = null }
                ) {
                    LaunchedEffect(dlgType) {
                        delay(60)
                        runCatching { confirmFocus.requestFocus() }
                    }
                    Row(
                        modifier = Modifier
                            .width(620.dp)
                            .darkroomPanel(shape = RoundedCornerShape(10.dp), elevated = true)
                            .padding(22.dp),
                        horizontalArrangement = Arrangement.spacedBy(22.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // 左侧：暖象牙底板高清二维码（客厅 4 米外手机一扫秒连）
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(CineDeckColors.TextPrimary)
                                .padding(10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            QrCodeImage(content = qrTargetUrl, size = 168.dp)
                        }

                        // 右侧：说明 + 局域网地址 + 输入框 + 三按钮（恢复默认 / 确定 / 取消）
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                dlgTitle,
                                color = CineDeckColors.TextPrimary,
                                fontSize = 17.sp,
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.Bold
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    "使用手机扫描左侧二维码，或浏览器访问地址推送：",
                                    color = CineDeckColors.TextSecondary,
                                    fontSize = 11.5.sp
                                )
                                Text(
                                    qrTargetUrl,
                                    color = CineDeckColors.AccentGold,
                                    fontSize = 12.5.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }

                            TvClickToEditTextField(
                                value = dialogDraftUrl,
                                onValueChange = { dialogDraftUrl = it },
                                placeholder = dlgPlaceholder,
                                placeholderFontSize = 11.sp,
                                imeAction = ImeAction.Done,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            dialogDraftUrl = when (dlgType) {
                                                "ota" -> BuildConfig.DEFAULT_UPDATE_URL
                                                else -> ""
                                            }
                                        }
                                        .darkroomChip(false),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("恢复默认", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .focusRequester(confirmFocus)
                                        .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val finalVal = dialogDraftUrl.trim()
                                            activeConfigDialog = null
                                            when (dlgType) {
                                                "vod" -> {
                                                    urlInput = finalVal
                                                    scope.launch {
                                                        isSyncing = true
                                                        statusText = "正在拉取并测速订阅源..."
                                                        val res = if (finalVal.isNotBlank()) repo.syncSubscription(finalVal) else repo.refreshFromLatestSavedUrl()
                                                        isSyncing = false
                                                        statusText = res.fold(
                                                            onSuccess = { count ->
                                                                sites = repo.getConfiguredSites()
                                                                onRefreshFeed()
                                                                "已载入 $count 个可用站点，片库已刷新"
                                                            },
                                                            onFailure = { err -> err.message ?: "拉取失败" }
                                                        )
                                                    }
                                                }
                                                "iptv" -> {
                                                    iptvInput = finalVal
                                                    onSaveIptvUrl(finalVal)
                                                    statusText = if (finalVal.isBlank()) "已恢复内置直播频道" else "已保存自定义直播源"
                                                }
                                                "ota" -> {
                                                    updateUrlInput = finalVal.ifBlank { BuildConfig.DEFAULT_UPDATE_URL }
                                                    repo.saveUpdateFeedUrl(updateUrlInput)
                                                    updateStatus = "已更新检查地址：$updateUrlInput"
                                                }
                                            }
                                        }
                                        .darkroomButton(selected = true),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("确定", color = CineDeckColors.DeepNight, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                        .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            activeConfigDialog = null
                                        }
                                        .darkroomChip(false),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("取消", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * TV 大屏专用“点击才呼出输入法”输入框：
 * - 遥控器方向键路过时只显示焦点框，绝不自动弹出虚拟键盘遮挡屏幕；
 * - 只有按「确认/OK」点击进入编辑态时，才真正聚焦 OutlinedTextField 并弹出输入法；
 * - 按键盘完成/搜索或按返回键自动收起输入法并回到焦点框。
 */
@Composable
private fun TvClickToEditTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    placeholderFontSize: TextUnit = 12.sp,
    imeAction: ImeAction = ImeAction.Done,
    onImeSubmit: (() -> Unit)? = null
) {
    var isEditing by remember { mutableStateOf(false) }
    var restoreBoxFocus by remember { mutableStateOf(false) }
    val boxFocusRequester = remember { FocusRequester() }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val shape = RoundedCornerShape(6.dp)

    if (!isEditing) {
        LaunchedEffect(restoreBoxFocus) {
            if (restoreBoxFocus) {
                delay(30)
                runCatching { boxFocusRequester.requestFocus() }
                restoreBoxFocus = false
            }
        }
        Row(
            modifier = modifier
                .height(50.dp)
                .focusRequester(boxFocusRequester)
                .tvFocusClickable(shape = shape, focusScale = 1.0f) { isEditing = true }
                .clip(shape)
                .background(CineDeckColors.DeepNight.copy(alpha = 0.65f))
                .border(1.dp, CineDeckColors.HairlineBorder, shape)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = value.ifBlank { placeholder },
                color = if (value.isBlank()) CineDeckColors.TextMuted else CineDeckColors.TextPrimary,
                fontSize = if (value.isBlank()) placeholderFontSize else 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "按确认输入",
                color = CineDeckColors.TextMuted.copy(alpha = 0.72f),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    } else {
        var hasEverFocused by remember { mutableStateOf(false) }
        BackHandler(enabled = true) {
            keyboardController?.hide()
            restoreBoxFocus = true
            isEditing = false
        }
        LaunchedEffect(Unit) {
            delay(40)
            runCatching { inputFocusRequester.requestFocus() }
            keyboardController?.show()
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder, color = CineDeckColors.TextMuted, fontSize = placeholderFontSize) },
            singleLine = true,
            shape = shape,
            keyboardOptions = KeyboardOptions(imeAction = imeAction),
            keyboardActions = KeyboardActions(
                onSearch = {
                    keyboardController?.hide()
                    restoreBoxFocus = true
                    isEditing = false
                    onImeSubmit?.invoke()
                },
                onDone = {
                    keyboardController?.hide()
                    restoreBoxFocus = true
                    isEditing = false
                    onImeSubmit?.invoke()
                }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = CineDeckColors.TextPrimary,
                unfocusedTextColor = CineDeckColors.TextPrimary,
                focusedBorderColor = CineDeckColors.AccentAmber,
                unfocusedBorderColor = CineDeckColors.HairlineBorder,
                cursorColor = CineDeckColors.AccentGold
            ),
            modifier = modifier
                .focusRequester(inputFocusRequester)
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        hasEverFocused = true
                    } else if (hasEverFocused) {
                        keyboardController?.hide()
                        isEditing = false
                    }
                }
        )
    }
}
