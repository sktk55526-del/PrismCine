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
import com.cinedeck.app.bridge.CloudDriveEntry
import com.cinedeck.app.bridge.CloudDriveProtocol
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.CloudMountConfig
import com.cinedeck.app.bridge.CloudTestResult
import com.cinedeck.app.bridge.CloudWatchProgress
import com.cinedeck.app.bridge.LanRemoteServer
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

private enum class CloudHubMode(val label: String) {
    PAN_4K("全网盘搜 4K · 夸克/UC"),
    ALIST_WEBDAV("Alist / WebDAV 挂载")
}

/**
 * Alist / WebDAV 浏览保活状态：切换「全网盘搜 4K / Alist」子页签时保留当前目录、列表、搜索词与滚动记忆，不重置回根目录。
 */
private class AlistSessionState {
    var initializedMountKey by mutableStateOf("")
    var activeMountId by mutableStateOf("")
    var currentPath by mutableStateOf("/")
    var entries by mutableStateOf<List<CloudDriveEntry>>(emptyList())
    var currentPage by mutableIntStateOf(1)
    var hasMore by mutableStateOf(false)
    var totalCount by mutableIntStateOf(0)
    var latencyMs by mutableIntStateOf(0)
    var showSearchBar by mutableStateOf(false)
    var searchKeyword by mutableStateOf("")
    var inSearchMode by mutableStateOf(false)
    val folderNavMemory = mutableStateMapOf<String, Pair<Int, String>>()
}

@Composable
fun TvCloudDriveContent(
    isPlayerOpen: Boolean = false,
    lanRemoteUrl: String = "",
    onPlayMovie: (UiMovie, Int) -> Unit
) {
    CloudHubContainer(
        isTv = true,
        isPlayerOpen = isPlayerOpen,
        lanRemoteUrl = lanRemoteUrl,
        onPlayMovie = onPlayMovie
    )
}

@Composable
fun MobileCloudDriveContent(
    isPlayerOpen: Boolean = false,
    onPlayMovie: (UiMovie, Int) -> Unit
) {
    CloudHubContainer(
        isTv = false,
        isPlayerOpen = isPlayerOpen,
        lanRemoteUrl = "",
        onPlayMovie = onPlayMovie
    )
}

