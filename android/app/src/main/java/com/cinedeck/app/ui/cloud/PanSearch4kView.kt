package com.cinedeck.app.ui.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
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
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.CloudWatchProgress
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.NetdiskProvider
import com.cinedeck.app.bridge.PanAccountInfo
import com.cinedeck.app.bridge.PanCatalogItem
import com.cinedeck.app.bridge.PanQrPollState
import com.cinedeck.app.bridge.PanQrSession
import com.cinedeck.app.bridge.PanSearchResult
import com.cinedeck.app.bridge.PanShareFile
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.CinePosterImage
import com.cinedeck.app.ui.theme.QrCodeImage
import com.cinedeck.app.ui.theme.TvSharedClickToEditTextField
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.darkroomChip
import com.cinedeck.app.ui.theme.darkroomPanel
import com.cinedeck.app.ui.theme.tvFocusClickable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 保活状态容器：切换「全网盘搜 4K / Alist」子页签时保留海报墙分类、翻页数据与当前打开的 4K 详情页，不重复请求。
 */
class PanSearchSessionState {
    var selectedCategoryId by mutableStateOf(NetdiskPanRepository.catalogCategories.first().id)
    var catalogItems by mutableStateOf<List<PanCatalogItem>>(emptyList())
    var catalogPage by mutableIntStateOf(1)
    var hasLoadedCatalog by mutableStateOf(false)
    var lastOpenedPosterId by mutableStateOf<String?>(null)

    var query by mutableStateOf("")
    var activeMovie by mutableStateOf<PanCatalogItem?>(null)
    var searchResults by mutableStateOf<List<PanSearchResult>>(emptyList())
    var searchLatencyMs by mutableIntStateOf(0)
    var activeShareIdx by mutableIntStateOf(0)
    var shareTitle by mutableStateOf("")
    var shareStoken by mutableStateOf("")
    var dirStack by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var shareFiles by mutableStateOf<List<PanShareFile>>(emptyList())
}

/**
 * 4K 网盘点播片库 + 详情选集矩阵（与「片库 / 详情页」完全统一的视觉与遥控交互）：
 * - 第一层：5 列 4K 分类海报墙（热门电影 / 豆瓣高分 / 热播剧集 / 国产热剧 / 热门动漫 / 科幻大片 / 纪录片 / 热门综艺），支持无限翻页与搜片/粘贴分享链接
 * - 第二层：点击任意海报或搜索片名直接进入「4K 网盘详情页」，上方自动把盘搜结果排成「网盘 4K 线路」，下方自动展开为「5 列选集矩阵」，点集即秒转存真 4K 原画直连
 */
