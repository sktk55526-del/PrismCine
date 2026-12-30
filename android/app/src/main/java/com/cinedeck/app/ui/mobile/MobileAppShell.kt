package com.cinedeck.app.ui.mobile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinedeck.app.BuildConfig
import com.cinedeck.app.R
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.IptvChannel
import com.cinedeck.app.bridge.IptvRepository
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.NetdiskProvider
import com.cinedeck.app.bridge.UiCategory
import com.cinedeck.app.bridge.UiEpisode
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.bridge.UiSiteStatus
import com.cinedeck.app.ui.cloud.MobileCloudDriveContent
import com.cinedeck.app.ui.cloud.PanAccountConfigDialog
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.CinePosterImage
import com.cinedeck.app.ui.theme.PosterImageLoader
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.darkroomChip
import com.cinedeck.app.ui.theme.darkroomPanel
import com.cinedeck.app.update.AppUpdater
import com.cinedeck.app.update.ReleaseUpdateInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class MobileTab(val label: String) {
    Home("首页"), Library("片库"), Live("直播"), Cloud("网盘"), Profile("我的"), Search("搜索")
}

private fun mobileGroupForCategory(name: String): String = when {
    name.contains("体育") || name.contains("足球") || name.contains("篮球") || name.contains("赛事") -> "体育"
    name.contains("短剧") || name.contains("爽剧") -> "短剧"
    name.contains("纪录") || name.contains("记录") -> "纪录片"
    name.contains("动漫") || name.contains("动画") || name.contains("番") -> "动漫"
    name.contains("综艺") -> "综艺"
    name.endsWith("片") || name.contains("电影") -> "电影"
    name.contains("剧") -> "剧集"
    else -> "其他"
}

private fun isMobileParentPlaceholder(name: String): Boolean {
    val n = name.trim()
    return n in setOf("电影", "电影片", "连续剧", "电视剧", "剧集", "综艺", "综艺片", "动漫", "动漫片")
}

private enum class ProfileSubTab(val label: String) {
    History("观看历史"), Favorites("我的收藏"), Settings("设置")
}

