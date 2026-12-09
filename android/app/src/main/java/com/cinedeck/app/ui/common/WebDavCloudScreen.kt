package com.cinedeck.app.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.cinedeck.app.bridge.UiEpisode
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.bridge.WebDavClient
import com.cinedeck.app.bridge.WebDavConfig
import com.cinedeck.app.bridge.WebDavEntry
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.QrCodeImage
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.darkroomChip
import com.cinedeck.app.ui.theme.darkroomPanel
import com.cinedeck.app.ui.theme.tvFocusClickable
import kotlinx.coroutines.launch

/**
 * TV / 手机双端通用的「WebDAV / Alist 4K 片库」浏览器：
 * - 支持 Alist / OpenList（夸克/阿里/115 网盘挂载）与标准 WebDAV（群晖/威联通/坚果云等）
 * - 自动按目录浏览、按返回键逐层回退上级目录、点开视频直接用 Media3 + FFmpeg 原画秒播
 * - 自动把同一目录下的所有视频打包为连续剧选集，追 4K 剧集自动连播下一集
 */
@Composable
fun WebDavCloudBrowser(
    isTv: Boolean,
    lanRemoteUrl: String = "",
    configVersion: Int = 0,
    onPlayMovie: (UiMovie, Int) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var config by remember(configVersion) { mutableStateOf(WebDavClient.loadConfig(context)) }
    var showConfigPanel by remember(configVersion) { mutableStateOf(!config.isConfigured) }
    var draftUrl by remember(configVersion) { mutableStateOf(config.serverUrl) }
    var draftUser by remember(configVersion) { mutableStateOf(config.username) }
    var draftPass by remember(configVersion) { mutableStateOf(config.password) }

    var currentPath by remember(configVersion) { mutableStateOf("/") }
    var entries by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var resolvingName by remember { mutableStateOf<String?>(null) }

    fun loadDir(cfg: WebDavConfig, path: String) {
        if (!cfg.isConfigured) {
            showConfigPanel = true
            return
        }
        scope.launch {
            isLoading = true
            errorMsg = null
            WebDavClient.listDirectory(cfg, path)
                .onSuccess { list ->
                    currentPath = "/" + path.trim('/')
                    entries = list
                    showConfigPanel = false
                }
                .onFailure { e ->
                    errorMsg = e.message ?: "连接失败，请检查地址和网络"
                }
            isLoading = false
        }
    }

    LaunchedEffect(config, configVersion) {
        if (config.isConfigured) {
            loadDir(config, "/")
        }
    }

    fun goParentOrClose() {
        when {
            showConfigPanel && config.isConfigured -> showConfigPanel = false
            currentPath != "/" -> {
                val parent = currentPath.trimEnd('/').substringBeforeLast('/', "")
                loadDir(config, if (parent.isBlank()) "/" else parent)
            }
            else -> onClose()
        }
    }

    BackHandler(enabled = true) {
        goParentOrClose()
    }

    fun playVideoEntry(clicked: WebDavEntry) {
        val siblings = entries.filter { !it.isDir }
        val clickedIdx = (siblings.indexOfFirst { it.path == clicked.path }.takeIf { it >= 0 } ?: 0) + 1
        scope.launch {
            resolvingName = clicked.name
            val resolvedUrl = WebDavClient.resolvePlayableUrl(config, clicked)
            // 同目录视频全部自动挂载为选集，方便追 4K 剧集连播
            val eps = siblings.mapIndexed { idx, item ->
                val url = if (item.path == clicked.path) {
                    resolvedUrl
                } else {
                    WebDavClient.resolvePlayableUrl(config, item)
                }
                UiEpisode(index = idx + 1, title = item.name.substringBeforeLast('.'), streamUrl = url)
            }
            resolvingName = null
            val movie = UiMovie(
                id = "webdav_${clicked.path.hashCode()}",
                siteKey = "webdav",
                siteName = "4K 网盘",
                title = clicked.name.substringBeforeLast('.'),
                posterUrl = clicked.thumbUrl,
                year = "4K",
                category = "WebDAV / Alist",
                quality = clicked.qualityTag,
                pingMs = 15,
                description = "来源：${config.serverUrl} · ${clicked.formattedSize}",
                episodeCount = eps.size,
                preloadedLines = listOf(
                    UiPlayLine(
                        name = "4K 原盘直连",
                        pingMs = 15,
                        healthy = true,
                        episodes = eps
                    )
                )
            )
            onPlayMovie(movie, clickedIdx)
        }
    }

    @Composable
    fun actionModifier(shape: RoundedCornerShape, onClick: () -> Unit): Modifier =
        if (isTv) Modifier.tvFocusClickable(shape = shape, focusScale = 1.0f, onClick = onClick)
        else Modifier.clickable(onClick = onClick)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .darkroomPanel()
            .padding(if (isTv) 18.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 顶部栏：返回 / 标题 / 路径 / 刷新 / 配置
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                val btnShape = RoundedCornerShape(6.dp)
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .then(actionModifier(btnShape) { goParentOrClose() })
                        .darkroomChip(false)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (currentPath == "/" || showConfigPanel) "← 返回片库" else "← 上一级",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 12.sp
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "WEBDAV / ALIST · 4K 原盘片库",
                        color = CineDeckColors.AccentGold,
                        fontSize = if (isTv) 13.sp else 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        if (config.isConfigured) "${config.serverUrl}  $currentPath" else "尚未连接网盘 / Alist 服务",
                        color = CineDeckColors.TextMuted,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val chipShape = RoundedCornerShape(6.dp)
                if (config.isConfigured && !showConfigPanel) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .then(actionModifier(chipShape) { loadDir(config, currentPath) })
                            .darkroomChip(false)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("↻ 刷新", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                    }
                }
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .then(actionModifier(chipShape) { showConfigPanel = !showConfigPanel })
                        .darkroomButton(selected = showConfigPanel)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (showConfigPanel) "关闭配置" else "⚙ 连接设置",
                        color = if (showConfigPanel) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = if (showConfigPanel) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

        if (showConfigPanel) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "支持 Alist / OpenList（挂载夸克、阿里云盘、115）与标准 WebDAV（群晖、威联通、坚果云）",
                        color = CineDeckColors.TextSecondary,
                        fontSize = 12.sp
                    )
                    OutlinedTextField(
                        value = draftUrl,
                        onValueChange = { draftUrl = it },
                        label = { Text("Alist 或 WebDAV 地址", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                        placeholder = { Text("例如 http://192.168.1.10:5244 或 https://xxx/dav", color = CineDeckColors.TextMuted, fontSize = 11.5.sp) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = CineDeckColors.TextPrimary,
                            unfocusedTextColor = CineDeckColors.TextPrimary,
                            focusedBorderColor = CineDeckColors.AccentAmber,
                            unfocusedBorderColor = CineDeckColors.HairlineBorder,
                            cursorColor = CineDeckColors.AccentGold
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = draftUser,
                            onValueChange = { draftUser = it },
                            label = { Text("用户名（公开免密留空）", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = CineDeckColors.TextPrimary,
                                unfocusedTextColor = CineDeckColors.TextPrimary,
                                focusedBorderColor = CineDeckColors.AccentAmber,
                                unfocusedBorderColor = CineDeckColors.HairlineBorder,
                                cursorColor = CineDeckColors.AccentGold
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = draftPass,
                            onValueChange = { draftPass = it },
                            label = { Text("密码（可留空）", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = CineDeckColors.TextPrimary,
                                unfocusedTextColor = CineDeckColors.TextPrimary,
                                focusedBorderColor = CineDeckColors.AccentAmber,
                                unfocusedBorderColor = CineDeckColors.HairlineBorder,
                                cursorColor = CineDeckColors.AccentGold
                            ),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (!errorMsg.isNullOrBlank()) {
                        Text("⚠ $errorMsg", color = CineDeckColors.DarkroomRuby, fontSize = 12.sp)
                    }

                    val saveShape = RoundedCornerShape(6.dp)
                    Box(
                        modifier = Modifier
                            .height(40.dp)
                            .then(actionModifier(saveShape) {
                                val next = WebDavConfig(draftUrl.trim(), draftUser.trim(), draftPass)
                                WebDavClient.saveConfig(context, next)
                                config = next
                                loadDir(next, "/")
                            })
                            .darkroomButton(selected = true)
                            .padding(horizontal = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (isLoading) "正在测试连接..." else "保存并连接 4K 片库",
                            color = CineDeckColors.DeepNight,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // TV 端右侧显示手机扫码一键推送二维码，免遥控器输入长地址！
                if (isTv && lanRemoteUrl.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .width(230.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(CineDeckColors.DeepNight.copy(alpha = 0.72f))
                            .border(1.dp, CineDeckColors.HairlineBorder, RoundedCornerShape(10.dp))
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("📱 手机扫码免打字", color = CineDeckColors.AccentGold, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        QrCodeImage(content = lanRemoteUrl, size = 148.dp)
                        Text(
                            "同一 Wi-Fi 下扫码粘贴 Alist / WebDAV 地址，一键推送到电视",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        } else {
            if (!errorMsg.isNullOrBlank()) {
                Text("⚠ $errorMsg", color = CineDeckColors.DarkroomRuby, fontSize = 12.sp)
            }
            if (!resolvingName.isNullOrBlank()) {
                Text("⚡ 正在解析 4K 直链：$resolvingName ...", color = CineDeckColors.AccentGold, fontSize = 12.sp)
            }
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("正在读取 4K 网盘目录...", color = CineDeckColors.AccentGold, fontSize = 13.sp)
                }
            } else if (entries.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("当前目录下没有子文件夹或视频文件", color = CineDeckColors.TextMuted, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    itemsIndexed(entries, key = { _, item -> item.path }) { _, item ->
                        val rowShape = RoundedCornerShape(8.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .then(actionModifier(rowShape) {
                                    if (item.isDir) {
                                        loadDir(config, item.path)
                                    } else {
                                        playVideoEntry(item)
                                    }
                                })
                                .clip(rowShape)
                                .background(CineDeckColors.FilmSurface)
                                .border(1.dp, CineDeckColors.HairlineBorder, rowShape)
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(if (item.isDir) Color(0x33D4A373) else CineDeckColors.AccentAmber.copy(alpha = 0.22f))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (item.isDir) "目录" else item.qualityTag,
                                        color = CineDeckColors.AccentGold,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Text(
                                    text = item.name,
                                    color = CineDeckColors.TextPrimary,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Text(
                                text = item.formattedSize,
                                color = CineDeckColors.TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(start = 10.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