@Composable
fun PanSearch4kView(
    isTv: Boolean,
    isPlayerOpen: Boolean,
    lanRemoteUrl: String,
    sessionState: PanSearchSessionState = remember { PanSearchSessionState() },
    onPlayMovie: (UiMovie, Int) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedCategoryId by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.selectedCategoryId
                set(v) { sessionState.selectedCategoryId = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var catalogItems by remember(sessionState) {
        object : MutableState<List<PanCatalogItem>> {
            override var value: List<PanCatalogItem>
                get() = sessionState.catalogItems
                set(v) { sessionState.catalogItems = v }
            override fun component1() = value
            override fun component2(): (List<PanCatalogItem>) -> Unit = { value = it }
        }
    }
    var catalogPage by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.catalogPage
                set(v) { sessionState.catalogPage = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var isLoadingCatalog by remember { mutableStateOf(false) }
    var isLoadingMoreCatalog by remember { mutableStateOf(false) }
    var catalogError by remember { mutableStateOf<String?>(null) }

    var query by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.query
                set(v) { sessionState.query = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var activeMovie by remember(sessionState) {
        object : MutableState<PanCatalogItem?> {
            override var value: PanCatalogItem?
                get() = sessionState.activeMovie
                set(v) { sessionState.activeMovie = v }
            override fun component1() = value
            override fun component2(): (PanCatalogItem?) -> Unit = { value = it }
        }
    }
    var searchResults by remember(sessionState) {
        object : MutableState<List<PanSearchResult>> {
            override var value: List<PanSearchResult>
                get() = sessionState.searchResults
                set(v) { sessionState.searchResults = v }
            override fun component1() = value
            override fun component2(): (List<PanSearchResult>) -> Unit = { value = it }
        }
    }
    var searchLatencyMs by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.searchLatencyMs
                set(v) { sessionState.searchLatencyMs = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var activeShareIdx by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.activeShareIdx
                set(v) { sessionState.activeShareIdx = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var shareTitle by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.shareTitle
                set(v) { sessionState.shareTitle = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var shareStoken by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.shareStoken
                set(v) { sessionState.shareStoken = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var dirStack by remember(sessionState) {
        object : MutableState<List<Pair<String, String>>> {
            override var value: List<Pair<String, String>>
                get() = sessionState.dirStack
                set(v) { sessionState.dirStack = v }
            override fun component1() = value
            override fun component2(): (List<Pair<String, String>>) -> Unit = { value = it }
        }
    }
    var shareFiles by remember(sessionState) {
        object : MutableState<List<PanShareFile>> {
            override var value: List<PanShareFile>
                get() = sessionState.shareFiles
                set(v) { sessionState.shareFiles = v }
            override fun component1() = value
            override fun component2(): (List<PanShareFile>) -> Unit = { value = it }
        }
    }

    var isSearchingLines by remember { mutableStateOf(false) }
    var lineSearchError by remember { mutableStateOf<String?>(null) }
    var isLoadingShare by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf<String?>(null) }

    var configuredCount by remember { mutableIntStateOf(NetdiskPanRepository.configuredProviders(context).size) }
    var showAccountDialog by remember { mutableStateOf(false) }
    var accountDialogNotice by remember { mutableStateOf<String?>(null) }
    var accountDialogInitialProvider by remember { mutableStateOf(NetdiskProvider.QUARK) }
    var pendingPlayAfterCookie by remember { mutableStateOf<(() -> Unit)?>(null) }

    var catalogJob by remember { mutableStateOf<Job?>(null) }
    var detailJob by remember { mutableStateOf<Job?>(null) }
    var shareJob by remember { mutableStateOf<Job?>(null) }

    val catalogGridState = rememberLazyGridState()
    val restorePosterFocus = remember { FocusRequester() }
    var pendingRestorePosterFocus by remember { mutableStateOf(false) }

    val currentShare = searchResults.getOrNull(activeShareIdx)
    var panProgressMap by remember(currentShare?.provider?.id) {
        mutableStateOf(
            currentShare?.let {
                CloudDriveRepository.loadMountProgressMap(context, "pan_${it.provider.id}")
            } ?: emptyMap()
        )
    }

    // 播放结束返回详情页立刻刷新续播进度徽章
    LaunchedEffect(isPlayerOpen, currentShare?.provider?.id) {
        val share = currentShare
        if (!isPlayerOpen && share != null) {
            panProgressMap = CloudDriveRepository.loadMountProgressMap(context, "pan_${share.provider.id}")
        }
    }

    // 监听手机局域网推送来的网盘凭证，立刻刷新状态
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PushNetdiskCookie) {
                val prov = NetdiskProvider.fromId(cmd.providerId)
                NetdiskPanRepository.saveCookie(context, prov, cmd.cookie)
                configuredCount = NetdiskPanRepository.configuredProviders(context).size
                accountDialogNotice = "已收到手机推送的 ${prov.label} ${prov.credentialName}！"
            }
        }
    }

    fun loadCatalogCategory(catId: String) {
        val cat = NetdiskPanRepository.catalogCategories.firstOrNull { it.id == catId }
            ?: NetdiskPanRepository.catalogCategories.first()
        selectedCategoryId = cat.id
        catalogJob?.cancel()
        catalogJob = scope.launch {
            isLoadingCatalog = true
            isLoadingMoreCatalog = false
            catalogError = null
            catalogPage = 1
            val list = NetdiskPanRepository.loadPanCatalog(cat, page = 1)
            isLoadingCatalog = false
            if (list.isEmpty()) {
                catalogError = "4K 片单暂时加载失败，可直接用上方搜索框搜片名"
            } else {
                catalogItems = list
                runCatching { catalogGridState.scrollToItem(0) }
            }
        }
    }

    fun loadMoreCatalog() {
        if (isLoadingCatalog || isLoadingMoreCatalog) return
        val cat = NetdiskPanRepository.catalogCategories.firstOrNull { it.id == selectedCategoryId } ?: return
        val nextPage = catalogPage + 1
        scope.launch {
            isLoadingMoreCatalog = true
            val more = NetdiskPanRepository.loadPanCatalog(cat, page = nextPage)
            isLoadingMoreCatalog = false
            if (more.isNotEmpty()) {
                val existing = catalogItems.map { it.id }.toHashSet()
                val appended = more.filter { existing.add(it.id) }
                if (appended.isNotEmpty()) {
                    catalogItems = catalogItems + appended
                    catalogPage = nextPage
                }
            }
        }
    }

    fun openShareLevel(
        share: PanSearchResult,
        shareIdx: Int,
        pdirFid: String = "0",
        stoken: String = "",
        pushName: String? = null
    ) {
        activeShareIdx = shareIdx
        shareJob?.cancel()
        shareJob = scope.launch {
            isLoadingShare = true
            shareError = null
            val res = NetdiskPanRepository.browseShare(
                context = context,
                shareUrl = share.shareUrl,
                passcode = share.passcode,
                pdirFid = pdirFid,
                existingStoken = stoken,
                autoDescend = (pdirFid == "0")
            )
            isLoadingShare = false
            if (res.errorMessage != null) {
                shareError = res.errorMessage
                shareFiles = emptyList()
            } else {
                shareStoken = res.stoken
                if (pdirFid == "0") {
                    shareTitle = res.shareTitle.ifBlank { activeMovie?.title ?: share.title }
                    dirStack = listOf("0" to shareTitle)
                } else if (pushName != null) {
                    dirStack = dirStack + (pdirFid to pushName)
                }
                shareFiles = res.files
                panProgressMap = CloudDriveRepository.loadMountProgressMap(context, "pan_${share.provider.id}")
            }
        }
    }

    /** 进入某部影片的 4K 网盘点播详情页：自动盘搜线路 -> 自动找到第一条有视频的 4K 分享并展开选集 */
    fun openMovieDetail(item: PanCatalogItem, rawSearchText: String = item.title) {
        sessionState.lastOpenedPosterId = item.id
        activeMovie = item
        searchResults = emptyList()
        activeShareIdx = 0
        shareFiles = emptyList()
        dirStack = emptyList()
        shareStoken = ""
        shareTitle = item.title
        lineSearchError = null
        shareError = null

        shareJob?.cancel()
        detailJob?.cancel()
        detailJob = scope.launch {
            isSearchingLines = true
            val res = NetdiskPanRepository.searchNetdisk4k(
                context = context,
                keyword = rawSearchText,
                needPosters = item.posterUrl.isBlank(),
                fastMode = true
            )
            isSearchingLines = false
            searchLatencyMs = res.latencyMs
            if (res.errorMessage != null && res.results.isEmpty()) {
                lineSearchError = res.errorMessage
                return@launch
            }
            if (res.results.isEmpty()) {
                lineSearchError = "暂未搜到「${item.title}」的夸克/UC 4K 网盘资源，可换个关键词重试"
                return@launch
            }

            // 如果是从搜索框直接搜的片名，自动用豆瓣匹配到的官方海报补全左栏海报
            val matchedPoster = res.results.firstOrNull { it.posterUrl.isNotBlank() }?.posterUrl.orEmpty()
            if (item.posterUrl.isBlank() && matchedPoster.isNotBlank()) {
                activeMovie = item.copy(posterUrl = matchedPoster)
            }

            // 按片名相关度 + 已登录网盘优先 + 4K/杜比画质评分排序，让已登录且最清晰的线路排最前
            val loggedIn = NetdiskPanRepository.configuredProviders(context).toSet()
            val normTitle = item.title.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
            val sortedShares = res.results.sortedByDescending { r ->
                val nr = r.title.lowercase().replace(Regex("""[\s:：·\-—_()（）《》\[\]【】]"""), "")
                val bonus = if (normTitle.length >= 2 && nr.contains(normTitle)) 100 else 0
                val loginBonus = if (r.provider in loggedIn) 80 else 0
                val quality = when {
                    r.qualityBadge.startsWith("4K") -> 50
                    r.qualityBadge == "2K" -> 20
                    else -> 0
                }
                bonus + loginBonus + quality + if (r.provider == NetdiskProvider.QUARK) 5 else 0
            }
            searchResults = sortedShares

            // 并发竞速展开前 3 条分享：谁最快出可播视频（~0.3s）立刻上屏，告别串行慢等
            isLoadingShare = true
            val winner = NetdiskPanRepository.raceFirstPlayableShare(context, sortedShares, maxProbe = 3)
            isLoadingShare = false
            if (winner != null) {
                val (winIdx, br) = winner
                val winShare = sortedShares[winIdx]
                activeShareIdx = winIdx
                shareStoken = br.stoken
                shareTitle = br.shareTitle.ifBlank { item.title }
                dirStack = listOf("0" to shareTitle)
                shareFiles = br.files
                panProgressMap = CloudDriveRepository.loadMountProgressMap(context, "pan_${winShare.provider.id}")
            } else {
                activeShareIdx = 0
                shareError = "前 ${minOf(sortedShares.size, 3)} 条分享可能已失效，请点击上方其他网盘线路尝试"
            }
        }
    }

    fun submitSearchOrShareLink(raw: String) {
        val clean = raw.trim()
        if (clean.isBlank()) return
        query = clean
        val isDirectLink = NetdiskProvider.detectFromUrl(clean) != null
        val displayTitle = if (isDirectLink) {
            "网盘直达 · ${NetdiskPanRepository.extractPwdId(clean).ifBlank { "4K" }}"
        } else {
            clean
        }
        val synthetic = PanCatalogItem(
            id = "search_$clean",
            title = displayTitle,
            posterUrl = "",
            rate = if (isDirectLink) "直链导入" else "4K 盘搜",
            categoryLabel = "全网盘搜",
            accentHex = 0xFFD47234L
        )
        openMovieDetail(synthetic, rawSearchText = clean)
    }

    fun playShareFileWithCookieGuard(file: PanShareFile) {
        val doPlay = {
            val (movie, startEp) = NetdiskPanRepository.buildPlayableMovie(
                shareTitle = activeMovie?.title ?: shareTitle,
                posterUrl = activeMovie?.posterUrl ?: currentShare?.posterUrl.orEmpty(),
                allFiles = shareFiles,
                clicked = file
            )
            onPlayMovie(movie, startEp)
        }
        val cookieNow = NetdiskPanRepository.getCookie(context, file.provider)
        if (cookieNow.isBlank()) {
            pendingPlayAfterCookie = doPlay
            accountDialogInitialProvider = file.provider
            accountDialogNotice = "播放 ${file.provider.label} 真 4K 原画前，请先配置 ${file.provider.label} ${file.provider.credentialName}（手机扫码 10 秒完成，配完自动起播）"
            showAccountDialog = true
        } else {
            doPlay()
        }
    }

    // 首次进入自动拉取「热门电影」4K 海报墙，切回子页签不重刷
    LaunchedEffect(Unit) {
        if (!sessionState.hasLoadedCatalog && catalogItems.isEmpty()) {
            sessionState.hasLoadedCatalog = true
            loadCatalogCategory(selectedCategoryId)
        }
    }

    // 从详情页返回海报墙后，把 TV 金框精准归还给刚才点进来的那张海报
    LaunchedEffect(activeMovie, pendingRestorePosterFocus) {
        if (isTv && activeMovie == null && pendingRestorePosterFocus) {
            delay(80)
            runCatching { restorePosterFocus.requestFocus() }
            pendingRestorePosterFocus = false
        }
    }

    // 触底自动翻页加载更多 4K 影片
    val shouldLoadMoreCatalog by remember(isLoadingCatalog, isLoadingMoreCatalog, activeMovie) {
        derivedStateOf {
            if (activeMovie != null || isLoadingCatalog || isLoadingMoreCatalog) false
            else {
                val total = catalogGridState.layoutInfo.totalItemsCount
                val lastVisible = catalogGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                total > 0 && lastVisible >= total - 10
            }
        }
    }
    LaunchedEffect(shouldLoadMoreCatalog) {
        if (shouldLoadMoreCatalog) loadMoreCatalog()
    }

    // 返回键：详情页先退子目录 -> 退回海报墙（恢复焦点）
    BackHandler(enabled = !isPlayerOpen && !showAccountDialog && activeMovie != null) {
        if (dirStack.size > 1 && currentShare != null) {
            val prev = dirStack.dropLast(1)
            dirStack = prev
            openShareLevel(currentShare, activeShareIdx, pdirFid = prev.last().first, stoken = shareStoken)
        } else {
            activeMovie = null
            pendingRestorePosterFocus = true
        }
    }

    val openedMovie = activeMovie
    if (openedMovie == null) {
        // ==================== 视图 1：4K 网盘海报墙片库（与「片库」完全同风格） ====================
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 8.dp)
        ) {
            // 1) 顶部搜索框 + 账号配置状态
            val searchField: @Composable (Modifier) -> Unit = { mod ->
                if (isTv) {
                    TvSharedClickToEditTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = "搜全网 4K 片名，或粘贴夸克 / UC / 阿里 / 115 / 123 分享链接…",
                        imeAction = ImeAction.Search,
                        onImeSubmit = { submitSearchOrShareLink(query) },
                        modifier = mod
                    )
                } else {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = {
                            Text(
                                "搜全网 4K 片名，或粘贴五大网盘分享链接…",
                                color = CineDeckColors.TextMuted,
                                fontSize = 12.5.sp
                            )
                        },
                        singleLine = true,
                        modifier = mod,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = CineDeckColors.TextPrimary,
                            unfocusedTextColor = CineDeckColors.TextPrimary,
                            focusedBorderColor = CineDeckColors.AccentAmber,
                            unfocusedBorderColor = CineDeckColors.HairlineBorder,
                            cursorColor = CineDeckColors.AccentAmber
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { submitSearchOrShareLink(query) })
                    )
                }
            }

            if (isTv) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel(elevated = true)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        tint = CineDeckColors.AccentAmber,
                        modifier = Modifier.size(18.dp)
                    )
                    searchField(Modifier.weight(1f))
                    PanActionBtn(label = "搜 4K", highlighted = true, isTv = true) {
                        submitSearchOrShareLink(query)
                    }
                    PanActionBtn(
                        label = if (configuredCount > 0) "网盘已登录 ($configuredCount)" else "配置网盘账号",
                        highlighted = configuredCount == 0,
                        statusGreen = configuredCount > 0,
                        isTv = true
                    ) {
                        pendingPlayAfterCookie = null
                        accountDialogNotice = null
                        accountDialogInitialProvider = NetdiskProvider.QUARK
                        showAccountDialog = true
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel(elevated = true)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            tint = CineDeckColors.AccentAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        searchField(Modifier.weight(1f))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PanActionBtn(label = "搜 4K", highlighted = true, isTv = false) {
                            submitSearchOrShareLink(query)
                        }
                        PanActionBtn(
                            label = if (configuredCount > 0) "网盘已登录 ($configuredCount)" else "配置网盘账号",
                            highlighted = configuredCount == 0,
                            statusGreen = configuredCount > 0,
                            isTv = false
                        ) {
                            pendingPlayAfterCookie = null
                            accountDialogNotice = null
                            accountDialogInitialProvider = NetdiskProvider.QUARK
                            showAccountDialog = true
                        }
                    }
                }
            }

            // 2) 分类条（与「片库」风格完全一致）
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LazyRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(NetdiskPanRepository.catalogCategories, key = { it.id }) { cat ->
                        val active = cat.id == selectedCategoryId
                        val mod = if (isTv) {
                            Modifier.tvFocusClickable(shape = RoundedCornerShape(5.dp), focusScale = 1.04f) {
                                loadCatalogCategory(cat.id)
                            }
                        } else {
                            Modifier.clickable { loadCatalogCategory(cat.id) }
                        }
                        Box(
                            modifier = mod
                                .darkroomChip(selected = active)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = cat.label,
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
                if (isTv && catalogItems.isNotEmpty()) {
                    Text(
                        text = "${catalogItems.size} 部 · 点击直达 4K",
                        color = CineDeckColors.TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            // 3) 5 列（TV）/ 3 列（手机）4K 海报墙
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoadingCatalog -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                color = CineDeckColors.AccentAmber,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(30.dp)
                            )
                            Text("正在加载 4K 网盘海报片库…", color = CineDeckColors.TextSecondary, fontSize = 13.sp)
                        }
                    }

                    catalogError != null && catalogItems.isEmpty() -> {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 480.dp)
                                .darkroomPanel(elevated = true)
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(catalogError.orEmpty(), color = CineDeckColors.TextSecondary, fontSize = 13.sp)
                            PanActionBtn("重试加载片库", highlighted = true, isTv = isTv) {
                                loadCatalogCategory(selectedCategoryId)
                            }
                        }
                    }

                    else -> {
                        LazyVerticalGrid(
                            state = catalogGridState,
                            columns = GridCells.Fixed(if (isTv) 5 else 3),
                            horizontalArrangement = Arrangement.spacedBy(if (isTv) 12.dp else 9.dp),
                            verticalArrangement = Arrangement.spacedBy(if (isTv) 12.dp else 10.dp),
                            contentPadding = PaddingValues(
                                start = 4.dp,
                                end = 4.dp,
                                top = 4.dp,
                                bottom = if (isTv) 18.dp else 72.dp
                            ),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(catalogItems, key = { _, it -> it.id }) { idx, item ->
                                val isRestoreTarget = item.id == sessionState.lastOpenedPosterId
                                PanPosterCard(
                                    item = item,
                                    index = idx,
                                    isTv = isTv,
                                    focusRequester = if (isRestoreTarget) restorePosterFocus else null,
                                    onClick = { openMovieDetail(item) }
                                )
                            }
                        }
                    }
                }
            }
        }
    } else {
        // ==================== 视图 2：点播式 4K 网盘详情页（左档案卡 · 右线路 + 5 列选集矩阵） ====================
        PanVodDetailView(
            movie = openedMovie,
            isTv = isTv,
            hasCookie = configuredCount > 0,
            isSearchingLines = isSearchingLines,
            lineSearchError = lineSearchError,
            searchLatencyMs = searchLatencyMs,
            shares = searchResults,
            activeShareIdx = activeShareIdx,
            isLoadingShare = isLoadingShare,
            shareError = shareError,
            shareTitle = shareTitle,
            dirStack = dirStack,
            shareFiles = shareFiles,
            progressMap = panProgressMap,
            onBackToWall = {
                activeMovie = null
                pendingRestorePosterFocus = true
            },
            onRetrySearch = { openMovieDetail(openedMovie) },
            onSelectShare = { idx ->
                val target = searchResults.getOrNull(idx) ?: return@PanVodDetailView
                openShareLevel(target, idx, pdirFid = "0", stoken = "")
            },
            onEnterDir = { dir ->
                val cur = currentShare ?: return@PanVodDetailView
                openShareLevel(cur, activeShareIdx, pdirFid = dir.fid, stoken = shareStoken, pushName = dir.fileName)
            },
            onPopDir = {
                val cur = currentShare ?: return@PanVodDetailView
                if (dirStack.size > 1) {
                    val prev = dirStack.dropLast(1)
                    dirStack = prev
                    openShareLevel(cur, activeShareIdx, pdirFid = prev.last().first, stoken = shareStoken)
                }
            },
            onOpenCookieConfig = {
                pendingPlayAfterCookie = null
                accountDialogNotice = null
                accountDialogInitialProvider = currentShare?.provider ?: NetdiskProvider.QUARK
                showAccountDialog = true
            },
            onPlayFile = { file -> playShareFileWithCookieGuard(file) }
        )
    }

    if (showAccountDialog) {
        PanAccountConfigDialog(
            isTv = isTv,
            lanRemoteUrl = lanRemoteUrl,
            notice = accountDialogNotice,
            initialProvider = accountDialogInitialProvider,
            onDismiss = {
                showAccountDialog = false
                pendingPlayAfterCookie = null
            },
            onSaved = {
                configuredCount = NetdiskPanRepository.configuredProviders(context).size
                showAccountDialog = false
                val nextPlay = pendingPlayAfterCookie
                pendingPlayAfterCookie = null
                nextPlay?.invoke()
            }
        )
    }
}