@Composable
fun MobileAppShell(
    repo: CineDeckRepository,
    isPlayerOpen: Boolean = false,
    onPlayMovie: (UiMovie, Int) -> Unit,
    onHomeReady: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeTab by remember { mutableStateOf(MobileTab.Home) }
    var profileSubTab by remember { mutableStateOf(ProfileSubTab.History) }
    var detailMovie by remember { mutableStateOf<UiMovie?>(null) }

    // 首页数据（豆瓣热门榜单 + 站内最新）
    var homeBoard by remember { mutableStateOf("豆瓣热门") }
    var siteLatestMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var homeMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }

    // 片库数据（与 TV 端一致：大类 + 细分小类 + 年份筛选 + 自动并发拉取子分类避免空父分类）
    var categories by remember { mutableStateOf<List<UiCategory>>(listOf(UiCategory(null, "全部"))) }
    var selectedGroup by remember { mutableStateOf("全部") }
    var selectedSubCategory by remember { mutableStateOf<String?>(null) }
    var selectedYear by remember { mutableStateOf("全部年份") }
    var libraryMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var libraryPage by remember { mutableIntStateOf(1) }
    var isLoadingMore by remember { mutableStateOf(false) }

    // 电视直播（5 大精选源一键切换）
    var iptvPresetId by remember {
        mutableStateOf(
            if (repo.iptvM3uUrl.isNotBlank()) "custom" else IptvRepository.getSelectedPresetId(context)
        )
    }
    var iptvLoading by remember { mutableStateOf(false) }
    var iptvChannels by remember { mutableStateOf<List<IptvChannel>>(IptvRepository.defaultChannels) }

    // 真全网搜索
    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }
    var searchHint by remember { mutableStateOf("输入片名或点击热搜词，一键全站搜片") }
    var searchHistory by remember { mutableStateOf(repo.getSearchHistory()) }

    // 真实历史与收藏
    var historyMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var favoriteMovies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }

    // 设置状态
    var sites by remember { mutableStateOf<List<UiSiteStatus>>(emptyList()) }
    var activeSiteKey by remember { mutableStateOf(repo.activeSiteKey) }
    var useExoPlayer by remember { mutableStateOf(repo.useExoPlayer) }
    var hwDecode by remember { mutableStateOf(repo.hwDecode) }
    var adFilterEnabled by remember { mutableStateOf(repo.adFilterEnabled) }

    fun reloadAllData() {
        selectedGroup = "全部"
        selectedSubCategory = null
        selectedYear = "全部年份"
        libraryPage = 1

        scope.launch {
            if (homeBoard != "站内最新") {
                val douban = repo.loadDoubanHot(homeBoard)
                if (douban.isNotEmpty()) {
                    homeMovies = douban
                    PosterImageLoader.prefetch(context, douban.map { it.posterUrl }, maxCount = 15)
                    onHomeReady()
                }
            }
        }
        scope.launch {
            val rawFeed = repo.loadHomeFeed(pages = 1).filter { mobileGroupForCategory(it.category) != "体育" }
            siteLatestMovies = rawFeed
            if (selectedGroup == "全部" && selectedSubCategory == null) {
                libraryMovies = rawFeed
                libraryPage = 1
            }
            if (homeMovies.isEmpty() || homeBoard == "站内最新") {
                homeMovies = rawFeed
                PosterImageLoader.prefetch(context, rawFeed.map { it.posterUrl }, maxCount = 15)
            }
            onHomeReady()
        }
        scope.launch {
            categories = repo.loadCategories()
        }
        scope.launch {
            historyMovies = repo.loadWatchHistory()
            favoriteMovies = repo.loadFavorites()
            sites = repo.getConfiguredSites()
            activeSiteKey = repo.activeSiteKey ?: sites.firstOrNull()?.key
        }
        scope.launch {
            iptvChannels = IptvRepository.loadChannels(repo.iptvM3uUrl, iptvPresetId)
        }
    }

    fun switchHomeBoard(board: String) {
        homeBoard = board
        scope.launch {
            if (board == "站内最新") {
                if (siteLatestMovies.isNotEmpty()) homeMovies = siteLatestMovies
            } else {
                val douban = repo.loadDoubanHot(board)
                if (douban.isNotEmpty()) homeMovies = douban
                else if (siteLatestMovies.isNotEmpty()) homeMovies = siteLatestMovies
            }
        }
    }

    fun triggerSearch(kw: String) {
        val cleaned = kw.trim()
        searchQuery = cleaned
        if (cleaned.isEmpty()) return
        repo.addSearchHistory(cleaned)
        searchHistory = repo.getSearchHistory()
        scope.launch {
            isSearching = true
            searchHint = "正在全站搜索中..."
            val start = System.currentTimeMillis()
            val hits = repo.searchAll(cleaned)
            val elapsed = System.currentTimeMillis() - start
            searchResults = hits
            searchHint = "找到 ${hits.size} 条结果 · 耗时 ${elapsed}ms"
            isSearching = false
        }
    }

    LaunchedEffect(Unit) {
        reloadAllData()
        repo.syncCloudDailySources(force = false).onSuccess {
            sites = repo.getConfiguredSites()
            activeSiteKey = repo.activeSiteKey ?: sites.firstOrNull()?.key
            if (categories.size <= 1) {
                categories = repo.loadCategories()
            }
        }
    }

    LaunchedEffect(activeTab, isPlayerOpen) {
        if (!isPlayerOpen) {
            if (activeTab == MobileTab.Home) {
                delay(250)
                historyMovies = repo.loadWatchHistory()
                favoriteMovies = repo.loadFavorites()
            } else if (activeTab == MobileTab.Library) {
                sites = repo.getConfiguredSites()
                activeSiteKey = repo.activeSiteKey ?: sites.firstOrNull()?.key
                if (categories.size <= 1) {
                    categories = repo.loadCategories()
                }
            }
        }
    }

    // 返回键：先退出详情页 -> 非首页回到首页
    BackHandler(enabled = !isPlayerOpen && (detailMovie != null || activeTab != MobileTab.Home)) {
        if (detailMovie != null) {
            detailMovie = null
            scope.launch {
                historyMovies = repo.loadWatchHistory()
                favoriteMovies = repo.loadFavorites()
            }
        } else if (activeTab != MobileTab.Home) {
            activeTab = MobileTab.Home
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF2B221B), Color(0xFF181411), CineDeckColors.DeepNight)
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val currentDetail = detailMovie
        if (currentDetail != null) {
            MobileDetailScreen(
                movie = currentDetail,
                repo = repo,
                isFavInitial = favoriteMovies.any { it.title == currentDetail.title },
                onBack = {
                    detailMovie = null
                    scope.launch {
                        historyMovies = repo.loadWatchHistory()
                        favoriteMovies = repo.loadFavorites()
                    }
                },
                onFavoriteChanged = {
                    scope.launch { favoriteMovies = repo.loadFavorites() }
                },
                onPlay = { m, ep -> onPlayMovie(m, ep) }
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 82.dp)
            ) {
                when (activeTab) {
                    MobileTab.Home -> MobileHomeContent(
                        homeBoard = homeBoard,
                        movies = homeMovies,
                        historyMovies = historyMovies,
                        onSelectBoard = { switchHomeBoard(it) },
                        onOpenDetail = { detailMovie = it },
                        onQuickPlay = { onPlayMovie(it, 1) },
                        onResumeHistory = { m -> onPlayMovie(m, m.episodeCount.coerceAtLeast(1)) }
                    )

                    MobileTab.Library -> {
                        val subCatsForGroup = remember(categories, selectedGroup) {
                            if (selectedGroup == "全部") emptyList()
                            else categories.filter { c ->
                                c.id != null &&
                                    mobileGroupForCategory(c.name) == selectedGroup &&
                                    !isMobileParentPlaceholder(c.name)
                            }
                        }
                        val filteredLibrary = remember(libraryMovies, selectedYear) {
                            when (selectedYear) {
                                "全部年份" -> libraryMovies
                                "更早" -> libraryMovies.filter { (it.year.toIntOrNull() ?: 9999) < 2023 }
                                else -> libraryMovies.filter { it.year.contains(selectedYear) }
                            }
                        }
                        MobileLibraryContent(
                            categories = categories,
                            selectedGroup = selectedGroup,
                            subCategories = subCatsForGroup,
                            selectedSubCategory = selectedSubCategory,
                            selectedYear = selectedYear,
                            movies = filteredLibrary,
                            isLoadingMore = isLoadingMore,
                            sites = sites,
                            activeSiteKey = activeSiteKey,
                            onSwitchSite = { key ->
                                activeSiteKey = key
                                repo.selectActiveSite(key)
                                reloadAllData()
                            },
                            onSelectGroup = { grp ->
                                selectedGroup = grp
                                selectedSubCategory = null
                                scope.launch {
                                    isLoadingMore = true
                                    libraryPage = 1
                                    val result = if (grp == "全部") {
                                        siteLatestMovies.ifEmpty { repo.loadHomeFeed(pages = 2) }
                                    } else {
                                        val subIds = categories.filter { c ->
                                            c.id != null && mobileGroupForCategory(c.name) == grp && !isMobileParentPlaceholder(c.name)
                                        }.mapNotNull { it.id }
                                        val fallbackIds = if (subIds.isEmpty()) {
                                            categories.filter { c -> c.id != null && mobileGroupForCategory(c.name) == grp }.mapNotNull { it.id }
                                        } else subIds
                                        repo.loadMultiCategoryPage(fallbackIds, 1)
                                    }
                                    libraryMovies = result.filter { mobileGroupForCategory(it.category) != "体育" }
                                    isLoadingMore = false
                                }
                            },
                            onSelectSubCategory = { cid ->
                                selectedSubCategory = cid
                                scope.launch {
                                    isLoadingMore = true
                                    libraryPage = 1
                                    val result = if (cid == null) {
                                        val subIds = subCatsForGroup.mapNotNull { it.id }
                                        if (subIds.isNotEmpty()) repo.loadMultiCategoryPage(subIds, 1)
                                        else repo.loadCategoryPage(null, 1)
                                    } else {
                                        repo.loadCategoryPage(cid, 1)
                                    }
                                    libraryMovies = result
                                    isLoadingMore = false
                                }
                            },
                            onSelectYear = { selectedYear = it },
                            onLoadMore = {
                                if (!isLoadingMore) {
                                    scope.launch {
                                        isLoadingMore = true
                                        val next = libraryPage + 1
                                        val more = when {
                                            selectedSubCategory != null -> repo.loadCategoryPage(selectedSubCategory, next)
                                            selectedGroup != "全部" -> {
                                                val subIds = subCatsForGroup.mapNotNull { it.id }
                                                if (subIds.isNotEmpty()) repo.loadMultiCategoryPage(subIds, next)
                                                else repo.loadCategoryPage(null, next)
                                            }
                                            else -> repo.loadCategoryPage(null, next)
                                        }
                                        if (more.isNotEmpty()) {
                                            val seen = libraryMovies.map { "${it.siteKey}_${it.id}" }.toSet()
                                            libraryMovies = libraryMovies + more.filter { "${it.siteKey}_${it.id}" !in seen }
                                            libraryPage = next
                                        }
                                        isLoadingMore = false
                                    }
                                }
                            },
                            onOpenDetail = { detailMovie = it },
                            onBackToHome = { activeTab = MobileTab.Home }
                        )
                    }

                    MobileTab.Live -> MobileLiveContent(
                        channels = iptvChannels,
                        selectedPresetId = iptvPresetId,
                        hasCustomUrl = repo.iptvM3uUrl.isNotBlank(),
                        isSwitching = iptvLoading,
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

                    MobileTab.Cloud -> MobileCloudDriveContent(
                        isPlayerOpen = isPlayerOpen,
                        onPlayMovie = onPlayMovie
                    )

                    MobileTab.Search -> MobileSearchContent(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it },
                        onSearch = { triggerSearch(it) },
                        results = searchResults,
                        isSearching = isSearching,
                        hint = searchHint,
                        history = searchHistory,
                        onClearHistory = {
                            repo.clearSearchHistory()
                            searchHistory = emptyList()
                        },
                        onOpenDetail = { detailMovie = it }
                    )

                    MobileTab.Profile -> MobileProfileContent(
                        subTab = profileSubTab,
                        onSubTabChange = {
                            profileSubTab = it
                            if (it == ProfileSubTab.History || it == ProfileSubTab.Favorites) {
                                scope.launch {
                                    historyMovies = repo.loadWatchHistory()
                                    favoriteMovies = repo.loadFavorites()
                                }
                            } else if (it == ProfileSubTab.Settings) {
                                sites = repo.getConfiguredSites()
                            }
                        },
                        historyMovies = historyMovies,
                        favoriteMovies = favoriteMovies,
                        repo = repo,
                        sites = sites,
                        activeSiteKey = activeSiteKey,
                        useExoPlayer = useExoPlayer,
                        hwDecode = hwDecode,
                        adFilterEnabled = adFilterEnabled,
                        onSelectSite = { key ->
                            activeSiteKey = key
                            repo.selectActiveSite(key)
                            reloadAllData()
                        },
                        onSitesUpdated = { sites = it },
                        onTogglePlayerCore = {
                            useExoPlayer = !useExoPlayer
                            repo.setUseExoPlayer(useExoPlayer)
                        },
                        onToggleHwDecode = {
                            hwDecode = !hwDecode
                            repo.savePreferences(hwDecode)
                        },
                        onToggleAdFilter = {
                            adFilterEnabled = !adFilterEnabled
                            repo.setAdFilter(adFilterEnabled)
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
                        onRefreshFeed = { reloadAllData() },
                        onOpenDetail = { detailMovie = it },
                        onResumeMovie = { m -> onPlayMovie(m, 1) }
                    )
                }
            }

            // 底部柯达暗房通栏导航条（彻底撤掉悬浮玻璃胶囊，顶部 1dp 胶片细线 + 琥珀下划线指示）
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(CineDeckColors.DeepNight)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(CineDeckColors.HairlineBorder)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf(MobileTab.Home, MobileTab.Library, MobileTab.Live, MobileTab.Cloud, MobileTab.Search, MobileTab.Profile).forEach { tab ->
                        val selected = activeTab == tab
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (selected) CineDeckColors.AccentAmber.copy(alpha = 0.14f)
                                    else Color.Transparent
                                )
                                .clickable {
                                    activeTab = tab
                                    if (tab == MobileTab.Profile) {
                                        scope.launch {
                                            historyMovies = repo.loadWatchHistory()
                                            favoriteMovies = repo.loadFavorites()
                                            sites = repo.getConfiguredSites()
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                tab.label,
                                color = if (selected) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            if (selected) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(22.dp)
                                        .height(2.5.dp)
                                        .background(CineDeckColors.AccentAmber)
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
private fun MobileHomeContent(
    homeBoard: String,
    movies: List<UiMovie>,
    historyMovies: List<UiMovie>,
    onSelectBoard: (String) -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onQuickPlay: (UiMovie) -> Unit,
    onResumeHistory: (UiMovie) -> Unit
) {
    val boards = remember { listOf("豆瓣热门", "豆瓣热剧", "豆瓣动漫", "豆瓣综艺", "站内最新") }
    val recentContinue = remember(historyMovies) { historyMovies.take(6) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize().padding(top = 10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(
                    painter = painterResource(R.drawable.ic_prism_mark),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp)
                )
                Text("PrismCine", color = CineDeckColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
            Text("v${BuildConfig.VERSION_NAME}", color = CineDeckColors.TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }

        // 榜单切换条
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(boards) { b ->
                val active = b == homeBoard
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .darkroomButton(selected = active)
                        .clickable { onSelectBoard(b) }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        b,
                        color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                    )
                }
            }
        }

        // 首页「继续观看」横卡（有观影记录时显示，点击直接续播）
        if (recentContinue.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "继续观看",
                    color = CineDeckColors.AccentGold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(recentContinue, key = { "mcw_${it.siteKey}_${it.id}" }) { item ->
                        val cwShape = RoundedCornerShape(10.dp)
                        val pct = item.progressPercent.coerceIn(0, 100)
                        Box(
                            modifier = Modifier
                                .width(178.dp)
                                .height(54.dp)
                                .clip(cwShape)
                                .background(CineDeckColors.FilmSurface)
                                .border(1.dp, CineDeckColors.HairlineBorder, cwShape)
                                .clickable { onResumeHistory(item) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(30.dp)
                                        .height(40.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(Color(item.accentHex))
                                ) {
                                    CinePosterImage(url = item.posterUrl, contentDescription = item.title, modifier = Modifier.fillMaxSize())
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = item.title,
                                        color = CineDeckColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val epNote = if (item.episodeCount > 1) "第${item.episodeCount}集 · " else ""
                                    val timeNote = item.lastTimeText.substringBefore("/").trim().ifBlank { "${pct}%" }
                                    Text(
                                        text = "▶ ${epNote}$timeNote",
                                        color = CineDeckColors.AccentGold,
                                        fontSize = 10.sp,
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

        // 顶部推荐卡片
        movies.firstOrNull()?.let { hero ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(156.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Brush.linearGradient(listOf(Color(hero.accentHex), Color(0xFF1E1814))))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(22.dp))
                    .clickable { onOpenDetail(hero) }
            ) {
                CinePosterImage(url = hero.posterUrl, contentDescription = hero.title, modifier = Modifier.fillMaxSize())
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.15f), Color.Black.copy(alpha = 0.78f))
                            )
                        )
                        .padding(14.dp),
                    contentAlignment = Alignment.BottomStart
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                        Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("${hero.quality} · ${hero.year}", color = Color(0xFFFFD166), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            Text(hero.title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(hero.description.ifBlank { hero.siteName }, color = Color.White.copy(alpha = 0.75f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .darkroomButton(selected = true)
                                .clickable { onQuickPlay(hero) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Outlined.PlayArrow, null, tint = CineDeckColors.DeepNight, modifier = Modifier.size(22.dp))
                        }
                    }
                }
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(movies) { m ->
                MobilePosterCard(movie = m, onClick = { onOpenDetail(m) })
            }
        }
    }
}

@Composable
private fun MobilePosterCard(movie: UiMovie, onClick: () -> Unit) {
    Column(
        modifier = Modifier.clickable(onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(14.dp))
                .background(Brush.linearGradient(listOf(Color(movie.accentHex), Color(0xFF1E1A17))))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(14.dp))
        ) {
            CinePosterImage(url = movie.posterUrl, contentDescription = movie.title, modifier = Modifier.fillMaxSize())
            if (movie.quality.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                ) {
                    Text(movie.quality, color = Color(0xFFFFD166), fontSize = 9.sp, maxLines = 1)
                }
            }
        }
        Text(movie.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MobileLibraryContent(
    categories: List<UiCategory>,
    selectedGroup: String,
    subCategories: List<UiCategory>,
    selectedSubCategory: String?,
    selectedYear: String,
    movies: List<UiMovie>,
    isLoadingMore: Boolean,
    sites: List<UiSiteStatus> = emptyList(),
    activeSiteKey: String? = null,
    onSwitchSite: (String) -> Unit = {},
    onSelectGroup: (String) -> Unit,
    onSelectSubCategory: (String?) -> Unit,
    onSelectYear: (String) -> Unit,
    onLoadMore: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onBackToHome: () -> Unit = {}
) {
    val gridState = rememberLazyGridState()
    val libraryScope = rememberCoroutineScope()
    BackHandler(enabled = true) {
        when {
            gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 24 -> {
                libraryScope.launch { gridState.animateScrollToItem(0) }
            }
            selectedYear != "全部年份" || selectedSubCategory != null || selectedGroup != "全部" -> {
                if (selectedYear != "全部年份") onSelectYear("全部年份")
                if (selectedSubCategory != null) onSelectSubCategory(null)
                if (selectedGroup != "全部") onSelectGroup("全部")
            }
            else -> onBackToHome()
        }
    }
    val majorGroups = remember(categories) {
        val available = categories.filter { it.id != null }.map { mobileGroupForCategory(it.name) }.toSet()
        listOf("全部") + listOf("电影", "剧集", "综艺", "动漫", "纪录片", "短剧").filter { it in available }
    }
    val years = remember { listOf("全部年份", "2026", "2025", "2024", "2023", "更早") }
    var showSitePicker by remember { mutableStateOf(false) }
    val activeSiteName = remember(sites, activeSiteKey) {
        sites.find { it.key == activeSiteKey }?.name ?: sites.firstOrNull()?.name ?: "换源"
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize().padding(top = 10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("全部片库", color = CineDeckColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .darkroomButton(false)
                    .clickable { showSitePicker = true }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("⇄ $activeSiteName", color = Color(0xFFFFD166), fontSize = 11.sp, maxLines = 1)
            }
        }
        if (showSitePicker) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { showSitePicker = false }) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .darkroomPanel(elevated = true)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("快捷切换片源（共 ${sites.size} 个）", color = CineDeckColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("关闭", color = CineDeckColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.clickable { showSitePicker = false })
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        items(sites) { site ->
                            val selected = site.key == activeSiteKey
                            Box(
                                modifier = Modifier
                                    .height(38.dp)
                                    .darkroomButton(selected = selected)
                                    .clickable {
                                        showSitePicker = false
                                        onSwitchSite(site.key)
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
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
        // 大类条（电影/剧集/综艺/动漫/纪录片/短剧，彻底跳过空父目录）
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(majorGroups) { grp ->
                val active = grp == selectedGroup
                Box(
                    modifier = Modifier
                        .height(32.dp)
                        .darkroomButton(selected = active)
                        .clickable { onSelectGroup(grp) }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(grp, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
        // 细分小类条
        if (subCategories.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    val active = selectedSubCategory == null
                    Box(
                        modifier = Modifier.height(28.dp).darkroomButton(selected = active).clickable { onSelectSubCategory(null) }.padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) { Text("全部$selectedGroup", color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary, fontSize = 11.sp) }
                }
                items(subCategories) { sub ->
                    val active = sub.id == selectedSubCategory
                    Box(
                        modifier = Modifier.height(28.dp).darkroomButton(selected = active).clickable { onSelectSubCategory(sub.id) }.padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) { Text(sub.name, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary, fontSize = 11.sp) }
                }
            }
        }
        // 年份筛选条
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(years) { y ->
                val active = y == selectedYear
                Box(
                    modifier = Modifier.height(26.dp).darkroomButton(selected = active).clickable { onSelectYear(y) }.padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) { Text(y, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextMuted, fontSize = 10.sp) }
            }
        }

        if (movies.isEmpty() && isLoadingMore) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("正在加载影片...", color = CineDeckColors.TextSecondary, fontSize = 13.sp)
            }
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                items(movies) { m ->
                    MobilePosterCard(movie = m, onClick = { onOpenDetail(m) })
                }
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(3) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .height(40.dp)
                            .darkroomButton(false)
                            .clickable(enabled = !isLoadingMore) { onLoadMore() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isLoadingMore) "加载中..." else "加载更多影片", color = Color(0xFFFFD166), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileLiveContent(
    channels: List<IptvChannel>,
    selectedPresetId: String,
    hasCustomUrl: Boolean,
    isSwitching: Boolean,
    onSelectPreset: (String) -> Unit,
    onPlayChannel: (List<IptvChannel>, Int) -> Unit
) {
    val context = LocalContext.current
    var favNames by remember { mutableStateOf(IptvRepository.getFavoriteChannelNames(context)) }
    var filterQuery by remember { mutableStateOf("") }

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
        if (q.isEmpty()) base else base.filter { it.name.contains(q, true) || it.group.contains(q, true) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize().padding(top = 10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(if (isSwitching) "切换直播源中..." else "电视直播", color = CineDeckColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            Text("${channels.size} 个频道", color = CineDeckColors.TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }

        // 5 套直播源一键切换
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(IptvRepository.builtInPresets) { preset ->
                val active = preset.id == selectedPresetId
                Box(
                    modifier = Modifier
                        .height(30.dp)
                        .darkroomButton(selected = active)
                        .clickable { onSelectPreset(preset.id) }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(preset.label, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary, fontSize = 11.sp)
                }
            }
            if (hasCustomUrl) {
                item {
                    val active = selectedPresetId == "custom"
                    Box(
                        modifier = Modifier
                            .height(30.dp)
                            .darkroomButton(selected = active)
                            .clickable { onSelectPreset("custom") }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("自定义直播源", color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextSecondary, fontSize = 11.sp)
                    }
                }
            }
        }

        OutlinedTextField(
            value = filterQuery,
            onValueChange = { filterQuery = it },
            placeholder = { Text("搜索频道名...", color = CineDeckColors.TextMuted, fontSize = 12.sp) },
            singleLine = true,
            shape = CircleShape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = CineDeckColors.TextPrimary,
                unfocusedTextColor = CineDeckColors.TextPrimary,
                focusedBorderColor = Color.White.copy(alpha = 0.7f),
                unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
                cursorColor = CineDeckColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(groups) { g ->
                val active = g == selectedGroup
                Box(
                    modifier = Modifier
                        .height(30.dp)
                        .darkroomButton(selected = active)
                        .clickable { selectedGroup = g }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(if (g == "常用收藏") "★ $g" else g, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp)
                }
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            itemsIndexed(visibleChannels) { idx, ch ->
                val isFav = ch.name in favNames
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel()
                        .clickable { onPlayChannel(visibleChannels, idx) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(ch.name, color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(ch.group, color = Color(0xFFFFD166), fontSize = 11.sp)
                    }
                    Text(
                        if (isFav) "★ 已藏" else "☆ 收藏",
                        color = if (isFav) Color(0xFFFBBF24) else CineDeckColors.TextMuted,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .clickable { favNames = IptvRepository.toggleFavoriteChannel(context, ch.name) }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileSearchContent(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    results: List<UiMovie>,
    isSearching: Boolean,
    hint: String,
    history: List<String>,
    onClearHistory: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit
) {
    val hotWords = remember { listOf("三体", "繁花", "庆余年", "沙丘", "葬送的芙莉莲", "流浪地球", "周星驰") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize().padding(top = 10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("搜索电影、剧集、动漫...", color = CineDeckColors.TextMuted, fontSize = 13.sp) },
                singleLine = true,
                shape = CircleShape,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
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
                    .darkroomButton(selected = true)
                    .clickable(enabled = !isSearching) { onSearch(query) }
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(if (isSearching) "..." else "搜索", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Text(hint, color = CineDeckColors.TextSecondary, fontSize = 12.sp)

        if (results.isEmpty() && !isSearching) {
            Text("热门搜索", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(hotWords) { kw ->
                    Box(
                        modifier = Modifier.height(32.dp).darkroomButton(false).clickable { onSearch(kw) }.padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) { Text(kw, color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                }
            }
            if (history.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("最近搜索", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                    Text("清空", color = CineDeckColors.TextMuted, fontSize = 11.sp, modifier = Modifier.clickable { onClearHistory() })
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(history) { kw ->
                        Box(
                            modifier = Modifier.height(30.dp).darkroomButton(false).clickable { onSearch(kw) }.padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(kw, color = CineDeckColors.TextSecondary, fontSize = 11.sp) }
                    }
                }
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            items(results) { m ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel()
                        .clickable { onOpenDetail(m) }
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .height(80.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF1E1A17))
                    ) {
                        CinePosterImage(url = m.posterUrl, contentDescription = m.title, modifier = Modifier.fillMaxSize())
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${m.year} · ${m.category} · ${m.quality}", color = Color(0xFFFFD166), fontSize = 11.sp)
                        Text(m.siteName, color = CineDeckColors.TextMuted, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileDetailScreen(
    movie: UiMovie,
    repo: CineDeckRepository,
    isFavInitial: Boolean,
    onBack: () -> Unit,
    onFavoriteChanged: () -> Unit,
    onPlay: (UiMovie, Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    var description by remember(movie.id) { mutableStateOf(movie.description) }
    var lines by remember(movie.id) { mutableStateOf(movie.preloadedLines) }
    var activeLineIdx by remember(movie.id) { mutableIntStateOf(0) }
    var isLoading by remember(movie.id) { mutableStateOf(true) }
    var isFav by remember(movie.id) { mutableStateOf(isFavInitial) }

    LaunchedEffect(movie.id) {
        isLoading = true
        val detail = repo.loadMovieDetail(movie)
        if (detail.description.isNotBlank()) description = detail.description
        if (detail.lines.isNotEmpty()) lines = detail.lines
        isLoading = false
        val cross = repo.loadCrossSiteLines(movie, lines)
        if (cross.isNotEmpty()) lines = cross
    }

    var reverseEpisodes by remember(movie.id) { mutableStateOf(false) }
    val activeLine = lines.getOrNull(activeLineIdx) ?: lines.firstOrNull()
    val episodes = activeLine?.episodes ?: emptyList()
    val latestEp = episodes.lastOrNull()
    val hasMultipleEpisodes = episodes.size > 1 && latestEp != null
    val displayedEpisodes = if (reverseEpisodes) episodes.asReversed() else episodes
    val episodeGroupSize = 50
    val episodeGroups = remember(displayedEpisodes) {
        if (displayedEpisodes.size > episodeGroupSize) displayedEpisodes.chunked(episodeGroupSize)
        else emptyList()
    }
    val epGridState = rememberLazyGridState()
    val safeEpGroup by remember(episodeGroups) {
        derivedStateOf {
            if (episodeGroups.isEmpty()) 0
            else (epGridState.firstVisibleItemIndex / episodeGroupSize).coerceIn(0, episodeGroups.lastIndex)
        }
    }
    LaunchedEffect(movie.id, activeLineIdx, reverseEpisodes) {
        epGridState.scrollToItem(0)
    }

    val detailContext = LocalContext.current
    var isSearchingPan4k by remember(movie.id) { mutableStateOf(false) }
    var pan4kTip by remember(movie.id) { mutableStateOf<String?>(null) }
    var prefetchedPanLines by remember(movie.id) {
        mutableStateOf(NetdiskPanRepository.getCachedPanPlayLines(movie.title).orEmpty())
    }
    var showPanCookieDialog by remember(movie.id) { mutableStateOf(false) }
    var panCookieNotice by remember(movie.id) { mutableStateOf<String?>(null) }
    var panCookieProvider by remember(movie.id) { mutableStateOf(NetdiskProvider.QUARK) }
    var pendingPanPlay by remember(movie.id) { mutableStateOf<(() -> Unit)?>(null) }

    // 进详情页 700ms 后后台静默预搜真 4K 网盘线：点击按钮 0ms 瞬切
    LaunchedEffect(movie.id) {
        if (movie.siteKey.startsWith("cloud_") || movie.siteKey == "iptv") return@LaunchedEffect
        if (prefetchedPanLines.isNotEmpty()) return@LaunchedEffect
        delay(700)
        val collected = mutableListOf<UiPlayLine>()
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

    fun orderedLinesForPlay(): List<UiPlayLine> {
        if (activeLineIdx !in lines.indices) return lines
        return listOf(lines[activeLineIdx]) + lines.filterIndexed { i, _ -> i != activeLineIdx }
    }

    fun playWithPanGuard(epIdx: Int) {
        val ordered = orderedLinesForPlay()
        val epUrl = ordered.firstOrNull()?.episodes?.find { it.index == epIdx }?.streamUrl
            ?: ordered.firstOrNull()?.episodes?.getOrNull((epIdx - 1).coerceAtLeast(0))?.streamUrl
        val missingProv = NetdiskPanRepository.requiredMissingCookieProvider(detailContext, epUrl)
        if (missingProv != null) {
            pendingPanPlay = { onPlay(movie.copy(preloadedLines = ordered), epIdx) }
            panCookieProvider = missingProv
            panCookieNotice = "播放 ${missingProv.label} 真 4K 原画前，请先填写 ${missingProv.label} ${missingProv.credentialName}（保存后自动起播）"
            showPanCookieDialog = true
        } else {
            onPlay(movie.copy(preloadedLines = ordered), epIdx)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(38.dp).darkroomButton(false).clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = CineDeckColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .darkroomButton(selected = isFav)
                    .clickable {
                        scope.launch {
                            isFav = repo.toggleFavorite(movie)
                            onFavoriteChanged()
                        }
                    }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(if (isFav) "★ 已收藏" else "☆ 加入收藏", color = if (isFav) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .width(104.dp)
                    .height(148.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF1E1A17))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
            ) {
                CinePosterImage(url = movie.posterUrl, contentDescription = movie.title, modifier = Modifier.fillMaxSize())
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(movie.title, color = CineDeckColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${movie.year} · ${movie.category} · ${movie.quality}", color = Color(0xFFFFD166), fontSize = 12.sp)
                Text(description.ifBlank { "暂无简介" }, color = CineDeckColors.TextSecondary, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .darkroomButton(selected = true)
                            .clickable {
                                playWithPanGuard(episodes.firstOrNull()?.index ?: 1)
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val firstLabel = episodes.firstOrNull()?.title
                        Text(
                            if (hasMultipleEpisodes && !firstLabel.isNullOrBlank()) "▶ $firstLabel" else "▶ 立即播放",
                            color = CineDeckColors.DeepNight,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (hasMultipleEpisodes && latestEp != null) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .darkroomChip(selected = true)
                                .clickable {
                                    playWithPanGuard(latestEp.index)
                                }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "最新 ${latestEp.title}",
                                color = CineDeckColors.AccentGold,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // 线路切换 + 一键追加「⚡ 真 4K 网盘线」
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("切换线路（共 ${lines.size} 条）", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
            Box(
                modifier = Modifier
                    .height(28.dp)
                    .darkroomButton(selected = true)
                    .clickable(enabled = !isSearchingPan4k) {
                        if (prefetchedPanLines.isNotEmpty()) {
                            val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                            lines = prefetchedPanLines + nonPan
                            activeLineIdx = 0
                            pan4kTip = "已秒切 ${prefetchedPanLines.size} 条真 4K 网盘线"
                        } else {
                            scope.launch {
                                isSearchingPan4k = true
                                pan4kTip = "极速搜夸克/UC 真 4K 网盘线…"
                                val streamed = mutableListOf<UiPlayLine>()
                                val (panLines, err) = NetdiskPanRepository.discoverPanPlayLines(
                                    context = detailContext,
                                    movieTitle = movie.title,
                                    onLineDiscovered = { line ->
                                        if (streamed.none { it.name == line.name }) {
                                            streamed.add(line)
                                            prefetchedPanLines = streamed.toList()
                                            val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                                            lines = streamed.toList() + nonPan
                                            if (streamed.size == 1) activeLineIdx = 0
                                            pan4kTip = "已就绪 ${streamed.size} 条真 4K 线"
                                        }
                                    }
                                )
                                isSearchingPan4k = false
                                if (panLines.isNotEmpty()) {
                                    prefetchedPanLines = panLines
                                    val nonPan = lines.filterNot { l -> l.episodes.any { NetdiskPanRepository.isPanStreamUrl(it.streamUrl) } }
                                    lines = panLines + nonPan
                                    if (streamed.isEmpty()) activeLineIdx = 0
                                    pan4kTip = "已找到 ${panLines.size} 条真 4K 网盘线"
                                } else if (streamed.isEmpty()) {
                                    pan4kTip = err ?: "暂未搜到该片 4K 网盘资源"
                                }
                            }
                        }
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    when {
                        isSearchingPan4k -> "极速搜 4K 中…"
                        prefetchedPanLines.isNotEmpty() -> "⚡ 真 4K · ${prefetchedPanLines.size}条就绪"
                        else -> "⚡ 真 4K 网盘线"
                    },
                    color = CineDeckColors.DeepNight,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        if (!pan4kTip.isNullOrBlank()) {
            Text(pan4kTip.orEmpty(), color = CineDeckColors.AccentGold, fontSize = 11.sp)
        }
        if (lines.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(lines) { idx, line ->
                    val active = idx == activeLineIdx
                    Box(
                        modifier = Modifier
                            .height(32.dp)
                            .darkroomButton(selected = active)
                            .clickable { activeLineIdx = idx }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "${line.name} (${line.episodes.size})",
                            color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // 选集网格
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                if (isLoading) "正在加载选集..." else "选集（共 ${episodes.size} 集）",
                color = CineDeckColors.TextSecondary,
                fontSize = 12.sp
            )
            if (hasMultipleEpisodes) {
                Box(
                    modifier = Modifier
                        .height(26.dp)
                        .darkroomChip(selected = reverseEpisodes)
                        .clickable { reverseEpisodes = !reverseEpisodes }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (reverseEpisodes) "⇅ 正序" else "⇅ 倒序",
                        color = if (reverseEpisodes) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
            }
        }
        if (episodeGroups.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                itemsIndexed(episodeGroups) { gIdx, chunk ->
                    val active = gIdx == safeEpGroup
                    val firstNum = chunk.firstOrNull()?.let { Regex("\\d+").find(it.title)?.value?.toIntOrNull() ?: it.index } ?: (gIdx * episodeGroupSize + 1)
                    val lastNum = chunk.lastOrNull()?.let { Regex("\\d+").find(it.title)?.value?.toIntOrNull() ?: it.index } ?: ((gIdx + 1) * episodeGroupSize)
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .darkroomChip(selected = active)
                            .clickable { scope.launch { epGridState.scrollToItem(gIdx * episodeGroupSize) } }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "$firstNum-$lastNum",
                            color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }
        }
        LazyVerticalGrid(
            state = epGridState,
            columns = GridCells.Fixed(4),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(displayedEpisodes, key = { it.index }) { ep ->
                Box(
                    modifier = Modifier
                        .height(38.dp)
                        .darkroomButton(false)
                        .clickable {
                            playWithPanGuard(ep.index)
                        }
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(ep.title, color = CineDeckColors.TextPrimary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }

    if (showPanCookieDialog) {
        PanAccountConfigDialog(
            isTv = false,
            lanRemoteUrl = "",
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

@Composable
private fun MobileProfileContent(
    subTab: ProfileSubTab,
    onSubTabChange: (ProfileSubTab) -> Unit,
    historyMovies: List<UiMovie>,
    favoriteMovies: List<UiMovie>,
    repo: CineDeckRepository,
    sites: List<UiSiteStatus>,
    activeSiteKey: String?,
    useExoPlayer: Boolean,
    hwDecode: Boolean,
    adFilterEnabled: Boolean,
    onSelectSite: (String) -> Unit,
    onSitesUpdated: (List<UiSiteStatus>) -> Unit,
    onTogglePlayerCore: () -> Unit,
    onToggleHwDecode: () -> Unit,
    onToggleAdFilter: () -> Unit,
    onSaveIptvUrl: (String) -> Unit,
    onRefreshFeed: () -> Unit,
    onOpenDetail: (UiMovie) -> Unit,
    onResumeMovie: (UiMovie) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var subUrlInput by remember { mutableStateOf(repo.subscriptionUrl) }
    var iptvInput by remember { mutableStateOf(repo.iptvM3uUrl) }
    var statusText by remember { mutableStateOf("") }
    var isSyncing by remember { mutableStateOf(false) }
    var isBenchmarking by remember { mutableStateOf(false) }
    var cacheMsg by remember { mutableStateOf("") }
    var updateInfo by remember { mutableStateOf<ReleaseUpdateInfo?>(null) }
    var updateStatus by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize().padding(top = 10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProfileSubTab.entries.forEach { tab ->
                val active = tab == subTab
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .darkroomButton(selected = active)
                        .clickable { onSubTabChange(tab) }
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(tab.label, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        when (subTab) {
            ProfileSubTab.History -> {
                if (historyMovies.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无观看记录，播放任意影片后会自动保存续播进度", color = CineDeckColors.TextMuted, fontSize = 12.sp)
                    }
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        items(historyMovies) { m ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .darkroomPanel()
                                    .clickable { onResumeMovie(m) }
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(m.lastTimeText.ifBlank { "点击继续观看" }, color = Color(0xFFFFD166), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                                Text("续播", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            ProfileSubTab.Favorites -> {
                if (favoriteMovies.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("暂无收藏，在影片详情页点击「加入收藏」即可保存到这里", color = CineDeckColors.TextMuted, fontSize = 12.sp)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(favoriteMovies) { m ->
                            MobilePosterCard(movie = m, onClick = { onOpenDetail(m) })
                        }
                    }
                }
            }

            ProfileSubTab.Settings -> {
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // TVBox 订阅与片源切换
                    Column(
                        modifier = Modifier.fillMaxWidth().darkroomPanel().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("TVBox 订阅与片源", color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        OutlinedTextField(
                            value = subUrlInput,
                            onValueChange = { subUrlInput = it },
                            placeholder = { Text("留空刷新内置源，或输入 https://...json", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                            singleLine = true,
                            shape = CircleShape,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = CineDeckColors.TextPrimary,
                                unfocusedTextColor = CineDeckColors.TextPrimary,
                                focusedBorderColor = Color.White.copy(alpha = 0.7f),
                                unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
                                cursorColor = CineDeckColors.TextPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                modifier = Modifier.weight(1f).height(38.dp).darkroomButton(selected = true).clickable(enabled = !isSyncing) {
                                    scope.launch {
                                        isSyncing = true
                                        val res = if (subUrlInput.isBlank()) repo.refreshFromLatestSavedUrl() else repo.syncSubscription(subUrlInput)
                                        IptvRepository.clearCache()
                                        onSaveIptvUrl(repo.iptvM3uUrl)
                                        isSyncing = false
                                        statusText = res.fold(
                                            onSuccess = { cnt ->
                                                onSitesUpdated(repo.getConfiguredSites())
                                                onRefreshFeed()
                                                "已更新 $cnt 个点播源并刷新全球直播"
                                            },
                                            onFailure = { it.message ?: "刷新失败" }
                                        )
                                    }
                                },
                                contentAlignment = Alignment.Center
                            ) { Text(if (isSyncing) "刷新中..." else "保存并刷新片源", color = CineDeckColors.DeepNight, fontSize = 12.sp, fontWeight = FontWeight.Medium) }
                            Box(
                                modifier = Modifier.height(38.dp).darkroomButton(false).clickable(enabled = !isBenchmarking) {
                                    scope.launch {
                                        isBenchmarking = true
                                        val tested = repo.benchmarkAllSites()
                                        if (tested.isNotEmpty()) {
                                            onSitesUpdated(tested)
                                            statusText = "测速完成：${tested.count { it.healthy }}/${tested.size} 可用"
                                        }
                                        isBenchmarking = false
                                    }
                                }.padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) { Text(if (isBenchmarking) "测速中..." else "⚡ 全站测速", color = Color(0xFFFFD166), fontSize = 11.sp) }
                        }
                        if (statusText.isNotBlank()) {
                            Text(statusText, color = CineDeckColors.StatusHealthy, fontSize = 11.sp)
                        }
                        Text("切换主力站（共 ${sites.size} 个）", color = CineDeckColors.TextSecondary, fontSize = 11.sp)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(sites) { site ->
                                val active = site.key == activeSiteKey
                                Box(
                                    modifier = Modifier.height(30.dp).darkroomButton(selected = active).clickable { onSelectSite(site.key) }.padding(horizontal = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val label = site.pingMs?.let { "${site.name} · ${it}ms" } ?: site.name
                                    Text(label, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp)
                                }
                            }
                        }
                    }

                    // 播放与外观设置
                    Column(
                        modifier = Modifier.fillMaxWidth().darkroomPanel().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text("播放器内核", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                                Text("ExoPlayer 极速原色 · IJK 兼容老格式", color = CineDeckColors.TextMuted, fontSize = 10.sp)
                            }
                            Box(
                                modifier = Modifier.height(32.dp).darkroomButton(selected = useExoPlayer).clickable { onTogglePlayerCore() }.padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) { Text(if (useExoPlayer) "ExoPlayer" else "IJKPlayer", color = if (useExoPlayer) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp) }
                        }
                        if (!useExoPlayer) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("IJK 硬件解码", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                                Box(
                                    modifier = Modifier.height(32.dp).darkroomButton(selected = hwDecode).clickable { onToggleHwDecode() }.padding(horizontal = 14.dp),
                                    contentAlignment = Alignment.Center
                                ) { Text(if (hwDecode) "已开启" else "已关闭", color = if (hwDecode) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp) }
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("M3U8 切片级去插播广告", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                            Box(
                                modifier = Modifier.height(32.dp).darkroomButton(selected = adFilterEnabled).clickable { onToggleAdFilter() }.padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) { Text(if (adFilterEnabled) "已开启" else "已关闭", color = if (adFilterEnabled) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = iptvInput,
                                onValueChange = { iptvInput = it },
                                placeholder = { Text("自定义直播源 (.m3u/.txt)", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                                singleLine = true,
                                shape = CircleShape,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = CineDeckColors.TextPrimary,
                                    unfocusedTextColor = CineDeckColors.TextPrimary,
                                    focusedBorderColor = Color.White.copy(alpha = 0.7f),
                                    unfocusedBorderColor = Color.White.copy(alpha = 0.2f),
                                    cursorColor = CineDeckColors.TextPrimary
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier.height(42.dp).darkroomButton(selected = true).clickable {
                                    onSaveIptvUrl(iptvInput)
                                    statusText = if (iptvInput.isBlank()) "已恢复内置直播源" else "已保存自定义直播源"
                                }.padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) { Text("保存", color = CineDeckColors.DeepNight, fontSize = 12.sp) }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                modifier = Modifier.weight(1f).height(36.dp).darkroomButton(false).clickable {
                                    scope.launch { cacheMsg = repo.clearAllCaches() }
                                },
                                contentAlignment = Alignment.Center
                            ) { Text(cacheMsg.ifBlank { "清理缓存" }, color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                            Box(
                                modifier = Modifier.weight(1f).height(36.dp).darkroomButton(selected = updateInfo != null).clickable {
                                    val info = updateInfo
                                    if (info != null) {
                                        if (updateStatus.contains("节点") || updateStatus.contains("下载中")) return@clickable
                                        scope.launch {
                                            updateStatus = "正在连接加速节点..."
                                            val dl = AppUpdater.downloadApk(
                                                context = context,
                                                apkUrl = info.apkUrl,
                                                onStatus = { st -> updateStatus = st },
                                                onProgress = { }
                                            )
                                            dl.onSuccess { file ->
                                                AppUpdater.triggerSystemInstall(context, file).fold(
                                                    onSuccess = { updateStatus = "已调起系统安装器" },
                                                    onFailure = { e -> updateStatus = e.message ?: "无法调起安装器" }
                                                )
                                            }.onFailure { updateStatus = it.message ?: "下载失败，请重试" }
                                        }
                                    } else {
                                        scope.launch {
                                            updateStatus = "检查更新中..."
                                            val res = AppUpdater.checkForUpdate(repo.updateFeedUrl)
                                            res.onSuccess { found ->
                                                if (found.versionCode > BuildConfig.VERSION_CODE || found.versionName != BuildConfig.VERSION_NAME) {
                                                    updateInfo = found
                                                    updateStatus = "发现新版本 v${found.versionName}，再点下载安装"
                                                } else {
                                                    updateStatus = "已是最新版 v${BuildConfig.VERSION_NAME}"
                                                }
                                            }.onFailure { updateStatus = it.message ?: "检查更新失败" }
                                        }
                                    }
                                },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (updateInfo != null) "安装 v${updateInfo?.versionName}" else "检查更新",
                                    color = if (updateInfo != null) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                    fontSize = 12.sp
                                )
                            }
                        }
                        if (updateStatus.isNotBlank()) {
                            Text(updateStatus, color = Color(0xFFFFD166), fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}
