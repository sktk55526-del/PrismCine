package com.cinedeck.app.ui.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
 * 保活状态容器：切换「全网盘搜 4K / Alist」子页签时保留搜索词、搜索结果与已展开目录，不重复发请求。
 */
class PanSearchSessionState {
    var query by mutableStateOf("流浪地球")
    var searchResults by mutableStateOf<List<PanSearchResult>>(emptyList())
    var searchLatencyMs by mutableIntStateOf(0)
    var filterProvider by mutableStateOf<NetdiskProvider?>(null)
    var hasInitialized by mutableStateOf(false)
    var openedShare by mutableStateOf<PanSearchResult?>(null)
    var shareTitle by mutableStateOf("")
    var shareStoken by mutableStateOf("")
    var dirStack by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var shareFiles by mutableStateOf<List<PanShareFile>>(emptyList())
}

/**
 * 路线 A · 全网盘搜 4K（夸克 / UC 秒转存原画直连）主界面，兼容 TV 遥控焦点与手机触控。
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

    var query by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.query
                set(v) { sessionState.query = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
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
    var isSearching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchLatencyMs by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.searchLatencyMs
                set(v) { sessionState.searchLatencyMs = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var filterProvider by remember(sessionState) {
        object : MutableState<NetdiskProvider?> {
            override var value: NetdiskProvider?
                get() = sessionState.filterProvider
                set(v) { sessionState.filterProvider = v }
            override fun component1() = value
            override fun component2(): (NetdiskProvider?) -> Unit = { value = it }
        }
    }

    // 展开某条分享后的目录状态（支持多级子目录返回栈 + 滚动位置记忆）
    var openedShare by remember(sessionState) {
        object : MutableState<PanSearchResult?> {
            override var value: PanSearchResult?
                get() = sessionState.openedShare
                set(v) { sessionState.openedShare = v }
            override fun component1() = value
            override fun component2(): (PanSearchResult?) -> Unit = { value = it }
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
    var isLoadingShare by remember { mutableStateOf(false) }
    var shareError by remember { mutableStateOf<String?>(null) }

    val searchListState = rememberLazyListState()
    val shareListState = rememberLazyListState()
    val shareScrollMemory = remember { mutableStateMapOf<String, Int>() }

    // 账号 Cookie 状态 & 配置弹窗
    var hasQuarkCookie by remember { mutableStateOf(NetdiskPanRepository.getCookie(context, NetdiskProvider.QUARK).isNotBlank()) }
    var hasUcCookie by remember { mutableStateOf(NetdiskPanRepository.getCookie(context, NetdiskProvider.UC).isNotBlank()) }
    var showAccountDialog by remember { mutableStateOf(false) }
    var accountDialogNotice by remember { mutableStateOf<String?>(null) }

    var searchJob by remember { mutableStateOf<Job?>(null) }
    var shareJob by remember { mutableStateOf<Job?>(null) }
    var panProgressMap by remember(openedShare?.provider?.id) {
        mutableStateOf(
            openedShare?.let {
                CloudDriveRepository.loadMountProgressMap(context, "pan_${it.provider.id}")
            } ?: emptyMap()
        )
    }

    // 播放结束返回分享列表时立刻刷新断点续播进度徽章
    LaunchedEffect(isPlayerOpen, openedShare?.provider?.id) {
        val share = openedShare
        if (!isPlayerOpen && share != null) {
            panProgressMap = CloudDriveRepository.loadMountProgressMap(context, "pan_${share.provider.id}")
        }
    }

    // 监听手机局域网推送来的 Cookie，立刻刷新状态并提示
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PushNetdiskCookie) {
                val prov = NetdiskProvider.fromId(cmd.providerId)
                NetdiskPanRepository.saveCookie(context, prov, cmd.cookie)
                hasQuarkCookie = NetdiskPanRepository.getCookie(context, NetdiskProvider.QUARK).isNotBlank()
                hasUcCookie = NetdiskPanRepository.getCookie(context, NetdiskProvider.UC).isNotBlank()
                accountDialogNotice = "已收到手机推送的 ${prov.label} Cookie！"
            }
        }
    }

    fun triggerSearch(kw: String) {
        val clean = kw.trim()
        if (clean.isBlank()) return
        query = clean
        openedShare = null
        dirStack = emptyList()
        shareJob?.cancel()
        searchJob?.cancel()
        searchJob = scope.launch {
            isSearching = true
            searchError = null
            val res = NetdiskPanRepository.searchNetdisk4k(context, clean)
            isSearching = false
            searchLatencyMs = res.latencyMs
            if (res.errorMessage != null) {
                searchError = res.errorMessage
                searchResults = emptyList()
            } else {
                searchResults = res.results
            }
        }
    }

    fun openShareDir(
        share: PanSearchResult,
        pdirFid: String = "0",
        stoken: String = "",
        pushName: String? = null,
        restoreScrollKey: String? = null
    ) {
        openedShare = share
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
                    shareTitle = res.shareTitle.ifBlank { share.title }
                    dirStack = listOf("0" to shareTitle)
                } else if (pushName != null) {
                    dirStack = dirStack + (pdirFid to pushName)
                }
                shareFiles = res.files
                panProgressMap = CloudDriveRepository.loadMountProgressMap(context, "pan_${share.provider.id}")
                val targetScroll = restoreScrollKey?.let { shareScrollMemory[it] } ?: 0
                runCatching { shareListState.scrollToItem(targetScroll) }
            }
        }
    }

    // 仅首次打开自动搜索热门 4K 词，切回子页签时直接保留结果不重复请求
    LaunchedEffect(Unit) {
        if (!sessionState.hasInitialized && searchResults.isEmpty()) {
            sessionState.hasInitialized = true
            triggerSearch(query)
        }
    }

    // 返回键：先退出分享目录返回搜索结果（并恢复上级滚动位置）
    BackHandler(enabled = !isPlayerOpen && !showAccountDialog && openedShare != null) {
        if (dirStack.size > 1 && openedShare != null) {
            val prevStack = dirStack.dropLast(1)
            dirStack = prevStack
            val prevFid = prevStack.last().first
            openShareDir(openedShare!!, pdirFid = prevFid, stoken = shareStoken, restoreScrollKey = prevFid)
        } else {
            openedShare = null
            dirStack = emptyList()
            shareFiles = emptyList()
        }
    }

    val filteredResults = remember(searchResults, filterProvider) {
        if (filterProvider == null) searchResults else searchResults.filter { it.provider == filterProvider }
    }
    val visibleShareFiles = remember(shareFiles) {
        shareFiles.filter { it.isDir || it.isVideo }
    }
    val subStems = remember(shareFiles) {
        shareFiles.filter { it.isSubtitle }.map { it.fileName.substringBeforeLast('.').lowercase() }.toSet()
    }
    val videoCntInShare = remember(visibleShareFiles) { visibleShareFiles.count { it.isVideo } }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 8.dp)
    ) {
        // 1) 顶部搜索栏 + 账号状态按钮（TV 端用 TvSharedClickToEditTextField 防路过自动弹软键盘抢方向键，手机竖屏拆两行防挤压）
        val searchField: @Composable (Modifier) -> Unit = { mod ->
            if (isTv) {
                TvSharedClickToEditTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜全网 4K 片名，或粘贴 pan.quark.cn / drive.uc.cn 链接…",
                    imeAction = ImeAction.Search,
                    onImeSubmit = { triggerSearch(query) },
                    modifier = mod
                )
            } else {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = {
                        Text(
                            "搜全网 4K 片名，或粘贴 pan.quark.cn / drive.uc.cn 链接…",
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
                    keyboardActions = KeyboardActions(onSearch = { triggerSearch(query) })
                )
            }
        }
        if (isTv) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .darkroomPanel(elevated = true)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
                    triggerSearch(query)
                }
                PanActionBtn(
                    label = if (hasQuarkCookie || hasUcCookie) "网盘已登录" else "配置 Cookie",
                    highlighted = !(hasQuarkCookie || hasUcCookie),
                    statusGreen = hasQuarkCookie || hasUcCookie,
                    isTv = true
                ) {
                    accountDialogNotice = null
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
                        triggerSearch(query)
                    }
                    PanActionBtn(
                        label = if (hasQuarkCookie || hasUcCookie) "网盘已登录" else "配置 Cookie",
                        highlighted = !(hasQuarkCookie || hasUcCookie),
                        statusGreen = hasQuarkCookie || hasUcCookie,
                        isTv = false
                    ) {
                        accountDialogNotice = null
                        showAccountDialog = true
                    }
                }
            }
        }

        // 2) 热门 4K 快捷搜索词 + 网盘类型筛选
        if (openedShare == null) {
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
                    items(NetdiskPanRepository.hot4kKeywords) { kw ->
                        val active = query == kw
                        val mod = if (isTv) {
                            Modifier.tvFocusClickable(shape = RoundedCornerShape(5.dp), focusScale = 1.04f) {
                                triggerSearch(kw)
                            }
                        } else {
                            Modifier.clickable { triggerSearch(kw) }
                        }
                        Box(
                            modifier = mod
                                .darkroomChip(selected = active)
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = kw,
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }

                // 全部 / 夸克 / UC 过滤
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(null to "全部", NetdiskProvider.QUARK to "夸克", NetdiskProvider.UC to "UC").forEach { (p, lbl) ->
                        val sel = filterProvider == p
                        val mod = if (isTv) {
                            Modifier.tvFocusClickable(shape = RoundedCornerShape(5.dp), focusScale = 1.04f) {
                                filterProvider = p
                            }
                        } else {
                            Modifier.clickable { filterProvider = p }
                        }
                        Box(
                            modifier = mod
                                .darkroomChip(selected = sel)
                                .padding(horizontal = 9.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = lbl,
                                color = if (sel) CineDeckColors.AccentGold else CineDeckColors.TextMuted,
                                fontSize = 11.5.sp,
                                fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        } else {
            // 展开分享目录时的顶部面包屑栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .darkroomPanel()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PanActionBtn(
                    label = if (dirStack.size > 1) "← 上级目录" else "← 返回搜索",
                    isTv = isTv
                ) {
                    if (dirStack.size > 1) {
                        val prev = dirStack.dropLast(1)
                        dirStack = prev
                        val prevFid = prev.last().first
                        openShareDir(openedShare!!, pdirFid = prevFid, stoken = shareStoken, restoreScrollKey = prevFid)
                    } else {
                        openedShare = null
                        dirStack = emptyList()
                        shareFiles = emptyList()
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = dirStack.joinToString(" / ") { it.second }.ifBlank { shareTitle },
                        color = CineDeckColors.TextPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${openedShare!!.provider.label} · 点击视频自动秒转存并拉取真 4K 原画直链（自动清理临时文件）",
                        color = CineDeckColors.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "${visibleShareFiles.count { it.isDir }} 目录 · $videoCntInShare 视频",
                    color = CineDeckColors.AccentGold,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 3) 主列表区（搜索结果 or 展开后的分享文件）
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (openedShare == null) {
                when {
                    isSearching -> {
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
                            Text("正在全网盘搜「$query」的 4K 夸克/UC 资源…", color = CineDeckColors.TextSecondary, fontSize = 13.sp)
                        }
                    }

                    searchError != null -> {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 520.dp)
                                .darkroomPanel(elevated = true, borderColor = CineDeckColors.DarkroomRuby.copy(alpha = 0.6f))
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("全网盘搜暂时没连上", color = CineDeckColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text(searchError.orEmpty(), color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                PanActionBtn("重新搜索", highlighted = true, isTv = isTv) { triggerSearch(query) }
                                PanActionBtn("设置盘搜 / Cookie", isTv = isTv) { showAccountDialog = true }
                            }
                        }
                    }

                    filteredResults.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("暂未搜到「$query」的夸克/UC 资源，换个关键词或直接粘贴分享链接试试", color = CineDeckColors.TextSecondary, fontSize = 13.5.sp)
                        }
                    }

                    else -> {
                        Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "共搜到 ${filteredResults.size} 条夸克 / UC 网盘资源（4K / 杜比已自动置顶）",
                                    color = CineDeckColors.TextMuted,
                                    fontSize = 11.5.sp
                                )
                                Text(
                                    text = "${searchLatencyMs}ms",
                                    color = CineDeckColors.AccentGold,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            LazyColumn(
                                state = searchListState,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(bottom = if (isTv) 16.dp else 72.dp)
                            ) {
                                items(filteredResults, key = { "${it.provider.id}_${it.shareUrl}" }) { item ->
                                    PanSearchResultRow(item = item, isTv = isTv) {
                                        openShareDir(item, pdirFid = "0", stoken = "")
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // 分享内部目录/视频列表
                when {
                    isLoadingShare -> {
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
                            Text("正在展开网盘分享目录…", color = CineDeckColors.TextSecondary, fontSize = 13.sp)
                        }
                    }

                    shareError != null -> {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 520.dp)
                                .darkroomPanel(elevated = true, borderColor = CineDeckColors.DarkroomRuby.copy(alpha = 0.6f))
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("该分享链接无法打开", color = CineDeckColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text(shareError.orEmpty(), color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                            PanActionBtn("返回换一条资源", highlighted = true, isTv = isTv) {
                                openedShare = null
                                dirStack = emptyList()
                            }
                        }
                    }

                    visibleShareFiles.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("此目录里没有可播放的视频文件", color = CineDeckColors.TextSecondary, fontSize = 13.5.sp)
                            PanActionBtn("返回上一级", isTv = isTv) {
                                if (dirStack.size > 1) {
                                    val prev = dirStack.dropLast(1)
                                    dirStack = prev
                                    val prevFid = prev.last().first
                                    openShareDir(openedShare!!, pdirFid = prevFid, stoken = shareStoken, restoreScrollKey = prevFid)
                                } else {
                                    openedShare = null
                                }
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            state = shareListState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = if (isTv) 16.dp else 72.dp)
                        ) {
                            items(visibleShareFiles, key = { it.fid }) { file ->
                                val hasSub = !file.isDir && (
                                    subStems.contains(file.fileName.substringBeforeLast('.').lowercase()) ||
                                        (videoCntInShare == 1 && subStems.isNotEmpty())
                                    )
                                val prog = if (!file.isDir) panProgressMap["/${file.pwdId}/${file.fid}"] else null
                                PanShareFileRow(file = file, hasMatchedSub = hasSub, progress = prog, isTv = isTv) {
                                    if (file.isDir) {
                                        val curFid = dirStack.lastOrNull()?.first ?: "0"
                                        shareScrollMemory[curFid] = shareListState.firstVisibleItemIndex
                                        openShareDir(openedShare!!, pdirFid = file.fid, stoken = shareStoken, pushName = file.fileName)
                                    } else {
                                        val cookieNow = NetdiskPanRepository.getCookie(context, file.provider)
                                        if (cookieNow.isBlank()) {
                                            accountDialogNotice = "播放 ${file.provider.label} 真 4K 原画前，请先配置你的 ${file.provider.label} Cookie（手机扫码 10 秒完成，一次设置长期有效）"
                                            showAccountDialog = true
                                        } else {
                                            val (movie, startEp) = NetdiskPanRepository.buildPlayableMovie(
                                                shareTitle = shareTitle,
                                                posterUrl = openedShare?.posterUrl.orEmpty(),
                                                allFiles = shareFiles,
                                                clicked = file
                                            )
                                            onPlayMovie(movie, startEp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAccountDialog) {
        PanAccountConfigDialog(
            isTv = isTv,
            lanRemoteUrl = lanRemoteUrl,
            notice = accountDialogNotice,
            onDismiss = { showAccountDialog = false },
            onSaved = {
                hasQuarkCookie = NetdiskPanRepository.getCookie(context, NetdiskProvider.QUARK).isNotBlank()
                hasUcCookie = NetdiskPanRepository.getCookie(context, NetdiskProvider.UC).isNotBlank()
                showAccountDialog = false
            }
        )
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
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (statusGreen) {
            Box(
                modifier = Modifier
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
            maxLines = 1
        )
    }
}

@Composable
private fun PanSearchResultRow(
    item: PanSearchResult,
    isTv: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    val clickMod = if (isTv) {
        Modifier.tvFocusClickable(shape = shape, focusScale = 1.015f, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    val quality = item.qualityBadge
    val isUhd = quality.startsWith("4K")
    val isQuark = item.provider == NetdiskProvider.QUARK

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(clickMod)
            .darkroomPanel()
            .padding(horizontal = 14.dp, vertical = if (isTv) 11.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 海报底部始终垫一层「夸克 / UC」兜底徽章，图挂或加载中绝不露黑洞
        Box(
            modifier = Modifier
                .width(46.dp)
                .height(60.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(
                    if (isQuark) Color(0xFF2563EB).copy(alpha = 0.22f)
                    else CineDeckColors.AccentAmber.copy(alpha = 0.18f)
                )
                .border(
                    1.dp,
                    if (isQuark) Color(0xFF60A5FA).copy(alpha = 0.55f) else CineDeckColors.AccentAmber.copy(alpha = 0.55f),
                    RoundedCornerShape(5.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (isQuark) "夸克" else "UC",
                color = if (isQuark) Color(0xFF93C5FD) else CineDeckColors.AccentGold,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            if (item.posterUrl.isNotBlank()) {
                CinePosterImage(
                    url = item.posterUrl,
                    contentDescription = item.title,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = item.title,
                color = CineDeckColors.TextPrimary,
                fontSize = if (isTv) 14.sp else 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = buildString {
                    append(item.provider.label)
                    if (item.sourceTag.isNotBlank()) append(" · 来源: ").append(item.sourceTag)
                    if (item.dateText.isNotBlank()) append(" · ").append(item.dateText)
                },
                color = CineDeckColors.TextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (quality.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (isUhd) CineDeckColors.DarkroomRuby else CineDeckColors.AccentAmber.copy(alpha = 0.2f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = quality,
                        color = if (isUhd) Color.White else CineDeckColors.AccentGold,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Text("展开片源 ›", color = CineDeckColors.AccentAmber, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun PanShareFileRow(
    file: PanShareFile,
    hasMatchedSub: Boolean,
    progress: CloudWatchProgress?,
    isTv: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    val clickMod = if (isTv) {
        Modifier.tvFocusClickable(shape = shape, focusScale = 1.015f, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    val quality = file.qualityBadge
    val isUhd = quality.startsWith("4K")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(clickMod)
            .darkroomPanel()
            .padding(horizontal = 14.dp, vertical = if (isTv) 11.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .width(46.dp)
                .height(34.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(
                    if (file.isDir) CineDeckColors.AccentAmber.copy(alpha = 0.14f)
                    else if (isUhd) CineDeckColors.DarkroomRuby.copy(alpha = 0.22f)
                    else CineDeckColors.FilmElevated
                )
                .border(
                    1.dp,
                    if (file.isDir) CineDeckColors.AccentAmber.copy(alpha = 0.45f)
                    else if (isUhd) CineDeckColors.DarkroomRuby
                    else CineDeckColors.HairlineBorder,
                    RoundedCornerShape(5.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (file.isDir) "DIR" else file.fileName.substringAfterLast('.', "VID").uppercase().take(4),
                color = if (file.isDir) CineDeckColors.AccentGold else if (isUhd) Color(0xFFFF8A80) else CineDeckColors.TextSecondary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (file.isDir) file.fileName else CloudDriveRepository.cleanDisplayTitle(file.fileName),
                color = CineDeckColors.TextPrimary,
                fontSize = if (isTv) 14.5.sp else 13.5.sp,
                fontWeight = if (file.isDir) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!file.isDir) {
                Text(
                    text = file.fileName,
                    color = CineDeckColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (progress != null && progress.posSec >= 10L) {
                val pct = progress.percent
                val label = when {
                    pct >= 95 -> "已看完"
                    pct > 0 -> "续播 $pct%"
                    else -> "续播 ${progress.posSec / 60}m"
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(CineDeckColors.AccentAmber.copy(alpha = 0.18f))
                        .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = label,
                        color = CineDeckColors.AccentGold,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            if (!file.isDir && quality.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (isUhd) CineDeckColors.DarkroomRuby else CineDeckColors.AccentAmber.copy(alpha = 0.2f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = quality,
                        color = if (isUhd) Color.White else CineDeckColors.AccentGold,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            if (hasMatchedSub) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(CineDeckColors.StatusHealthy.copy(alpha = 0.16f))
                        .border(1.dp, CineDeckColors.StatusHealthy.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("字幕", color = CineDeckColors.StatusHealthy, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (file.sizeText.isNotBlank()) {
                Text(
                    text = file.sizeText,
                    color = CineDeckColors.TextSecondary,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (file.isDir) {
                Text("进入 ›", color = CineDeckColors.TextMuted, fontSize = 12.sp)
            } else {
                Icon(
                    imageVector = Icons.Outlined.PlayArrow,
                    contentDescription = "播放",
                    tint = CineDeckColors.AccentAmber,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun PanAccountConfigDialog(
    isTv: Boolean,
    lanRemoteUrl: String,
    notice: String?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val primaryFocus = remember { FocusRequester() }

    var quarkCookie by remember { mutableStateOf(NetdiskPanRepository.getCookie(context, NetdiskProvider.QUARK)) }
    var ucCookie by remember { mutableStateOf(NetdiskPanRepository.getCookie(context, NetdiskProvider.UC)) }
    var pansouUrl by remember { mutableStateOf(NetdiskPanRepository.getPanSouBaseUrl(context)) }
    var preferTranscode by remember { mutableStateOf(NetdiskPanRepository.getPreferTranscode(context)) }
    var showRaw by remember { mutableStateOf(false) }

    var verifying by remember { mutableStateOf(false) }
    var verifyInfo by remember { mutableStateOf<PanAccountInfo?>(null) }

    LaunchedEffect(Unit) {
        delay(80)
        runCatching { primaryFocus.requestFocus() }
    }

    // 弹窗打开期间，收到手机推送的 Cookie 自动校验 -> 校验通过自动保存生效并关闭弹窗（零遥控器点击）
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PushNetdiskCookie) {
                val prov = NetdiskProvider.fromId(cmd.providerId)
                if (prov == NetdiskProvider.QUARK) quarkCookie = cmd.cookie else ucCookie = cmd.cookie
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = if (isTv) 680.dp else 440.dp)
                .fillMaxWidth(if (isTv) 0.78f else 0.94f)
                .heightIn(max = if (isTv) 640.dp else 720.dp)
                .darkroomPanel(elevated = true, borderColor = CineDeckColors.AccentAmber.copy(alpha = 0.65f))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "夸克 / UC 网盘 4K 直连账号配置",
                color = CineDeckColors.AccentGold,
                fontSize = 16.sp,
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

            // TV 端展示手机扫码推 Cookie 二维码
            if (isTv && lanRemoteUrl.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .darkroomPanel()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    QrCodeImage(
                        content = "$lanRemoteUrl#pan",
                        size = 96.dp
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "电视端免遥控器打字：手机扫码一键推 Cookie",
                            color = CineDeckColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "同一 Wi-Fi 下手机扫左侧二维码打开 $lanRemoteUrl，把浏览器登录 pan.quark.cn 后复制的 Cookie 粘贴推送过来即可。",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 11.5.sp
                        )
                    }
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("夸克网盘 Cookie（登录 pan.quark.cn 获取）", color = CineDeckColors.TextMuted, fontSize = 11.5.sp)
                    TvSharedClickToEditTextField(
                        value = quarkCookie,
                        onValueChange = { quarkCookie = it; verifyInfo = null },
                        placeholder = "推荐用上方手机扫码推送，或按确认手动输入",
                        maskText = !showRaw,
                        visualTransformation = if (showRaw) VisualTransformation.None else PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("UC 网盘 Cookie（可选，登录 drive.uc.cn 获取）", color = CineDeckColors.TextMuted, fontSize = 11.5.sp)
                    TvSharedClickToEditTextField(
                        value = ucCookie,
                        onValueChange = { ucCookie = it; verifyInfo = null },
                        placeholder = "可选：UC 网盘 Cookie",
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
                    value = quarkCookie,
                    onValueChange = { quarkCookie = it; verifyInfo = null },
                    label = { Text("夸克网盘 Cookie（登录 pan.quark.cn 获取）") },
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
                    value = ucCookie,
                    onValueChange = { ucCookie = it; verifyInfo = null },
                    label = { Text("UC 网盘 Cookie（可选，登录 drive.uc.cn 获取）") },
                    singleLine = true,
                    visualTransformation = if (showRaw) VisualTransformation.None else PasswordVisualTransformation(),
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

            // 播放模式切换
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
                    PanActionBtn(if (verifying) "校验中…" else "校验夸克", isTv = isTv) {
                        if (!verifying) {
                            scope.launch {
                                verifying = true
                                verifyInfo = NetdiskPanRepository.verifyAccount(NetdiskProvider.QUARK, quarkCookie)
                                verifying = false
                            }
                        }
                    }
                    if (ucCookie.isNotBlank()) {
                        PanActionBtn(if (verifying) "校验中…" else "校验 UC", isTv = isTv) {
                            if (!verifying) {
                                scope.launch {
                                    verifying = true
                                    verifyInfo = NetdiskPanRepository.verifyAccount(NetdiskProvider.UC, ucCookie)
                                    verifying = false
                                }
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PanActionBtn("取消", isTv = isTv) { onDismiss() }
                    PanActionBtn(
                        label = "保存生效",
                        highlighted = true,
                        isTv = isTv,
                        modifier = Modifier.focusRequester(primaryFocus)
                    ) {
                        NetdiskPanRepository.saveCookie(context, NetdiskProvider.QUARK, quarkCookie)
                        NetdiskPanRepository.saveCookie(context, NetdiskProvider.UC, ucCookie)
                        NetdiskPanRepository.savePanSouBaseUrl(context, pansouUrl)
                        NetdiskPanRepository.setPreferTranscode(context, preferTranscode)
                        onSaved()
                    }
                }
            }
        }
    }
}