@Composable
private fun PanPosterCard(
    item: PanCatalogItem,
    index: Int,
    isTv: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit
) {
    val cardShape = RoundedCornerShape(8.dp)
    val mod = if (isTv) {
        Modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .tvFocusClickable(shape = cardShape, focusScale = 1.04f, borderWidth = 2.dp, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Column(
        modifier = Modifier
            .height(if (isTv) 222.dp else 186.dp)
            .then(mod)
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
            // 左上胶片编号（与片库一致）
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
            // 右上 4K 网盘徽章
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(CineDeckColors.DarkroomRuby.copy(alpha = 0.9f))
                    .padding(horizontal = 5.dp, vertical = 1.5.dp)
            ) {
                Text(
                    text = "4K",
                    color = Color.White,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(CineDeckColors.FilmSurface)
                .padding(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Text(
                text = item.title,
                color = CineDeckColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "★ ${item.rate} · ${item.categoryLabel}",
                color = CineDeckColors.TextSecondary,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PanVodDetailView(
    movie: PanCatalogItem,
    isTv: Boolean,
    hasCookie: Boolean,
    isSearchingLines: Boolean,
    lineSearchError: String?,
    searchLatencyMs: Int,
    shares: List<PanSearchResult>,
    activeShareIdx: Int,
    isLoadingShare: Boolean,
    shareError: String?,
    shareTitle: String,
    dirStack: List<Pair<String, String>>,
    shareFiles: List<PanShareFile>,
    progressMap: Map<String, CloudWatchProgress>,
    onBackToWall: () -> Unit,
    onRetrySearch: () -> Unit,
    onSelectShare: (Int) -> Unit,
    onEnterDir: (PanShareFile) -> Unit,
    onPopDir: () -> Unit,
    onOpenCookieConfig: () -> Unit,
    onPlayFile: (PanShareFile) -> Unit
) {
    val backBtnFocus = remember { FocusRequester() }
    val playBtnFocus = remember { FocusRequester() }
    val epGridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()

    var reverseEpisodes by remember(movie.id, activeShareIdx) { mutableStateOf(false) }

    val dirs = remember(shareFiles) { shareFiles.filter { it.isDir } }
    val videos = remember(shareFiles) { shareFiles.filter { it.isVideo } }
    val subStems = remember(shareFiles) {
        shareFiles.filter { it.isSubtitle }.map { it.fileName.substringBeforeLast('.').lowercase() }.toSet()
    }
    val displayedVideos = remember(videos, reverseEpisodes) {
        if (reverseEpisodes) videos.asReversed() else videos
    }

    // 找到最近看过的一集作为主按钮快捷续播目标
    val resumeTarget = remember(videos, progressMap) {
        videos
            .mapNotNull { f -> progressMap["/${f.pwdId}/${f.fid}"]?.takeIf { it.posSec >= 10L }?.let { f to it } }
            .maxByOrNull { it.second.updatedAt }
            ?.first
    }
    val primaryTargetVideo = resumeTarget ?: videos.firstOrNull()

    val epGroupSize = 50
    val epGroups = remember(displayedVideos) {
        if (displayedVideos.size > epGroupSize) displayedVideos.chunked(epGroupSize) else emptyList()
    }
    val safeGroup by remember(epGroups) {
        derivedStateOf {
            if (epGroups.isEmpty()) 0
            else (epGridState.firstVisibleItemIndex / epGroupSize).coerceIn(0, epGroups.lastIndex)
        }
    }

    LaunchedEffect(movie.id) {
        if (isTv) {
            delay(80)
            runCatching { backBtnFocus.requestFocus() }
        }
    }
    LaunchedEffect(movie.id, primaryTargetVideo != null) {
        if (isTv && primaryTargetVideo != null) {
            delay(80)
            runCatching { playBtnFocus.requestFocus() }
        }
    }

    val activeShare = shares.getOrNull(activeShareIdx)

    if (isTv) {
        // 柯达 35mm 左右双栏 4K 详情页（与普通点播详情页 1:1 统一）
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
            // 左栏（36%）：返回条 + 官方海报 + 影片元信息 + 立即播/配置 Cookie
            Column(
                modifier = Modifier
                    .weight(0.36f)
                    .fillMaxHeight()
                    .darkroomPanel()
                    .padding(14.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                                .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onBackToWall() }
                                .darkroomChip(false)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("← 返回片库", color = CineDeckColors.TextPrimary, fontSize = 11.5.sp)
                        }
                        Text(
                            text = "4K PAN · ${activeShare?.provider?.label ?: "夸克/UC"}",
                            color = CineDeckColors.AccentGold,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .width(104.dp)
                                .height(148.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Brush.linearGradient(listOf(Color(movie.accentHex), CineDeckColors.FilmSurface)))
                                .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                        ) {
                            CinePosterImage(
                                url = movie.posterUrl,
                                contentDescription = movie.title,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(5.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(CineDeckColors.DarkroomRuby)
                                    .padding(horizontal = 4.dp, vertical = 1.dp)
                            ) {
                                Text("4K", color = Color.White, fontSize = 8.5.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = movie.title,
                                color = CineDeckColors.TextPrimary,
                                fontSize = 20.sp,
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.Bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "★ ${movie.rate} · ${movie.categoryLabel}",
                                color = CineDeckColors.AccentGold,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = when {
                                    isSearchingLines -> "正在聚合全网 4K 线路…"
                                    isLoadingShare -> "正在展开选集…"
                                    videos.isNotEmpty() -> "共 ${videos.size} 集 · ${searchLatencyMs}ms"
                                    else -> "共 ${shares.size} 条网盘线路"
                                },
                                color = CineDeckColors.TextSecondary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = if (hasCookie) "● 网盘已登录 · 真4K原画秒播" else "○ 未配置 Cookie（点下方扫码）",
                                color = if (hasCookie) CineDeckColors.StatusHealthy else CineDeckColors.AccentAmber,
                                fontSize = 10.5.sp
                            )
                        }
                    }

                    Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("CURRENT SHARE · 当前网盘源", color = CineDeckColors.TextMuted, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                        Text(
                            text = activeShare?.title ?: shareTitle.ifBlank { movie.title },
                            color = CineDeckColors.TextSecondary,
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // 底部主操作按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1.25f)
                            .height(40.dp)
                            .focusRequester(playBtnFocus)
                            .focusProperties { up = backBtnFocus }
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp), enabled = primaryTargetVideo != null) {
                                primaryTargetVideo?.let { onPlayFile(it) }
                            }
                            .darkroomButton(selected = primaryTargetVideo != null)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val playLbl = when {
                            resumeTarget != null -> "▶ 续播 ${shortEpisodeLabel(resumeTarget, videos.indexOf(resumeTarget))}"
                            primaryTargetVideo != null -> "▶ 播 ${shortEpisodeLabel(primaryTargetVideo, 0)}"
                            else -> "▶ 等待展开"
                        }
                        Text(
                            text = playLbl,
                            color = if (primaryTargetVideo != null) CineDeckColors.DeepNight else CineDeckColors.TextMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(0.95f)
                            .height(40.dp)
                            .focusProperties { up = backBtnFocus }
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { onOpenCookieConfig() }
                            .darkroomChip(selected = !hasCookie)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (hasCookie) "账号配置" else "扫码填 Cookie",
                            color = if (hasCookie) CineDeckColors.TextPrimary else CineDeckColors.AccentGold,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }

            // 右栏（64%）：顶部网盘 4K 线路条 + 可选子目录条 + 5 列选集矩阵
            Column(
                modifier = Modifier
                    .weight(0.64f)
                    .fillMaxHeight()
                    .darkroomPanel()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 1) 线路区
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isSearchingLines) "PLAY LINES · 正在全网搜 4K 线路…" else "PLAY LINES · 网盘 4K 线路（共 ${shares.size} 条）",
                        color = CineDeckColors.AccentGold,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text("左右切源 · 失效秒换", color = CineDeckColors.TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }

                if (shares.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) {
                        itemsIndexed(shares) { idx, sh ->
                            val active = idx == activeShareIdx
                            val provShort = sh.provider.shortLabel
                            val dotColor = providerDotColor(sh.provider)
                            val q = sh.qualityBadge.ifBlank { "原画" }
                            Row(
                                modifier = Modifier
                                    .height(32.dp)
                                    .then(if (idx == 0) Modifier.focusProperties { left = backBtnFocus } else Modifier)
                                    .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onSelectShare(idx) }
                                    .darkroomChip(selected = active)
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                )
                                Text(
                                    text = "$provShort·$q·线${idx + 1}",
                                    color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

                // 2) 子目录条（多季合集/分类文件夹时出现，方便秒进对应季）
                if (dirStack.size > 1 || dirs.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (dirStack.size > 1) {
                            item {
                                PanActionBtn("← 上级目录", isTv = true) { onPopDir() }
                            }
                        }
                        items(dirs, key = { it.fid }) { d ->
                            Box(
                                modifier = Modifier
                                    .tvFocusClickable(shape = RoundedCornerShape(5.dp)) { onEnterDir(d) }
                                    .darkroomChip(false)
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = "📁 ${d.fileName}",
                                    color = CineDeckColors.AccentGold,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // 3) 选集矩阵标题 + 倒序
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "EPISODES · 选集矩阵（${videos.size} 集）",
                        color = CineDeckColors.AccentGold,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    if (videos.size > 1) {
                        Box(
                            modifier = Modifier
                                .height(26.dp)
                                .tvFocusClickable(shape = RoundedCornerShape(4.dp)) { reverseEpisodes = !reverseEpisodes }
                                .darkroomChip(selected = reverseEpisodes)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (reverseEpisodes) "⇅ 正序" else "⇅ 倒序",
                                color = if (reverseEpisodes) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                }

                // 分段跳转条（1-50 / 51-100 ...）
                if (epGroups.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(epGroups) { gIdx, chunk ->
                            val active = gIdx == safeGroup
                            val startNum = gIdx * epGroupSize + 1
                            val endNum = startNum + chunk.size - 1
                            Box(
                                modifier = Modifier
                                    .height(28.dp)
                                    .tvFocusClickable(shape = RoundedCornerShape(4.dp)) {
                                        scope.launch { epGridState.scrollToItem(gIdx * epGroupSize) }
                                    }
                                    .darkroomChip(selected = active)
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "$startNum-$endNum",
                                    color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }

                // 4) 选集主网格区
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        isSearchingLines || isLoadingShare -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    color = CineDeckColors.AccentAmber,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(28.dp)
                                )
                                Text(
                                    text = if (isSearchingLines) "正在全网匹配 4K 夸克/UC 线路…" else "正在展开网盘选集…",
                                    color = CineDeckColors.TextSecondary,
                                    fontSize = 12.5.sp
                                )
                            }
                        }

                        lineSearchError != null -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(lineSearchError, color = CineDeckColors.TextSecondary, fontSize = 13.sp)
                                PanActionBtn("重新搜 4K 线路", highlighted = true, isTv = true) { onRetrySearch() }
                            }
                        }

                        shareError != null -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(shareError, color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                                if (activeShareIdx + 1 < shares.size) {
                                    PanActionBtn("自动切下一条 4K 线路", highlighted = true, isTv = true) {
                                        onSelectShare(activeShareIdx + 1)
                                    }
                                }
                            }
                        }

                        displayedVideos.isEmpty() -> {
                            Column(
                                modifier = Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = if (dirs.isNotEmpty()) "请点击上方子文件夹进入对应季/合集" else "该线路暂无可播视频，请切换上方其他线路",
                                    color = CineDeckColors.TextSecondary,
                                    fontSize = 13.sp
                                )
                            }
                        }

                        else -> {
                            val cols = if (displayedVideos.size <= 3) displayedVideos.size.coerceAtLeast(1) else 5
                            LazyVerticalGrid(
                                state = epGridState,
                                columns = GridCells.Fixed(cols),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(4.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                itemsIndexed(displayedVideos, key = { _, f -> f.fid }) { idx, file ->
                                    val origIdx = if (reverseEpisodes) videos.lastIndex - idx else idx
                                    val prog = progressMap["/${file.pwdId}/${file.fid}"]
                                    val hasSub = subStems.contains(file.fileName.substringBeforeLast('.').lowercase()) ||
                                        (videos.size == 1 && subStems.isNotEmpty())
                                    PanEpisodeCell(
                                        file = file,
                                        displayIdx = origIdx,
                                        totalCount = videos.size,
                                        progress = prog,
                                        hasSub = hasSub,
                                        isTv = true,
                                        onClick = { onPlayFile(file) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        // ==================== 手机端竖屏点播详情页 ====================
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                PanActionBtn("← 返回片库", isTv = false) { onBackToWall() }
                PanActionBtn(
                    label = if (hasCookie) "网盘已登录" else "配置 Cookie",
                    highlighted = !hasCookie,
                    statusGreen = hasCookie,
                    isTv = false
                ) { onOpenCookieConfig() }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .darkroomPanel()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .width(82.dp)
                        .height(116.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Brush.linearGradient(listOf(Color(movie.accentHex), CineDeckColors.FilmSurface)))
                ) {
                    CinePosterImage(url = movie.posterUrl, contentDescription = movie.title, modifier = Modifier.fillMaxSize())
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(movie.title, color = CineDeckColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("★ ${movie.rate} · ${movie.categoryLabel} · ${shares.size} 条 4K 线路", color = CineDeckColors.AccentGold, fontSize = 11.5.sp)
                    PanActionBtn(
                        label = when {
                            resumeTarget != null -> "▶ 续播 ${shortEpisodeLabel(resumeTarget, videos.indexOf(resumeTarget))}"
                            primaryTargetVideo != null -> "▶ 立即播真 4K"
                            else -> "正在展开线路…"
                        },
                        highlighted = primaryTargetVideo != null,
                        isTv = false,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        primaryTargetVideo?.let { onPlayFile(it) }
                    }
                }
            }

            if (shares.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    itemsIndexed(shares) { idx, sh ->
                        val active = idx == activeShareIdx
                        val provShort = sh.provider.shortLabel
                        Box(
                            modifier = Modifier
                                .darkroomChip(selected = active)
                                .clickable { onSelectShare(idx) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "$provShort·${sh.qualityBadge.ifBlank { "原画" }}·线${idx + 1}",
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 11.5.sp
                            )
                        }
                    }
                }
            }

            if (dirStack.size > 1 || dirs.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (dirStack.size > 1) {
                        item { PanActionBtn("← 上级", isTv = false) { onPopDir() } }
                    }
                    items(dirs, key = { it.fid }) { d ->
                        Box(
                            modifier = Modifier
                                .darkroomChip(false)
                                .clickable { onEnterDir(d) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("📁 ${d.fileName}", color = CineDeckColors.AccentGold, fontSize = 11.5.sp, maxLines = 1)
                        }
                    }
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isSearchingLines || isLoadingShare -> {
                        CircularProgressIndicator(
                            color = CineDeckColors.AccentAmber,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.align(Alignment.Center).size(28.dp)
                        )
                    }

                    lineSearchError != null -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(lineSearchError, color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                            PanActionBtn("重试", highlighted = true, isTv = false) { onRetrySearch() }
                        }
                    }

                    shareError != null -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(shareError, color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                            if (activeShareIdx + 1 < shares.size) {
                                PanActionBtn("切换下一条线路", highlighted = true, isTv = false) { onSelectShare(activeShareIdx + 1) }
                            }
                        }
                    }

                    displayedVideos.isEmpty() -> {
                        Text(
                            text = if (dirs.isNotEmpty()) "请点击上方子文件夹进入" else "该线路暂无可播视频，请切换其他线路",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 12.5.sp,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }

                    else -> {
                        LazyVerticalGrid(
                            state = epGridState,
                            columns = GridCells.Fixed(if (displayedVideos.size <= 2) displayedVideos.size.coerceAtLeast(1) else 3),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 72.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(displayedVideos, key = { _, f -> f.fid }) { idx, file ->
                                val origIdx = if (reverseEpisodes) videos.lastIndex - idx else idx
                                val prog = progressMap["/${file.pwdId}/${file.fid}"]
                                val hasSub = subStems.contains(file.fileName.substringBeforeLast('.').lowercase()) ||
                                    (videos.size == 1 && subStems.isNotEmpty())
                                PanEpisodeCell(
                                    file = file,
                                    displayIdx = origIdx,
                                    totalCount = videos.size,
                                    progress = prog,
                                    hasSub = hasSub,
                                    isTv = false,
                                    onClick = { onPlayFile(file) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val EP_NUMBER_RE = Regex("""(?:S\d+E|EP|E|第)(\d{1,4})""", RegexOption.IGNORE_CASE)

private fun shortEpisodeLabel(file: PanShareFile, fallbackIdx: Int): String {
    val m = EP_NUMBER_RE.find(file.fileName)
    if (m != null) {
        val num = m.groupValues[1].toIntOrNull()
        if (num != null) return "第${num.toString().padStart(2, '0')}集"
    }
    return CloudDriveRepository.cleanDisplayTitle(file.fileName).ifBlank { "第${fallbackIdx + 1}集" }
}

@Composable
private fun PanEpisodeCell(
    file: PanShareFile,
    displayIdx: Int,
    totalCount: Int,
    progress: CloudWatchProgress?,
    hasSub: Boolean,
    isTv: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(6.dp)
    val clickMod = if (isTv) {
        Modifier.tvFocusClickable(shape = shape, focusScale = 1.03f, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    val label = if (totalCount == 1) CloudDriveRepository.cleanDisplayTitle(file.fileName) else shortEpisodeLabel(file, displayIdx)
    val quality = file.qualityBadge
    val progText = progress?.takeIf { it.posSec >= 10L }?.let {
        val pct = it.percent
        when {
            pct >= 95 -> "已看完"
            pct > 0 -> "续播 $pct%"
            else -> "${it.posSec / 60}m"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(clickMod)
            .darkroomChip(selected = progText != null && progText != "已看完")
            .padding(horizontal = 8.dp, vertical = if (isTv) 8.dp else 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = label,
            color = CineDeckColors.TextPrimary,
            fontSize = if (isTv) 12.sp else 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (quality.isNotBlank()) {
                Text(
                    text = quality,
                    color = if (quality.startsWith("4K")) Color(0xFFFF8A80) else CineDeckColors.AccentGold,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (hasSub) {
                Text("字幕", color = CineDeckColors.StatusHealthy, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
            }
            if (progText != null) {
                Text(progText, color = CineDeckColors.AccentAmber, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            } else if (file.sizeText.isNotBlank()) {
                Text(file.sizeText, color = CineDeckColors.TextMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun PanActionBtn(
    label: String,
    highlighted: Boolean = false,
    statusGreen: Boolean = false,
    isTv: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(6.dp)
    val clickMod = if (isTv) {
        Modifier.tvFocusClickable(shape = shape, focusScale = 1.04f, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Row(
        modifier = modifier
            .then(clickMod)
            .darkroomButton(selected = highlighted)
            .padding(horizontal = if (isTv) 12.dp else 10.dp, vertical = if (isTv) 8.dp else 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (statusGreen) {
            Box(
                modifier = Modifier
                    .padding(end = 5.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(CineDeckColors.StatusHealthy)
            )
        }
        Text(
            text = label,
            color = if (highlighted) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
            fontSize = if (isTv) 12.5.sp else 12.sp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun providerDotColor(provider: NetdiskProvider): Color = when (provider) {
    NetdiskProvider.QUARK -> Color(0xFF60A5FA)
    NetdiskProvider.UC -> CineDeckColors.AccentAmber
    NetdiskProvider.ALIYUN -> Color(0xFFA78BFA)
    NetdiskProvider.PAN115 -> Color(0xFF34D399)
    NetdiskProvider.PAN123 -> Color(0xFF38BDF8)
}

@Composable
fun PanAccountConfigDialog(
    isTv: Boolean,
    lanRemoteUrl: String,
    notice: String?,
    initialProvider: NetdiskProvider = NetdiskProvider.QUARK,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val primaryFocus = remember { FocusRequester() }

    var selectedProvider by remember { mutableStateOf(initialProvider) }
    val credMap = remember {
        mutableStateMapOf<NetdiskProvider, String>().apply {
            NetdiskProvider.entries.forEach { p ->
                put(p, NetdiskPanRepository.getCookie(context, p))
            }
        }
    }
    var pansouUrl by remember { mutableStateOf(NetdiskPanRepository.getPanSouBaseUrl(context)) }
    var preferTranscode by remember { mutableStateOf(NetdiskPanRepository.getPreferTranscode(context)) }
    var showRaw by remember { mutableStateOf(false) }

    // 官方 App 直接扫码登录状态（默认开启：夸克 / UC / 阿里云盘 / 115 自动出官方登录码并轮询）
    var useManualMode by remember { mutableStateOf(!initialProvider.supportsDirectQr) }
    var qrRefreshTick by remember { mutableIntStateOf(0) }
    var qrLoading by remember { mutableStateOf(false) }
    var qrSession by remember { mutableStateOf<PanQrSession?>(null) }
    var qrPollState by remember { mutableStateOf(PanQrPollState.WAITING) }
    var qrStatusText by remember { mutableStateOf("") }

    var verifying by remember { mutableStateOf(false) }
    var verifyInfo by remember { mutableStateOf<PanAccountInfo?>(null) }

    LaunchedEffect(Unit) {
        delay(80)
        runCatching { primaryFocus.requestFocus() }
    }

    // 切换网盘或点「刷新二维码」时，自动向对应网盘申请官方 App 登录二维码并开始后台轮询
    LaunchedEffect(selectedProvider, useManualMode, qrRefreshTick) {
        if (!selectedProvider.supportsDirectQr || useManualMode) {
            qrSession = null
            qrLoading = false
            return@LaunchedEffect
        }
        qrLoading = true
        qrSession = null
        qrPollState = PanQrPollState.WAITING
        qrStatusText = "正在向 ${selectedProvider.label} 申请官方扫码登录二维码…"

        val created = NetdiskPanRepository.createQrLoginSession(selectedProvider)
        qrLoading = false
        val session = created.getOrNull()
        if (session == null) {
            qrPollState = PanQrPollState.ERROR
            qrStatusText = created.exceptionOrNull()?.message ?: "二维码申请失败，请点刷新或切手动输入"
            return@LaunchedEffect
        }
        qrSession = session
        qrStatusText = "请打开手机「${selectedProvider.label} App」扫一扫直接登录"

        // 轮询扫码状态（最多 90 次约 3 分钟；切网盘或关窗自动取消协程）
        for (i in 0 until 90) {
            delay(2000L)
            val poll = NetdiskPanRepository.pollQrLogin(session)
            qrPollState = poll.state
            if (poll.message.isNotBlank()) qrStatusText = poll.message
            when (poll.state) {
                PanQrPollState.CONFIRMED -> {
                    credMap[selectedProvider] = poll.credential
                    NetdiskPanRepository.saveCookie(context, selectedProvider, poll.credential)
                    NetdiskPanRepository.savePanSouBaseUrl(context, pansouUrl)
                    NetdiskPanRepository.setPreferTranscode(context, preferTranscode)
                    verifyInfo = PanAccountInfo(true, poll.nickname, poll.message)
                    delay(900L)
                    onSaved()
                    return@LaunchedEffect
                }
                PanQrPollState.EXPIRED, PanQrPollState.ERROR -> return@LaunchedEffect
                else -> Unit
            }
        }
        qrPollState = PanQrPollState.EXPIRED
        qrStatusText = "二维码已超时，请点击「刷新二维码」"
    }

    // 弹窗打开期间，收到手机局域网推送的任意五大网盘凭证自动切过去校验 -> 通过自动保存生效并关窗
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PushNetdiskCookie) {
                val prov = NetdiskProvider.fromId(cmd.providerId)
                selectedProvider = prov
                credMap[prov] = cmd.cookie
                verifying = true
                val res = NetdiskPanRepository.verifyAccount(prov, cmd.cookie)
                verifyInfo = res
                verifying = false
                if (res.ok) {
                    NetdiskPanRepository.saveCookie(context, prov, cmd.cookie)
                    NetdiskPanRepository.savePanSouBaseUrl(context, pansouUrl)
                    NetdiskPanRepository.setPreferTranscode(context, preferTranscode)
                    delay(700)
                    onSaved()
                }
            }
        }
    }

    val activeCred = credMap[selectedProvider].orEmpty()
    val showDirectQr = selectedProvider.supportsDirectQr && !useManualMode

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = if (isTv) 740.dp else 440.dp)
                .fillMaxWidth(if (isTv) 0.82f else 0.94f)
                .heightIn(max = if (isTv) 650.dp else 740.dp)
                .darkroomPanel(elevated = true, borderColor = CineDeckColors.AccentAmber.copy(alpha = 0.65f))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "五大网盘 4K 扫码登录与账号配置",
                color = CineDeckColors.AccentGold,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold
            )

            if (!notice.isNullOrBlank()) {
                Text(
                    text = notice,
                    color = CineDeckColors.AccentAmber,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // 五大网盘切换标签条（已登录的网盘亮绿点；点哪一个直接出哪一个的官方扫码登录二维码！）
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(NetdiskProvider.entries) { prov ->
                    val sel = prov == selectedProvider
                    val configured = credMap[prov].orEmpty().isNotBlank()
                    val shape = RoundedCornerShape(6.dp)
                    val clickMod = if (isTv) {
                        Modifier.tvFocusClickable(shape = shape, focusScale = 1.04f) {
                            selectedProvider = prov
                            useManualMode = !prov.supportsDirectQr
                            verifyInfo = null
                        }
                    } else {
                        Modifier.clickable {
                            selectedProvider = prov
                            useManualMode = !prov.supportsDirectQr
                            verifyInfo = null
                        }
                    }
                    Row(
                        modifier = clickMod
                            .darkroomChip(selected = sel)
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (configured) CineDeckColors.StatusHealthy else providerDotColor(prov).copy(alpha = 0.5f))
                        )
                        Text(
                            text = prov.label,
                            color = if (sel) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }

            if (showDirectQr) {
                // ==================== 模式 A：官方 App 直接扫码登录（免复制 Cookie / Token！） ====================
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isTv) 136.dp else 120.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.White)
                            .padding(6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val s = qrSession
                        when {
                            qrLoading -> CircularProgressIndicator(
                                color = CineDeckColors.AccentAmber,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(30.dp)
                            )
                            s != null -> QrCodeImage(
                                content = s.qrContent,
                                size = if (isTv) 124.dp else 108.dp
                            )
                            else -> Text(
                                text = "点右侧\n刷新",
                                color = CineDeckColors.DeepNight,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "打开「${selectedProvider.label} App」直接扫码登录",
                                color = CineDeckColors.TextPrimary,
                                fontSize = if (isTv) 14.sp else 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            if (activeCred.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(CineDeckColors.StatusHealthy.copy(alpha = 0.2f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text("已登录", color = CineDeckColors.StatusHealthy, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        val statusColor = when (qrPollState) {
                            PanQrPollState.CONFIRMED -> CineDeckColors.StatusHealthy
                            PanQrPollState.SCANNED -> CineDeckColors.AccentAmber
                            PanQrPollState.EXPIRED, PanQrPollState.ERROR -> Color(0xFFFF8A80)
                            PanQrPollState.WAITING -> CineDeckColors.TextSecondary
                        }
                        Text(
                            text = qrStatusText.ifBlank { "无需复制 Cookie，扫码确认后自动获取凭证并生效。" },
                            color = statusColor,
                            fontSize = 12.sp,
                            fontWeight = if (qrPollState == PanQrPollState.SCANNED || qrPollState == PanQrPollState.CONFIRMED) FontWeight.SemiBold else FontWeight.Normal
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PanActionBtn("刷新二维码", isTv = isTv) { qrRefreshTick++ }
                            PanActionBtn("改用手动 / 局域网粘贴", isTv = isTv) { useManualMode = true }
                        }
                    }
                }
            } else {
                // ==================== 模式 B：手动输入 / 局域网手机推送（适用于 123 云盘或高级用户） ====================
                if (isTv && lanRemoteUrl.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .darkroomPanel()
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        QrCodeImage(content = "$lanRemoteUrl#pan", size = 84.dp)
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "手机扫此码打开局域网推送页（免遥控器打字）",
                                color = CineDeckColors.TextPrimary,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "同一 Wi-Fi 打开 $lanRemoteUrl，选择「${selectedProvider.label}」填好 ${selectedProvider.credentialName} 一键推送。",
                                color = CineDeckColors.TextSecondary,
                                fontSize = 11.sp
                            )
                            if (selectedProvider.supportsDirectQr) {
                                PanActionBtn("← 切回 ${selectedProvider.shortLabel} App 直接扫码", isTv = true) {
                                    useManualMode = false
                                }
                            }
                        }
                    }
                } else if (selectedProvider.supportsDirectQr) {
                    PanActionBtn("← 切回 ${selectedProvider.shortLabel} App 直接扫码登录", isTv = isTv) {
                        useManualMode = false
                    }
                }

                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = CineDeckColors.TextPrimary,
                    unfocusedTextColor = CineDeckColors.TextPrimary,
                    focusedBorderColor = CineDeckColors.AccentAmber,
                    unfocusedBorderColor = CineDeckColors.HairlineBorder,
                    focusedLabelColor = CineDeckColors.AccentGold,
                    unfocusedLabelColor = CineDeckColors.TextMuted,
                    cursorColor = CineDeckColors.AccentAmber
                )

                if (isTv) {
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(
                            text = "${selectedProvider.label} ${selectedProvider.credentialName}（${selectedProvider.credentialHint}）",
                            color = CineDeckColors.TextMuted,
                            fontSize = 11.5.sp
                        )
                        TvSharedClickToEditTextField(
                            value = activeCred,
                            onValueChange = { credMap[selectedProvider] = it; verifyInfo = null },
                            placeholder = "按确认手动输入，或用上方手机扫码推送",
                            maskText = !showRaw,
                            visualTransformation = if (showRaw) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("盘搜聚合 API 地址（默认已内置公益聚合）", color = CineDeckColors.TextMuted, fontSize = 11.5.sp)
                        TvSharedClickToEditTextField(
                            value = pansouUrl,
                            onValueChange = { pansouUrl = it },
                            placeholder = "https://so.252035.xyz",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = activeCred,
                        onValueChange = { credMap[selectedProvider] = it; verifyInfo = null },
                        label = { Text("${selectedProvider.label} ${selectedProvider.credentialName}") },
                        placeholder = { Text(selectedProvider.credentialHint, color = CineDeckColors.TextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        visualTransformation = if (showRaw) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            Box(
                                modifier = Modifier
                                    .clickable { showRaw = !showRaw }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = if (showRaw) "隐藏" else "显示",
                                    color = CineDeckColors.AccentAmber,
                                    fontSize = 11.5.sp
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = fieldColors
                    )

                    OutlinedTextField(
                        value = pansouUrl,
                        onValueChange = { pansouUrl = it },
                        label = { Text("盘搜聚合 API 地址（默认已内置公益聚合）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = fieldColors
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("拉流策略：", color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                PanActionBtn("真 4K 原画直连（推荐）", highlighted = !preferTranscode, isTv = isTv) {
                    preferTranscode = false
                }
                PanActionBtn("云端转码秒播", highlighted = preferTranscode, isTv = isTv) {
                    preferTranscode = true
                }
            }

            verifyInfo?.let { info ->
                Text(
                    text = info.message,
                    color = if (info.ok) CineDeckColors.StatusHealthy else Color(0xFFFF8A80),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (activeCred.isNotBlank()) {
                        PanActionBtn(if (verifying) "校验中…" else "校验${selectedProvider.shortLabel}", isTv = isTv) {
                            if (!verifying) {
                                scope.launch {
                                    verifying = true
                                    verifyInfo = NetdiskPanRepository.verifyAccount(selectedProvider, activeCred)
                                    verifying = false
                                }
                            }
                        }
                        PanActionBtn("退出当前账号", isTv = isTv) {
                            credMap[selectedProvider] = ""
                            NetdiskPanRepository.saveCookie(context, selectedProvider, "")
                            verifyInfo = PanAccountInfo(false, message = "已退出 ${selectedProvider.label} 账号")
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PanActionBtn("关闭", isTv = isTv) { onDismiss() }
                    PanActionBtn(
                        label = "保存生效",
                        highlighted = true,
                        isTv = isTv,
                        modifier = Modifier.focusRequester(primaryFocus)
                    ) {
                        NetdiskProvider.entries.forEach { p ->
                            NetdiskPanRepository.saveCookie(context, p, credMap[p].orEmpty())
                        }
                        NetdiskPanRepository.savePanSouBaseUrl(context, pansouUrl)
                        NetdiskPanRepository.setPreferTranscode(context, preferTranscode)
                        onSaved()
                    }
                }
            }
        }
    }
}