@Composable
private fun CloudHubContainer(
    isTv: Boolean,
    isPlayerOpen: Boolean,
    lanRemoteUrl: String,
    onPlayMovie: (UiMovie, Int) -> Unit
) {
    var mode by remember { mutableStateOf(CloudHubMode.PAN_4K) }
    val panSessionState = remember { PanSearchSessionState() }
    val alistSessionState = remember { AlistSessionState() }

    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            when (cmd) {
                is RemoteCommand.PushNetdiskCookie -> mode = CloudHubMode.PAN_4K
                is RemoteCommand.PushCloudMount -> mode = CloudHubMode.ALIST_WEBDAV
                else -> Unit
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = if (isTv) 0.dp else 12.dp, vertical = if (isTv) 0.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CloudHubMode.entries.forEach { tab ->
                val selected = mode == tab
                val shape = RoundedCornerShape(6.dp)
                val clickMod = if (isTv) {
                    Modifier.tvFocusClickable(shape = shape, focusScale = 1.04f) { mode = tab }
                } else {
                    Modifier.clickable { mode = tab }
                }
                Box(
                    modifier = clickMod
                        .darkroomChip(selected = selected)
                        .padding(horizontal = 13.dp, vertical = if (isTv) 8.dp else 7.dp)
                ) {
                    Text(
                        text = tab.label,
                        color = if (selected) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                        fontSize = if (isTv) 13.sp else 12.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (mode) {
                CloudHubMode.PAN_4K -> PanSearch4kView(
                    isTv = isTv,
                    isPlayerOpen = isPlayerOpen,
                    lanRemoteUrl = lanRemoteUrl,
                    sessionState = panSessionState,
                    onPlayMovie = onPlayMovie
                )
                CloudHubMode.ALIST_WEBDAV -> CloudDriveBrowserBody(
                    isTv = isTv,
                    isPlayerOpen = isPlayerOpen,
                    lanRemoteUrl = lanRemoteUrl,
                    sessionState = alistSessionState,
                    onPlayMovie = onPlayMovie
                )
            }
        }
    }
}

@Composable
private fun CloudDriveBrowserBody(
    isTv: Boolean,
    isPlayerOpen: Boolean,
    lanRemoteUrl: String,
    sessionState: AlistSessionState,
    onPlayMovie: (UiMovie, Int) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var mounts by remember { mutableStateOf(CloudDriveRepository.loadMounts(context)) }
    var activeMountId by remember(sessionState) {
        if (sessionState.activeMountId.isBlank() || mounts.none { it.id == sessionState.activeMountId }) {
            sessionState.activeMountId = CloudDriveRepository.getActiveMountId(context)
                ?.takeIf { id -> mounts.any { it.id == id } }
                ?: mounts.firstOrNull()?.id.orEmpty()
        }
        object : MutableState<String> {
            override var value: String
                get() = sessionState.activeMountId
                set(v) { sessionState.activeMountId = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    val activeMount = remember(mounts, activeMountId) {
        mounts.firstOrNull { it.id == activeMountId } ?: mounts.first()
    }

    var currentPath by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.currentPath
                set(v) { sessionState.currentPath = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var entries by remember(sessionState) {
        object : MutableState<List<CloudDriveEntry>> {
            override var value: List<CloudDriveEntry>
                get() = sessionState.entries
                set(v) { sessionState.entries = v }
            override fun component1() = value
            override fun component2(): (List<CloudDriveEntry>) -> Unit = { value = it }
        }
    }
    var isLoading by remember { mutableStateOf(false) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var currentPage by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.currentPage
                set(v) { sessionState.currentPage = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var hasMore by remember(sessionState) {
        object : MutableState<Boolean> {
            override var value: Boolean
                get() = sessionState.hasMore
                set(v) { sessionState.hasMore = v }
            override fun component1() = value
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }
    var totalCount by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.totalCount
                set(v) { sessionState.totalCount = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var latencyMs by remember(sessionState) {
        object : MutableState<Int> {
            override var value: Int
                get() = sessionState.latencyMs
                set(v) { sessionState.latencyMs = v }
            override fun component1() = value
            override fun component2(): (Int) -> Unit = { value = it }
        }
    }
    var statusTip by remember { mutableStateOf<String?>(null) }

    var showSearchBar by remember(sessionState) {
        object : MutableState<Boolean> {
            override var value: Boolean
                get() = sessionState.showSearchBar
                set(v) { sessionState.showSearchBar = v }
            override fun component1() = value
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }
    var searchKeyword by remember(sessionState) {
        object : MutableState<String> {
            override var value: String
                get() = sessionState.searchKeyword
                set(v) { sessionState.searchKeyword = v }
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
    }
    var inSearchMode by remember(sessionState) {
        object : MutableState<Boolean> {
            override var value: Boolean
                get() = sessionState.inSearchMode
                set(v) { sessionState.inSearchMode = v }
            override fun component1() = value
            override fun component2(): (Boolean) -> Unit = { value = it }
        }
    }

    var editingMount by remember { mutableStateOf<CloudMountConfig?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showQrPushDialog by remember { mutableStateOf(false) }

    var progressMap by remember(activeMount.id) {
        mutableStateOf(CloudDriveRepository.loadMountProgressMap(context, activeMount.id))
    }

    // 取消过期请求防串台 + 记录每层目录的滚动与焦点位置（返回上级秒恢复，跨子页签保留）
    var browseJob by remember { mutableStateOf<Job?>(null) }
    val listState = rememberLazyListState()
    val folderNavMemory = sessionState.folderNavMemory
    var pendingRestorePath by remember { mutableStateOf<String?>(null) }
    val itemFocusRequesters = remember { mutableMapOf<String, FocusRequester>() }

    fun loadDir(
        mount: CloudMountConfig,
        path: String,
        forceRefresh: Boolean = false,
        restoreFocusForPath: String? = null
    ) {
        browseJob?.cancel()
        browseJob = scope.launch {
            isLoading = true
            isLoadingMore = false
            errorMsg = null
            inSearchMode = false
            currentPage = 1
            hasMore = false
            val res = CloudDriveRepository.listDirectory(mount, path, page = 1, forceRefresh = forceRefresh)
            isLoading = false
            latencyMs = res.latencyMs
            if (res.errorMessage != null) {
                errorMsg = res.errorMessage
                entries = emptyList()
                totalCount = 0
            } else {
                entries = res.entries
                totalCount = res.total
                hasMore = res.hasMore
                val remembered = restoreFocusForPath?.let { folderNavMemory[it] }
                if (remembered != null) {
                    pendingRestorePath = remembered.second
                    runCatching { listState.scrollToItem(remembered.first) }
                } else {
                    pendingRestorePath = null
                    runCatching { listState.scrollToItem(0) }
                }
            }
        }
    }

    fun loadNextPage() {
        if (isLoading || isLoadingMore || !hasMore || inSearchMode) return
        val nextPage = currentPage + 1
        scope.launch {
            isLoadingMore = true
            val res = CloudDriveRepository.listDirectory(activeMount, currentPath, page = nextPage)
            isLoadingMore = false
            if (res.errorMessage == null && res.entries.isNotEmpty()) {
                val existing = entries.map { it.fullPath }.toHashSet()
                val appended = res.entries.filter { existing.add(it.fullPath) }
                entries = entries + appended
                currentPage = nextPage
                totalCount = res.total
                hasMore = res.hasMore
            } else {
                hasMore = false
            }
        }
    }

    fun runSearch(mount: CloudMountConfig, kw: String) {
        val clean = kw.trim()
        if (clean.isBlank()) return
        browseJob?.cancel()
        browseJob = scope.launch {
            isLoading = true
            isLoadingMore = false
            hasMore = false
            errorMsg = null
            inSearchMode = true
            val res = CloudDriveRepository.searchAlist(mount, clean, mount.rootPath)
            isLoading = false
            latencyMs = res.latencyMs
            if (res.errorMessage != null) {
                errorMsg = res.errorMessage
                entries = emptyList()
            } else {
                entries = res.entries
                runCatching { listState.scrollToItem(0) }
            }
        }
    }

    // 播放结束返回网盘列表时，立刻刷新每部影片的断点续播进度徽章
    LaunchedEffect(isPlayerOpen, activeMount.id) {
        if (!isPlayerOpen) {
            progressMap = CloudDriveRepository.loadMountProgressMap(context, activeMount.id)
        }
    }

    // 订阅网盘配置版本号（彻底杜绝手机推送新网盘时 TvAppShell 写入与本页读取的抢跑竞态）
    val mountsRevision by CloudDriveRepository.mountsRevision.collectAsState()
    LaunchedEffect(mountsRevision) {
        val updatedList = CloudDriveRepository.loadMounts(context)
        mounts = updatedList
        val latestActiveId = CloudDriveRepository.getActiveMountId(context)
            ?.takeIf { id -> updatedList.any { it.id == id } }
            ?: updatedList.firstOrNull()?.id.orEmpty()
        if (latestActiveId.isNotBlank() && latestActiveId != activeMountId) {
            activeMountId = latestActiveId
        }
    }

    // 监听手机扫码推送新网盘配置：关闭弹窗并提示（列表同步已由 mountsRevision 严格保证顺序）
    LaunchedEffect(Unit) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PushCloudMount) {
                showQrPushDialog = false
                showEditor = false
                statusTip = "已收到手机推送的网盘「${cmd.name}」"
            }
        }
    }

    LaunchedEffect(statusTip) {
        if (statusTip != null) {
            delay(2500)
            statusTip = null
        }
    }

    val mountConfigKey = "${activeMount.id}|${activeMount.baseUrl}|${activeMount.protocol.id}|${activeMount.username}|${activeMount.password}|${activeMount.dirPassword}|${activeMount.rootPath}"
    LaunchedEffect(mountConfigKey) {
        progressMap = CloudDriveRepository.loadMountProgressMap(context, activeMount.id)
        if (sessionState.initializedMountKey != mountConfigKey || entries.isEmpty()) {
            sessionState.initializedMountKey = mountConfigKey
            currentPath = CloudDriveRepository.normalizePath(activeMount.rootPath)
            showSearchBar = false
            searchKeyword = ""
            loadDir(activeMount, currentPath)
        }
    }

    val rootNorm = CloudDriveRepository.normalizePath(activeMount.rootPath)
    val canGoUp = inSearchMode || currentPath != rootNorm

    BackHandler(enabled = !isPlayerOpen && !showEditor && !showQrPushDialog && canGoUp) {
        if (inSearchMode) {
            inSearchMode = false
            loadDir(activeMount, currentPath, restoreFocusForPath = currentPath)
        } else {
            val parent = CloudDriveRepository.parentPath(currentPath)
            currentPath = parent
            loadDir(activeMount, parent, restoreFocusForPath = parent)
        }
    }

    // 只展示目录与可播视频，但保留同目录字幕用于自动挂载和提示
    val subtitleStems = remember(entries) {
        entries.filter { it.isSubtitle }
            .map { it.name.substringBeforeLast('.').lowercase() }
            .toSet()
    }
    val visibleEntries = remember(entries) {
        entries.filter { it.isDir || it.isVideo }
    }
    val dirCount = remember(visibleEntries) { visibleEntries.count { it.isDir } }
    val vidCount = remember(visibleEntries) { visibleEntries.count { it.isVideo } }

    // 触底自动翻页加载（Alist 超过 200 条）
    val shouldLoadMore by remember(hasMore, isLoading, isLoadingMore, inSearchMode) {
        derivedStateOf {
            if (!hasMore || isLoading || isLoadingMore || inSearchMode) false
            else {
                val total = listState.layoutInfo.totalItemsCount
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                total > 0 && lastVisible >= total - 8
            }
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) loadNextPage()
    }

    // 返回上级目录后把 TV 选框精准恢复到刚才点击过的文件夹
    LaunchedEffect(pendingRestorePath, visibleEntries.size) {
        val target = pendingRestorePath ?: return@LaunchedEffect
        if (isTv && visibleEntries.any { it.fullPath == target }) {
            delay(80)
            runCatching { itemFocusRequesters[target]?.requestFocus() }
            pendingRestorePath = null
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (isTv) 12.dp else 9.dp)
        ) {
            // 1) 顶部挂载源切换条 + 操作按钮（TV 单行，手机端自动拆两行防止挤压）
            val mountStrip: @Composable (Modifier) -> Unit = { stripMod ->
                LazyRow(
                    modifier = stripMod,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(mounts, key = { it.id }) { m ->
                        val selected = m.id == activeMount.id
                        val chipMod = if (isTv) {
                            Modifier.tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.04f) {
                                activeMountId = m.id
                                CloudDriveRepository.saveActiveMountId(context, m.id)
                            }
                        } else {
                            Modifier.clickable {
                                activeMountId = m.id
                                CloudDriveRepository.saveActiveMountId(context, m.id)
                            }
                        }
                        Row(
                            modifier = chipMod
                                .darkroomChip(selected = selected)
                                .padding(horizontal = 12.dp, vertical = if (isTv) 8.dp else 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = if (m.protocol == CloudDriveProtocol.ALIST) "ALIST" else "DAV",
                                color = if (selected) CineDeckColors.AccentGold else CineDeckColors.TextMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = m.name,
                                color = if (selected) CineDeckColors.TextPrimary else CineDeckColors.TextSecondary,
                                fontSize = if (isTv) 13.sp else 12.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            val actionButtons: @Composable () -> Unit = {
                CloudActionBtn(
                    label = "＋ 添加网盘",
                    highlighted = true,
                    isTv = isTv
                ) {
                    editingMount = CloudMountConfig(
                        id = "",
                        name = "",
                        baseUrl = "",
                        protocol = CloudDriveProtocol.ALIST,
                        rootPath = "/"
                    )
                    showEditor = true
                }

                if (isTv && lanRemoteUrl.isNotBlank()) {
                    CloudActionBtn(label = "扫码填网盘", isTv = true) {
                        showQrPushDialog = true
                    }
                }

                CloudActionBtn(label = "编辑", isTv = isTv) {
                    editingMount = activeMount
                    showEditor = true
                }

                if (activeMount.protocol == CloudDriveProtocol.ALIST) {
                    CloudActionBtn(
                        label = if (showSearchBar) "收起搜索" else "搜全盘",
                        highlighted = showSearchBar,
                        isTv = isTv
                    ) {
                        showSearchBar = !showSearchBar
                    }
                }

                CloudActionBtn(label = "刷新", isTv = isTv) {
                    if (inSearchMode && searchKeyword.isNotBlank()) runSearch(activeMount, searchKeyword)
                    else loadDir(activeMount, currentPath, forceRefresh = true)
                }
            }

            if (isTv) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    mountStrip(Modifier.weight(1f))
                    actionButtons()
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    mountStrip(Modifier.fillMaxWidth())
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                actionButtons()
                            }
                        }
                    }
                }
            }

            // 2) Alist 全盘搜索条（仅 Alist / OpenList 模式展示）
            if (showSearchBar && activeMount.protocol == CloudDriveProtocol.ALIST) {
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
                    if (isTv) {
                        TvSharedClickToEditTextField(
                            value = searchKeyword,
                            onValueChange = { searchKeyword = it },
                            placeholder = "在「${activeMount.name}」全盘搜索 4K 电影 / 剧集名称…",
                            imeAction = ImeAction.Search,
                            onImeSubmit = { runSearch(activeMount, searchKeyword) },
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        OutlinedTextField(
                            value = searchKeyword,
                            onValueChange = { searchKeyword = it },
                            placeholder = {
                                Text(
                                    "在「${activeMount.name}」全盘搜索 4K 电影 / 剧集名称…",
                                    color = CineDeckColors.TextMuted,
                                    fontSize = 13.sp
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = CineDeckColors.TextPrimary,
                                unfocusedTextColor = CineDeckColors.TextPrimary,
                                focusedBorderColor = CineDeckColors.AccentAmber,
                                unfocusedBorderColor = CineDeckColors.HairlineBorder,
                                cursorColor = CineDeckColors.AccentAmber
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { runSearch(activeMount, searchKeyword) })
                        )
                    }
                    CloudActionBtn(label = "搜索", highlighted = true, isTv = isTv) {
                        runSearch(activeMount, searchKeyword)
                    }
                }
            }

            // 3) 路径面包屑 + 状态栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .darkroomPanel()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (canGoUp) {
                    CloudActionBtn(
                        label = if (inSearchMode) "← 返回目录" else "← 上级目录",
                        isTv = isTv
                    ) {
                        if (inSearchMode) {
                            inSearchMode = false
                            loadDir(activeMount, currentPath, restoreFocusForPath = currentPath)
                        } else {
                            val parent = CloudDriveRepository.parentPath(currentPath)
                            currentPath = parent
                            loadDir(activeMount, parent, restoreFocusForPath = parent)
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (inSearchMode) "全盘搜索：$searchKeyword" else "路径：$currentPath",
                        color = CineDeckColors.TextPrimary,
                        fontSize = if (isTv) 13.5.sp else 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = statusTip ?: buildString {
                            append(activeMount.baseUrl)
                            if (activeMount.note.isNotBlank()) append(" · ").append(activeMount.note)
                        },
                        color = if (statusTip != null) CineDeckColors.StatusHealthy else CineDeckColors.TextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Text(
                    text = when {
                        isLoading -> "加载中…"
                        hasMore -> "$dirCount 目录 · $vidCount/$totalCount 视频 · ${latencyMs}ms"
                        else -> "$dirCount 目录 · $vidCount 视频 · ${latencyMs}ms"
                    },
                    color = CineDeckColors.AccentGold,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            // 4) 主内容列表区
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    isLoading -> {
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
                            Text(
                                text = "正在读取「${activeMount.name}」目录…",
                                color = CineDeckColors.TextSecondary,
                                fontSize = 13.sp
                            )
                        }
                    }

                    errorMsg != null -> {
                        Column(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .widthIn(max = 560.dp)
                                .darkroomPanel(
                                    elevated = true,
                                    borderColor = CineDeckColors.DarkroomRuby.copy(alpha = 0.6f)
                                )
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "暂时无法连接到网盘服务",
                                color = CineDeckColors.TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = errorMsg.orEmpty(),
                                color = CineDeckColors.TextSecondary,
                                fontSize = 12.5.sp
                            )
                            Text(
                                text = "提示：若在家里电脑 / NAS / 软路由部署了小雅 Alist（默认端口 5678）或 OpenList（默认端口 5244），请点上方「＋ 添加网盘」或「扫码填网盘」填入局域网 IP 即可直连真 4K。",
                                color = CineDeckColors.TextMuted,
                                fontSize = 11.5.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                CloudActionBtn(label = "重试连接", highlighted = true, isTv = isTv) {
                                    loadDir(activeMount, currentPath, forceRefresh = true)
                                }
                                CloudActionBtn(label = "配置网盘地址", isTv = isTv) {
                                    editingMount = activeMount
                                    showEditor = true
                                }
                                if (isTv && lanRemoteUrl.isNotBlank()) {
                                    CloudActionBtn(label = "手机扫码填", isTv = true) {
                                        showQrPushDialog = true
                                    }
                                }
                            }
                        }
                    }

                    visibleEntries.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (inSearchMode) "没有搜到匹配的视频或目录" else "当前目录没有视频或子文件夹",
                                color = CineDeckColors.TextSecondary,
                                fontSize = 14.sp
                            )
                            if (canGoUp) {
                                CloudActionBtn(label = "返回上一级", isTv = isTv) {
                                    if (inSearchMode) {
                                        inSearchMode = false
                                        loadDir(activeMount, currentPath, restoreFocusForPath = currentPath)
                                    } else {
                                        val parent = CloudDriveRepository.parentPath(currentPath)
                                        currentPath = parent
                                        loadDir(activeMount, parent, restoreFocusForPath = parent)
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = if (isTv) 16.dp else 72.dp)
                        ) {
                            items(visibleEntries, key = { it.fullPath }) { item ->
                                val rowFocus = remember(item.fullPath) {
                                    itemFocusRequesters.getOrPut(item.fullPath) { FocusRequester() }
                                }
                                val hasMatchedSub = !item.isDir && (
                                    subtitleStems.contains(item.name.substringBeforeLast('.').lowercase()) ||
                                        (vidCount == 1 && subtitleStems.isNotEmpty())
                                    )
                                val prog = if (!item.isDir) progressMap[CloudDriveRepository.normalizePath(item.fullPath)] else null
                                CloudEntryRow(
                                    entry = item,
                                    hasMatchedSub = hasMatchedSub,
                                    progress = prog,
                                    showFullPathHint = inSearchMode,
                                    isTv = isTv,
                                    focusRequester = rowFocus,
                                    onClick = {
                                        if (item.isDir) {
                                            if (!inSearchMode) {
                                                folderNavMemory[currentPath] = listState.firstVisibleItemIndex to item.fullPath
                                            }
                                            currentPath = item.fullPath
                                            loadDir(activeMount, item.fullPath)
                                        } else if (inSearchMode) {
                                            // 搜全盘点某集时顺手拉取所在目录，自动带出整季连播 + 同目录字幕
                                            scope.launch {
                                                statusTip = "正在载入同目录全集与外挂字幕…"
                                                val folderForPlay = CloudDriveRepository.parentPath(item.fullPath)
                                                val siblingRes = CloudDriveRepository.listDirectory(activeMount, folderForPlay, page = 1)
                                                val folderEntries = if (siblingRes.errorMessage == null && siblingRes.entries.any { it.isVideo }) {
                                                    siblingRes.entries
                                                } else {
                                                    listOf(item)
                                                }
                                                statusTip = null
                                                val (movie, startEp) = CloudDriveRepository.buildPlayableMovie(
                                                    mount = activeMount,
                                                    folderPath = folderForPlay,
                                                    allEntriesInFolder = folderEntries,
                                                    clickedEntry = item
                                                )
                                                onPlayMovie(movie, startEp)
                                            }
                                        } else {
                                            val (movie, startEp) = CloudDriveRepository.buildPlayableMovie(
                                                mount = activeMount,
                                                folderPath = currentPath,
                                                allEntriesInFolder = entries,
                                                clickedEntry = item
                                            )
                                            onPlayMovie(movie, startEp)
                                        }
                                    }
                                )
                            }

                            if (hasMore || isLoadingMore) {
                                item(key = "__load_more__") {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isLoadingMore) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                CircularProgressIndicator(
                                                    color = CineDeckColors.AccentAmber,
                                                    strokeWidth = 2.dp,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Text(
                                                    text = "正在加载下一页…",
                                                    color = CineDeckColors.TextSecondary,
                                                    fontSize = 12.sp
                                                )
                                            }
                                        } else {
                                            CloudActionBtn(label = "加载更多（已显示 ${entries.size}/$totalCount）", isTv = isTv) {
                                                loadNextPage()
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

        // 5) 新增 / 编辑挂载源弹窗（独立 Dialog 锁住 TV 焦点 + 完整返回键拦截）
        if (showEditor && editingMount != null) {
            CloudMountEditorDialog(
                initial = editingMount!!,
                isTv = isTv,
                canDelete = editingMount!!.id.isNotBlank() && mounts.size > 1,
                onDismiss = { showEditor = false },
                onSave = { updated ->
                    val newList = CloudDriveRepository.upsertMount(context, updated)
                    mounts = newList
                    activeMountId = CloudDriveRepository.getActiveMountId(context)
                        ?.takeIf { id -> newList.any { it.id == id } }
                        ?: newList.first().id
                    showEditor = false
                    val target = newList.first { it.id == activeMountId }
                    currentPath = CloudDriveRepository.normalizePath(target.rootPath)
                    loadDir(target, currentPath, forceRefresh = true)
                },
                onDelete = { delId ->
                    val newList = CloudDriveRepository.deleteMount(context, delId)
                    mounts = newList
                    activeMountId = newList.first().id
                    CloudDriveRepository.saveActiveMountId(context, activeMountId)
                    showEditor = false
                }
            )
        }

        // 6) 电视端「手机扫码填网盘」二维码弹窗
        if (showQrPushDialog && lanRemoteUrl.isNotBlank()) {
            CloudQrPushDialog(
                qrUrl = "$lanRemoteUrl#cloud",
                onDismiss = { showQrPushDialog = false }
            )
        }
    }
}

@Composable
private fun CloudQrPushDialog(
    qrUrl: String,
    onDismiss: () -> Unit
) {
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(80)
        runCatching { closeFocus.requestFocus() }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            modifier = Modifier
                .widthIn(min = 360.dp, max = 460.dp)
                .darkroomPanel(elevated = true, borderColor = CineDeckColors.AccentAmber.copy(alpha = 0.7f))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "手机扫码填写 4K 网盘",
                color = CineDeckColors.AccentGold,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "手机连同一 Wi-Fi 扫码，直接粘贴小雅 / OpenList / NAS 地址与账号密码，一键推送到电视，免去遥控器打字。",
                color = CineDeckColors.TextSecondary,
                fontSize = 12.sp
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(10.dp)
            ) {
                QrCodeImage(content = qrUrl, size = 188.dp)
            }
            Text(
                text = qrUrl,
                color = CineDeckColors.AccentAmber,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
            Box(
                modifier = Modifier
                    .focusRequester(closeFocus)
                    .tvFocusClickable(shape = RoundedCornerShape(6.dp), focusScale = 1.04f, onClick = onDismiss)
                    .darkroomButton(selected = true)
                    .padding(horizontal = 24.dp, vertical = 9.dp)
            ) {
                Text(
                    text = "关闭（推送后将自动关闭）",
                    color = CineDeckColors.DeepNight,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
private fun CloudActionBtn(
    label: String,
    highlighted: Boolean = false,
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
    Box(
        modifier = modifier
            .then(clickMod)
            .darkroomButton(selected = highlighted)
            .padding(horizontal = if (isTv) 13.dp else 10.dp, vertical = if (isTv) 8.dp else 7.dp),
        contentAlignment = Alignment.Center
    ) {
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
private fun CloudEntryRow(
    entry: CloudDriveEntry,
    hasMatchedSub: Boolean,
    progress: CloudWatchProgress?,
    showFullPathHint: Boolean,
    isTv: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    val clickMod = if (isTv) {
        Modifier
            .focusRequester(focusRequester)
            .tvFocusClickable(shape = shape, focusScale = 1.015f, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    val quality = entry.qualityBadge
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
        // 左侧类型徽章（底层永远垫一层格式徽章，缩略图 404/加载中时绝不露黑洞）
        val showThumb = !entry.isDir && entry.thumbUrl.isNotBlank()
        Box(
            modifier = Modifier
                .width(if (showThumb) 56.dp else 46.dp)
                .height(if (showThumb) 38.dp else 34.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(
                    if (entry.isDir) CineDeckColors.AccentAmber.copy(alpha = 0.14f)
                    else if (isUhd) CineDeckColors.DarkroomRuby.copy(alpha = 0.22f)
                    else CineDeckColors.FilmElevated
                )
                .border(
                    1.dp,
                    if (entry.isDir) CineDeckColors.AccentAmber.copy(alpha = 0.45f)
                    else if (isUhd) CineDeckColors.DarkroomRuby
                    else CineDeckColors.HairlineBorder,
                    RoundedCornerShape(5.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (entry.isDir) "DIR" else entry.name.substringAfterLast('.', "VID").uppercase().take(4),
                color = if (entry.isDir) CineDeckColors.AccentGold else if (isUhd) Color(0xFFFF8A80) else CineDeckColors.TextSecondary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            if (showThumb) {
                CinePosterImage(
                    url = entry.thumbUrl,
                    contentDescription = entry.name,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // 中间片名与路径
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (entry.isDir) entry.name else CloudDriveRepository.cleanDisplayTitle(entry.name),
                color = CineDeckColors.TextPrimary,
                fontSize = if (isTv) 14.5.sp else 13.5.sp,
                fontWeight = if (entry.isDir) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (showFullPathHint) {
                Text(
                    text = CloudDriveRepository.parentPath(entry.fullPath),
                    color = CineDeckColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            } else if (!entry.isDir) {
                Text(
                    text = entry.name,
                    color = CineDeckColors.TextMuted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 右侧续播进度 + 画质标签 + 字幕标签 + 文件大小 + 动作提示
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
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
            if (!entry.isDir && quality.isNotBlank()) {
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
                    Text(
                        text = "字幕",
                        color = CineDeckColors.StatusHealthy,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (entry.sizeText.isNotBlank()) {
                Text(
                    text = entry.sizeText,
                    color = CineDeckColors.TextSecondary,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (entry.isDir) {
                Text(
                    text = "进入 ›",
                    color = CineDeckColors.TextMuted,
                    fontSize = 12.sp
                )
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
private fun CloudMountEditorDialog(
    initial: CloudMountConfig,
    isTv: Boolean,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onSave: (CloudMountConfig) -> Unit,
    onDelete: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var name by remember(initial) { mutableStateOf(initial.name) }
    var baseUrl by remember(initial) { mutableStateOf(initial.baseUrl) }
    var protocol by remember(initial) { mutableStateOf(initial.protocol) }
    var rootPath by remember(initial) { mutableStateOf(initial.rootPath.ifBlank { "/" }) }
    var username by remember(initial) { mutableStateOf(initial.username) }
    var password by remember(initial) { mutableStateOf(initial.password) }
    var dirPassword by remember(initial) { mutableStateOf(initial.dirPassword) }
    var showPwd by remember { mutableStateOf(false) }

    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<CloudTestResult?>(null) }

    LaunchedEffect(Unit) {
        delay(80)
        runCatching { firstFocus.requestFocus() }
    }

    fun currentDraft(): CloudMountConfig = CloudMountConfig(
        id = initial.id,
        name = name.trim(),
        baseUrl = baseUrl.trim(),
        protocol = protocol,
        username = username.trim(),
        password = password,
        rootPath = rootPath.trim().ifBlank { "/" },
        dirPassword = dirPassword
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = if (isTv) 640.dp else 440.dp)
                .fillMaxWidth(if (isTv) 0.74f else 0.94f)
                .heightIn(max = if (isTv) 620.dp else 720.dp)
                .darkroomPanel(elevated = true, borderColor = CineDeckColors.AccentAmber.copy(alpha = 0.6f))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = if (initial.id.isBlank()) "添加 Alist / WebDAV 4K 网盘" else "编辑网盘挂载配置",
                color = CineDeckColors.AccentGold,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )

            // 一键快捷模板
            Text("一键填入常用模板：", color = CineDeckColors.TextMuted, fontSize = 11.5.sp)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    CloudActionBtn(
                        label = "小雅本地 (:5678)",
                        isTv = isTv,
                        modifier = Modifier.focusRequester(firstFocus)
                    ) {
                        name = "我家小雅 Alist"
                        baseUrl = "http://192.168.1.100:5678"
                        protocol = CloudDriveProtocol.ALIST
                        rootPath = "/"
                        username = ""
                        password = ""
                        dirPassword = ""
                        testResult = null
                    }
                }
                item {
                    CloudActionBtn("OpenList (:5244)", isTv = isTv) {
                        name = "我的 OpenList"
                        baseUrl = "http://192.168.1.100:5244"
                        protocol = CloudDriveProtocol.ALIST
                        rootPath = "/"
                        testResult = null
                    }
                }
                item {
                    CloudActionBtn("小雅 WebDAV", isTv = isTv) {
                        name = "小雅 WebDAV"
                        baseUrl = "http://192.168.1.100:5678/dav"
                        protocol = CloudDriveProtocol.WEBDAV
                        rootPath = "/"
                        username = "guest"
                        password = "guest_Api789"
                        testResult = null
                    }
                }
                item {
                    CloudActionBtn("NAS WebDAV", isTv = isTv) {
                        name = "家庭 NAS"
                        baseUrl = "http://192.168.1.100:5005"
                        protocol = CloudDriveProtocol.WEBDAV
                        rootPath = "/"
                        testResult = null
                    }
                }
            }

            // 协议切换
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("连接协议：", color = CineDeckColors.TextSecondary, fontSize = 12.5.sp)
                CloudDriveProtocol.entries.forEach { p ->
                    CloudActionBtn(
                        label = p.label,
                        highlighted = protocol == p,
                        isTv = isTv
                    ) {
                        protocol = p
                        testResult = null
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
                    TvSharedClickToEditTextField(
                        value = name,
                        onValueChange = { name = it },
                        placeholder = "显示名称（如：小雅4K / 群晖NAS）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    TvSharedClickToEditTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it; testResult = null },
                        placeholder = "服务器地址（如 http://192.168.1.10:5678）",
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        TvSharedClickToEditTextField(
                            value = rootPath,
                            onValueChange = { rootPath = it },
                            placeholder = "起始路径（默认 /）",
                            modifier = Modifier.weight(1f)
                        )
                        TvSharedClickToEditTextField(
                            value = username,
                            onValueChange = { username = it },
                            placeholder = "账号（公开站留空）",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        TvSharedClickToEditTextField(
                            value = password,
                            onValueChange = { password = it },
                            placeholder = "登录密码 / Token（留空可免密）",
                            maskText = !showPwd,
                            visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.weight(1f)
                        )
                        if (protocol == CloudDriveProtocol.ALIST) {
                            TvSharedClickToEditTextField(
                                value = dirPassword,
                                onValueChange = { dirPassword = it },
                                placeholder = "目录密码（可选）",
                                maskText = !showPwd,
                                visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                                modifier = Modifier.weight(0.75f)
                            )
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("显示名称（如：小雅4K / 群晖NAS）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = fieldColors
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it; testResult = null },
                    label = { Text("服务器地址（如 http://192.168.1.10:5678）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = fieldColors
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = rootPath,
                        onValueChange = { rootPath = it },
                        label = { Text("起始路径") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        colors = fieldColors
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("账号（公开站留空）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        colors = fieldColors
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("登录密码 / Token") },
                        singleLine = true,
                        visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            Box(
                                modifier = Modifier
                                    .clickable { showPwd = !showPwd }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = if (showPwd) "隐藏" else "显示",
                                    color = CineDeckColors.AccentAmber,
                                    fontSize = 11.5.sp
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = fieldColors
                    )
                    if (protocol == CloudDriveProtocol.ALIST) {
                        OutlinedTextField(
                            value = dirPassword,
                            onValueChange = { dirPassword = it },
                            label = { Text("目录密码（可选）") },
                            singleLine = true,
                            visualTransformation = if (showPwd) VisualTransformation.None else PasswordVisualTransformation(),
                            modifier = Modifier.weight(0.75f),
                            colors = fieldColors
                        )
                    }
                }
            }

            // 测试连接反馈
            testResult?.let { tr ->
                Text(
                    text = tr.message,
                    color = if (tr.ok) CineDeckColors.StatusHealthy else Color(0xFFFF8A80),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            // 底部按钮行
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CloudActionBtn(
                        label = if (testing) "测试中…" else "测试连接",
                        isTv = isTv
                    ) {
                        if (!testing) {
                            scope.launch {
                                testing = true
                                testResult = CloudDriveRepository.testConnection(currentDraft())
                                testing = false
                            }
                        }
                    }
                    if (canDelete) {
                        CloudActionBtn(label = "删除", isTv = isTv) {
                            onDelete(initial.id)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CloudActionBtn(label = "取消", isTv = isTv) { onDismiss() }
                    CloudActionBtn(label = "保存并使用", highlighted = true, isTv = isTv) {
                        val draft = currentDraft()
                        if (draft.baseUrl.isNotBlank()) onSave(draft)
                    }
                }
            }
        }
    }
}
