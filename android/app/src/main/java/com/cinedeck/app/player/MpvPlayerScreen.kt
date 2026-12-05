package com.cinedeck.app.player

import android.graphics.PixelFormat
import android.view.KeyEvent as AndroidKeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.liquidGlassPill
import com.cinedeck.app.ui.theme.liquidGlassSurface
import com.cinedeck.app.ui.theme.tvFocusClickable
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.delay

private fun formatTimecode(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        String.format("%02d:%02d:%02d", h, m, s)
    } else {
        String.format("%02d:%02d", m, s)
    }
}

private fun formatSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 1024.0) return "0 KB/s"
    val kb = bytesPerSec / 1024.0
    return if (kb >= 1024.0) {
        String.format("%.2f MB/s", kb / 1024.0)
    } else {
        String.format("%.0f KB/s", kb)
    }
}

/**
 * 基于 libmpv (mpv-android-lib) 的全屏播放器界面：
 * - 极速起播参数（0.5s 探测 + 首帧即播 + 自动断线重连）
 * - 悬浮 iOS 27 液态玻璃播控栏 + 可拖动时间进度条 + 实时等宽时间码
 */
@Composable
fun MpvPlayerScreen(
    movie: UiMovie,
    episodeIndex: Int,
    lines: List<UiPlayLine>,
    hwDecode: Boolean,
    skipIntroSec: Int,
    adFilterEnabled: Boolean = true,
    isLive: Boolean = false,
    initialPositionSec: Long = 0L,
    seriesSkipIntroSec: Long = 0L,
    seriesSkipOutroSec: Long = 0L,
    onSaveSeriesSkipIntro: (Long) -> Unit = {},
    onSaveSeriesSkipOutro: (Long) -> Unit = {},
    onSaveProgress: (Int, Long, Long) -> Unit = { _, _, _ -> },
    onLoadCrossSiteLines: (suspend () -> List<UiPlayLine>)? = null,
    onBack: () -> Unit
) {
    var allLines by remember(movie.id, lines) { mutableStateOf(lines) }
    var isDiscoveringLines by remember(movie.id) { mutableStateOf(onLoadCrossSiteLines != null) }
    var activeLineIdx by remember { mutableIntStateOf(0) }
    var currentEpIdx by remember(episodeIndex) { mutableIntStateOf(episodeIndex) }
    var savedIntroSec by remember(movie.id) { mutableLongStateOf(seriesSkipIntroSec) }
    var savedOutroSec by remember(movie.id) { mutableLongStateOf(seriesSkipOutroSec) }
    var introSkippedForEp by remember(movie.id, currentEpIdx) { mutableStateOf(false) }
    var outroTriggeredForEp by remember(movie.id, currentEpIdx) { mutableStateOf(false) }
    var pendingResumeSec by remember(movie.id, episodeIndex) {
        mutableDoubleStateOf(if (!isLive && initialPositionSec > 5L) initialPositionSec.toDouble() else 0.0)
    }
    var toastMessage by remember { mutableStateOf<String?>(null) }
    var isPaused by remember { mutableStateOf(false) }
    var speedIdx by remember { mutableIntStateOf(0) }
    var aspectIdx by remember { mutableIntStateOf(0) }
    var danmakuEnabled by remember { mutableStateOf(false) }
    var danmakuItems by remember(movie.id, currentEpIdx) { mutableStateOf<List<DanmakuItem>>(emptyList()) }
    var subScaleIdx by remember { mutableIntStateOf(1) }
    var swapUvEnabled by remember { mutableStateOf(false) }
    var customSubUrl by remember { mutableStateOf("") }
    var showSourceDrawer by remember { mutableStateOf(false) }
    var showEpisodeDrawer by remember { mutableStateOf(false) }
    var showToolsDrawer by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var mpvReady by remember { mutableStateOf(false) }

    val aspectModes = remember { listOf("自适应", "铺满", "16:9", "4:3") }
    fun applyAspectMode(idx: Int) {
        if (!mpvReady) return
        runCatching {
            when (idx) {
                0 -> {
                    MPVLib.setPropertyString("video-aspect-override", "-1")
                    MPVLib.setPropertyDouble("panscan", 0.0)
                }
                1 -> {
                    MPVLib.setPropertyString("video-aspect-override", "-1")
                    MPVLib.setPropertyDouble("panscan", 1.0)
                }
                2 -> {
                    MPVLib.setPropertyDouble("panscan", 0.0)
                    MPVLib.setPropertyString("video-aspect-override", "16:9")
                }
                3 -> {
                    MPVLib.setPropertyDouble("panscan", 0.0)
                    MPVLib.setPropertyString("video-aspect-override", "4:3")
                }
            }
        }
    }

    var positionSec by remember { mutableDoubleStateOf(0.0) }
    var durationSec by remember { mutableDoubleStateOf(0.0) }
    var isBuffering by remember { mutableStateOf(true) }
    var isSeeking by remember { mutableStateOf(false) }
    var dpadSeeking by remember { mutableStateOf(false) }
    var dpadSeekTick by remember { mutableIntStateOf(0) }
    var seekSliderValue by remember { mutableFloatStateOf(0f) }
    var cacheSpeedBytes by remember { mutableDoubleStateOf(0.0) }
    var cachePercent by remember { mutableIntStateOf(0) }
    var bufferedSec by remember { mutableDoubleStateOf(0.0) }

    val sliderInteractionSource = remember { MutableInteractionSource() }
    val isSliderFocused by sliderInteractionSource.collectIsFocusedAsState()
    val seekFocusRequester = remember { FocusRequester() }
    val cleanScreenFocusRequester = remember { FocusRequester() }

    // 控制栏显示时焦点自动落到进度条；清屏时焦点落到隐形接收器以便按任意方向键/OK重新唤出
    LaunchedEffect(showControls, showSourceDrawer, showEpisodeDrawer, showToolsDrawer) {
        delay(80)
        if (showControls && !showSourceDrawer && !showEpisodeDrawer && !showToolsDrawer) {
            runCatching { seekFocusRequester.requestFocus() }
        } else if (!showControls) {
            runCatching { cleanScreenFocusRequester.requestFocus() }
        }
    }

    // 开启弹幕时按片名和集数异步拉取在线弹幕
    LaunchedEffect(danmakuEnabled, movie.title, currentEpIdx) {
        if (danmakuEnabled && !isLive) {
            val fetched = DanmakuRepository.fetchDanmaku(movie.title, currentEpIdx)
            danmakuItems = fetched
            toastMessage = if (fetched.isNotEmpty()) "已加载 ${fetched.size} 条弹幕" else "暂未匹配到该集弹幕"
        }
    }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(2200)
            toastMessage = null
        }
    }

    fun commitSeek(fraction: Float) {
        if (mpvReady && durationSec > 0.0) {
            val target = (fraction.coerceIn(0f, 1f) * durationSec)
            positionSec = target
            runCatching {
                MPVLib.command("seek", target.toString(), "absolute+keyframes")
            }
        }
        isSeeking = false
        dpadSeeking = false
    }

    // 遥控器连续按左右键快进/快退防抖：停手 260ms 后立刻跳转
    LaunchedEffect(dpadSeekTick) {
        if (dpadSeeking && dpadSeekTick > 0) {
            delay(260)
            commitSeek(seekSliderValue)
        }
    }

    val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
    val currentLine = allLines.getOrNull(activeLineIdx) ?: allLines.firstOrNull()
    val currentEpisode = currentLine?.episodes?.find { it.index == currentEpIdx }
        ?: currentLine?.episodes?.getOrNull((currentEpIdx - 1).coerceAtLeast(0))
        ?: currentLine?.episodes?.firstOrNull()
    val rawStreamUrl = currentEpisode?.streamUrl ?: "https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"
    val streamUrl = remember(rawStreamUrl, adFilterEnabled, isLive) {
        if (isLive) rawStreamUrl else LocalAdFilterProxy.wrapIfEnabled(rawStreamUrl, adFilterEnabled)
    }

    fun switchToNextEpisode(autoTriggered: Boolean = false): Boolean {
        val epList = currentLine?.episodes ?: emptyList()
        val pos = epList.indexOfFirst { it.index == currentEpIdx }
        if (pos >= 0 && pos + 1 < epList.size) {
            if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            currentEpIdx = epList[pos + 1].index
            pendingResumeSec = 0.0
            toastMessage = if (autoTriggered) "自动连播：${epList[pos + 1].title}" else "切换到：${epList[pos + 1].title}"
            return true
        }
        return false
    }

    fun switchToPrevEpisode(): Boolean {
        val epList = currentLine?.episodes ?: emptyList()
        val pos = epList.indexOfFirst { it.index == currentEpIdx }
        if (pos > 0) {
            if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            currentEpIdx = epList[pos - 1].index
            pendingResumeSec = 0.0
            toastMessage = "切换到：${epList[pos - 1].title}"
            return true
        }
        return false
    }

    // 监听手机局域网无线遥控器的播控指令
    LaunchedEffect(mpvReady, currentLine, currentEpIdx) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PlayerAction) {
                when (cmd.action) {
                    "toggle_pause" -> {
                        isPaused = !isPaused
                        if (mpvReady) runCatching { MPVLib.setPropertyBoolean("pause", isPaused) }
                        if (isPaused && !isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                    }
                    "seek_fwd" -> if (mpvReady) runCatching { MPVLib.command("seek", "10", "relative+keyframes") }
                    "seek_rew" -> if (mpvReady) runCatching { MPVLib.command("seek", "-10", "relative+keyframes") }
                    "next_ep" -> switchToNextEpisode(false)
                    "back" -> {
                        if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                        onBack()
                    }
                }
            }
        }
    }

    // 后台并发聚合全网 15 个站点的同名影片直链线路（不中断当前播放）
    LaunchedEffect(movie.id) {
        if (onLoadCrossSiteLines != null) {
            isDiscoveringLines = true
            val merged = runCatching { onLoadCrossSiteLines() }.getOrNull()
            if (!merged.isNullOrEmpty()) {
                allLines = merged
            }
            isDiscoveringLines = false
        }
    }

    // 遥控器/系统返回键：先关抽屉 -> 第一次按返回清屏 -> 清屏后再按一次保存进度并返回上一页
    BackHandler(enabled = true) {
        when {
            showSourceDrawer -> showSourceDrawer = false
            showEpisodeDrawer -> showEpisodeDrawer = false
            showToolsDrawer -> showToolsDrawer = false
            showControls -> showControls = false
            else -> {
                if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                onBack()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!isLive && positionSec > 2.0) {
                onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            }
            if (mpvReady) {
                runCatching { MPVLib.destroy() }
            }
        }
    }

    LaunchedEffect(streamUrl, mpvReady) {
        if (mpvReady) {
            isBuffering = true
            positionSec = 0.0
            durationSec = 0.0
            runCatching {
                MPVLib.command("loadfile", streamUrl)
            }
        }
    }

    // 每 250ms 同步 MPV 实时播放进度、总时长、缓冲状态与实时下载速度；定期保存断点 & 片尾自动连播
    LaunchedEffect(mpvReady) {
        var tick = 0
        while (mpvReady) {
            runCatching {
                val pos = MPVLib.getPropertyDouble("time-pos") ?: 0.0
                val dur = MPVLib.getPropertyDouble("duration") ?: 0.0
                val cachePaused = MPVLib.getPropertyBoolean("paused-for-cache") ?: false
                val speed = MPVLib.getPropertyDouble("cache-speed")
                    ?: MPVLib.getPropertyInt("cache-speed")?.toDouble()
                    ?: 0.0
                val bufState = MPVLib.getPropertyInt("cache-buffering-state") ?: 0
                val demuxBuf = MPVLib.getPropertyDouble("demuxer-cache-duration") ?: 0.0
                cacheSpeedBytes = speed.coerceAtLeast(0.0)
                cachePercent = bufState.coerceIn(0, 100)
                bufferedSec = demuxBuf.coerceAtLeast(0.0)
                if (!isSeeking && !dpadSeeking) {
                    positionSec = pos.coerceAtLeast(0.0)
                    durationSec = dur.coerceAtLeast(0.0)
                    seekSliderValue = if (dur > 0.0) (pos / dur).toFloat().coerceIn(0f, 1f) else 0f
                }
                // 断点续播 / 切换线路后自动跳回进度
                if (pendingResumeSec > 3.0 && dur > pendingResumeSec) {
                    val target = pendingResumeSec
                    pendingResumeSec = 0.0
                    introSkippedForEp = true
                    toastMessage = "已为您从 ${formatTimecode(target)} 续播"
                    runCatching { MPVLib.command("seek", target.toString(), "absolute+keyframes") }
                } else if (!isLive && !introSkippedForEp && savedIntroSec > 5L && dur > savedIntroSec + 15 && pos in 0.5..(savedIntroSec - 2).toDouble()) {
                    // 按剧自动跳过片头
                    introSkippedForEp = true
                    toastMessage = "已按本剧记忆跳过片头 (${formatTimecode(savedIntroSec.toDouble())})"
                    runCatching { MPVLib.command("seek", savedIntroSec.toString(), "absolute+keyframes") }
                }
                // 每 8 秒自动保存精确断点到 SQLite + SharedPreferences
                tick++
                if (!isLive && tick % 32 == 0 && pos > 5.0) {
                    onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                }
                // 按剧自动跳过片尾连播下一集
                if (!isLive && !outroTriggeredForEp && savedOutroSec > 5L && dur > savedOutroSec + 30 && pos >= dur - savedOutroSec && !isPaused) {
                    outroTriggeredForEp = true
                    if (!switchToNextEpisode(autoTriggered = true)) {
                        toastMessage = "已到本剧片尾"
                    }
                } else if (!isLive && dur > 30.0 && pos >= dur - 1.8 && !isPaused) {
                    switchToNextEpisode(autoTriggered = true)
                }
                isBuffering = cachePaused || (pos <= 0.1 && !isPaused)
            }
            delay(250)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures { showControls = !showControls }
            }
    ) {
        // 清屏状态下的隐形遥控器按键接收器：按方向键/OK/菜单立刻唤出控制栏
        if (!showControls) {
            Box(
                modifier = Modifier
                    .size(1.dp)
                    .focusRequester(cleanScreenFocusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown) {
                            when (event.nativeKeyEvent.keyCode) {
                                AndroidKeyEvent.KEYCODE_DPAD_UP -> {
                                    if (isLive) switchToPrevEpisode() else showControls = true
                                    true
                                }
                                AndroidKeyEvent.KEYCODE_DPAD_DOWN -> {
                                    if (isLive) switchToNextEpisode(false) else showControls = true
                                    true
                                }
                                AndroidKeyEvent.KEYCODE_DPAD_LEFT,
                                AndroidKeyEvent.KEYCODE_DPAD_RIGHT,
                                AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                                AndroidKeyEvent.KEYCODE_ENTER,
                                AndroidKeyEvent.KEYCODE_MENU -> {
                                    showControls = true
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    }
                    .focusable()
            )
        }
        // MPV 原生视频渲染图层
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.setFormat(PixelFormat.RGBA_8888)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            runCatching {
                                MPVLib.create(ctx.applicationContext)
                                // 优先走电视系统原生硬解直出通道 (mediacodec_embed)，彻底绕过部分电视盒子 GPU OpenGL ES 偏蓝/红蓝反转问题
                                if (hwDecode) {
                                    MPVLib.setOptionString("vo", "mediacodec_embed,gpu")
                                    MPVLib.setOptionString("hwdec", "mediacodec,mediacodec-copy,auto-safe")
                                } else {
                                    MPVLib.setOptionString("vo", "gpu")
                                    MPVLib.setOptionString("hwdec", "no")
                                }
                                MPVLib.setOptionString("gpu-context", "android")
                                MPVLib.setOptionString("scale", "bilinear")
                                MPVLib.setOptionString("cscale", "bilinear")
                                MPVLib.setOptionString("dscale", "bilinear")
                                MPVLib.setOptionString("ytdl", "no")
                                MPVLib.setOptionString("tls-verify", "no")
                                MPVLib.setOptionString("hr-seek", "no")
                                MPVLib.setOptionString("video-sync", "audio")
                                MPVLib.setOptionString("vd-lavc-threads", "4")
                                // 色彩还原保护：避免 HDR/广色域在普通电视上偏色/发灰
                                MPVLib.setOptionString("tone-mapping", "hable")
                                MPVLib.setOptionString("hdr-compute-peak", "no")
                                // 秒开起播 + 极速快进恢复（0.2s 有帧即播 + 小块流读取 + fastseek）
                                MPVLib.setOptionString("cache", "yes")
                                MPVLib.setOptionString("cache-pause", "yes")
                                MPVLib.setOptionString("cache-pause-initial", "no")
                                MPVLib.setOptionString("cache-pause-wait", "0.2")
                                MPVLib.setOptionString("stream-buffer-size", "128KiB")
                                MPVLib.setOptionString("demuxer-seekable-cache", "yes")
                                MPVLib.setOptionString("force-seekable", "yes")
                                MPVLib.setOptionString("demuxer-readahead-secs", "45")
                                MPVLib.setOptionString("demuxer-max-bytes", "96MiB")
                                MPVLib.setOptionString("demuxer-max-back-bytes", "48MiB")
                                MPVLib.setOptionString("demuxer-lavf-probesize", "200000")
                                MPVLib.setOptionString("demuxer-lavf-analyzeduration", "0.2")
                                MPVLib.setOptionString(
                                    "demuxer-lavf-o",
                                    "fflags=+nobuffer+fastseek,http_persistent=1,http_multiple=1,reconnect=1,reconnect_streamed=1,reconnect_delay_max=2,rw_timeout=5000000"
                                )
                                MPVLib.setOptionString(
                                    "user-agent",
                                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
                                )
                                MPVLib.init()
                                MPVLib.attachSurface(holder.surface)
                                mpvReady = true
                            }
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int
                        ) {
                            if (mpvReady) {
                                runCatching {
                                    MPVLib.setPropertyString("android-surface-size", "${width}x${height}")
                                }
                            }
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            if (mpvReady) {
                                runCatching { MPVLib.detachSurface() }
                            }
                        }
                    })
                }
            }
        )

        // 在线弹幕渲染层（屏幕上方 1/3，不挡底部字幕）
        DanmakuOverlay(
            items = danmakuItems,
            positionSec = positionSec,
            enabled = danmakuEnabled && !isLive
        )

        // 起播/缓冲/拉动进度条时的中央液态玻璃提示胶囊（带实时缓冲网速）
        if (isBuffering || isSeeking || dpadSeeking) {
            val previewSec = if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
            val speedText = if (cacheSpeedBytes > 1024.0) formatSpeed(cacheSpeedBytes) else "连接中..."
            val centerText = when {
                isSeeking || dpadSeeking -> {
                    val totalStr = if (durationSec > 0) formatTimecode(durationSec) else "--:--"
                    "${formatTimecode(previewSec)} / $totalStr  ·  缓冲 $speedText"
                }
                cachePercent in 1..99 -> "正在缓冲 ${cachePercent}%  ·  $speedText"
                else -> "正在缓冲视频流  ·  $speedText"
            }
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(CircleShape)
                    .background(Color(0xDD0E1320))
                    .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                    .padding(horizontal = 22.dp, vertical = 11.dp)
            ) {
                Text(
                    text = centerText,
                    color = CineDeckColors.TextPrimary,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 顶部悬浮液态玻璃胶囊
        if (showControls) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .tvFocusClickable(shape = CircleShape) { onBack() }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "返回",
                            tint = CineDeckColors.TextPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .height(40.dp)
                            .liquidGlassPill(false)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "${movie.title}${currentEpisode?.let { " · ${it.title}" } ?: ""}",
                            color = CineDeckColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (hwDecode) "MPV · 硬解" else "MPV · 软解",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // 右上角清晰度、实时缓冲速度与延迟铭牌
                Row(
                    modifier = Modifier
                        .height(40.dp)
                        .liquidGlassPill(false)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                    val netInfo = if (cacheSpeedBytes > 1024.0) formatSpeed(cacheSpeedBytes) else "${currentLine?.pingMs ?: 38}ms"
                    Text(
                        text = "${movie.quality} · $netInfo",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        // 续播/连播/换台轻量提示胶囊
        toastMessage?.let { msg ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp)
                    .clip(CircleShape)
                    .background(Color(0xE60E1320))
                    .border(1.dp, Color(0xFF7DD3FC).copy(alpha = 0.45f), CircleShape)
                    .padding(horizontal = 20.dp, vertical = 9.dp)
            ) {
                Text(msg, color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }

        // 右侧悬浮「字幕与片头片尾」工具抽屉（支持外挂 SRT/ASS/VTT 与按剧记住片头片尾）
        if (showToolsDrawer) {
            val subScales = listOf(0.8, 1.0, 1.3)
            val subLabels = listOf("小字", "标准", "大字")
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 24.dp)
                    .width(350.dp)
                    .liquidGlassSurface(RoundedCornerShape(26.dp), elevated = true)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("字幕与片头片尾设置", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Box(
                        modifier = Modifier
                            .tvFocusClickable(shape = CircleShape) { showToolsDrawer = false }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("完成", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                    }
                }

                // 按剧记住片头 / 片尾
                Text(
                    "本剧记忆：片头 ${if (savedIntroSec > 0) "${savedIntroSec}s" else "未设"} · 片尾 ${if (savedOutroSec > 0) "剩${savedOutroSec}s跳过" else "未设"}",
                    color = CineDeckColors.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                val sec = positionSec.toLong().coerceAtLeast(1L)
                                savedIntroSec = sec
                                onSaveSeriesSkipIntro(sec)
                                toastMessage = "已记住本剧片头：${formatTimecode(sec.toDouble())}"
                            }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("设当前为片头", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                val rem = (durationSec - positionSec).toLong().coerceAtLeast(5L)
                                savedOutroSec = rem
                                onSaveSeriesSkipOutro(rem)
                                toastMessage = "已记住本剧片尾：最后 ${rem}s 自动跳下一集"
                            }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("设当前为片尾", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                    }
                }
                if (savedIntroSec > 0L || savedOutroSec > 0L) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(32.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                savedIntroSec = 0L
                                savedOutroSec = 0L
                                onSaveSeriesSkipIntro(0L)
                                onSaveSeriesSkipOutro(0L)
                                toastMessage = "已清除本剧片头片尾记忆"
                            }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("清除本剧片头片尾记忆", color = CineDeckColors.TextSecondary, fontSize = 11.sp)
                    }
                }

                // 色彩矫正开关（针对极个别红蓝通道颠倒的电视盒子，一键秒纠偏）
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .tvFocusClickable(shape = CircleShape) {
                            swapUvEnabled = !swapUvEnabled
                            if (mpvReady) {
                                runCatching { MPVLib.command("vf", "toggle", "lavfi=[swapuv]") }
                            }
                            toastMessage = if (swapUvEnabled) "已开启红蓝通道矫正" else "已恢复默认色彩通道"
                        }
                        .liquidGlassPill(selected = swapUvEnabled),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (swapUvEnabled) "红蓝偏色矫正：已开启" else "画面偏蓝？点此一键矫正色彩",
                        color = if (swapUvEnabled) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                // 字幕轨道与外挂字幕（SRT / ASS / VTT）
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                if (mpvReady) runCatching { MPVLib.command("cycle", "sub") }
                                toastMessage = "已切换内置字幕轨"
                            }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("切换内置字幕", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .tvFocusClickable(shape = CircleShape) {
                                subScaleIdx = (subScaleIdx + 1) % subScales.size
                                if (mpvReady) runCatching { MPVLib.setPropertyDouble("sub-scale", subScales[subScaleIdx]) }
                                toastMessage = "字幕字号：${subLabels[subScaleIdx]}"
                            }
                            .liquidGlassPill(false),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("字号：${subLabels[subScaleIdx]}", color = CineDeckColors.TextPrimary, fontSize = 11.sp)
                    }
                }

                OutlinedTextField(
                    value = customSubUrl,
                    onValueChange = { customSubUrl = it },
                    placeholder = { Text("输入外挂字幕 URL/路径 (.srt/.ass/.vtt)", color = CineDeckColors.TextMuted, fontSize = 11.sp) },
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
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .tvFocusClickable(shape = CircleShape) {
                            val u = customSubUrl.trim()
                            if (u.isNotEmpty() && mpvReady) {
                                runCatching { MPVLib.command("sub-add", u, "select") }
                                toastMessage = "已加载外挂字幕"
                                showToolsDrawer = false
                            } else {
                                toastMessage = "请先输入 .srt / .ass / .vtt 字幕地址"
                            }
                        }
                        .liquidGlassPill(selected = true),
                    contentAlignment = Alignment.Center
                ) {
                    Text("加载外挂字幕", color = CineDeckColors.DeepNight, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        // 右侧悬浮选集抽屉（看剧无需退出播放器）
        if (showEpisodeDrawer) {
            val epList = currentLine?.episodes ?: emptyList()
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 24.dp)
                    .width(340.dp)
                    .heightIn(max = 420.dp)
                    .liquidGlassSurface(RoundedCornerShape(26.dp), elevated = true)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (isLive) "直播频道（共 ${epList.size} 台）" else "快速选集（共 ${epList.size} 集）",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Box(
                        modifier = Modifier
                            .tvFocusClickable(shape = CircleShape) { showEpisodeDrawer = false }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("完成", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                    }
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(if (isLive) 136.dp else 90.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(epList) { ep ->
                        val selected = ep.index == currentEpIdx
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                                    currentEpIdx = ep.index
                                    pendingResumeSec = 0.0
                                    showEpisodeDrawer = false
                                }
                                .liquidGlassPill(selected = selected)
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = ep.title,
                                color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // 右侧悬浮切源液态玻璃抽屉（聚合全网多站点同名直链线路，可滚动）
        if (showSourceDrawer) {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 24.dp)
                    .width(320.dp)
                    .heightIn(max = 420.dp)
                    .liquidGlassSurface(RoundedCornerShape(26.dp), elevated = true)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isDiscoveringLines) "切换线路（正在聚合全网...）" else "全网线路（共 ${allLines.size} 条）",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Box(
                        modifier = Modifier
                            .tvFocusClickable(shape = CircleShape) { showSourceDrawer = false }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            "完成",
                            color = CineDeckColors.TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    itemsIndexed(allLines) { idx, line ->
                        val selected = idx == activeLineIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .tvFocusClickable(shape = CircleShape, focusScale = 1.03f) {
                                    if (idx != activeLineIdx) {
                                        pendingResumeSec = positionSec
                                        activeLineIdx = idx
                                    }
                                    showSourceDrawer = false
                                }
                                .liquidGlassPill(selected = selected)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = line.name,
                                color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = line.pingMs?.let { "${it}ms" } ?: "${line.episodes.size}集",
                                color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextSecondary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }

        // 底部悬浮液态玻璃播控条（含实时进度时间条）
        if (showControls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 18.dp)
                    .liquidGlassSurface(RoundedCornerShape(26.dp), elevated = true)
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // 播放时间条 + 左右等宽时间码 + 实时缓冲速度（自绘无焦点冲突，完美支持遥控器左右键 + 触屏拖动）
                val seekFocusBrush = remember {
                    Brush.linearGradient(
                        listOf(Color(0xFF7DD3FC), Color.White, Color(0xFF38BDF8))
                    )
                }
                var trackWidthPx by remember { mutableIntStateOf(1) }
                val bufferedFraction = if (durationSec > 0.0) {
                    ((positionSec + bufferedSec) / durationSec).toFloat().coerceIn(0f, 1f)
                } else 0f

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(CircleShape)
                        .then(
                            if (isSliderFocused) {
                                Modifier
                                    .background(Color(0xFF38BDF8).copy(alpha = 0.16f))
                                    .border(2.2.dp, seekFocusBrush, CircleShape)
                            } else {
                                Modifier
                            }
                        )
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown) {
                                when (event.nativeKeyEvent.keyCode) {
                                    AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                                        if (durationSec > 0.0) {
                                            val step = (5.0 / durationSec).toFloat().coerceIn(0.008f, 0.12f)
                                            dpadSeeking = true
                                            seekSliderValue = (seekSliderValue + step).coerceIn(0f, 1f)
                                            dpadSeekTick++
                                        } else if (mpvReady) {
                                            runCatching { MPVLib.command("seek", "5", "relative+keyframes") }
                                        }
                                        true
                                    }
                                    AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                                        if (durationSec > 0.0) {
                                            val step = (5.0 / durationSec).toFloat().coerceIn(0.008f, 0.12f)
                                            dpadSeeking = true
                                            seekSliderValue = (seekSliderValue - step).coerceIn(0f, 1f)
                                            dpadSeekTick++
                                        } else if (mpvReady) {
                                            runCatching { MPVLib.command("seek", "-5", "relative+keyframes") }
                                        }
                                        true
                                    }
                                    AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                                    AndroidKeyEvent.KEYCODE_ENTER -> {
                                        if (dpadSeeking) {
                                            commitSeek(seekSliderValue)
                                            true
                                        } else {
                                            isPaused = !isPaused
                                            if (mpvReady) {
                                                runCatching { MPVLib.setPropertyBoolean("pause", isPaused) }
                                            }
                                            true
                                        }
                                    }
                                    else -> false
                                }
                            } else {
                                false
                            }
                        }
                        .focusRequester(seekFocusRequester)
                        .focusable(interactionSource = sliderInteractionSource)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = formatTimecode(
                            if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
                        ),
                        color = CineDeckColors.TextPrimary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    // 自绘液态玻璃进度轨道（带缓冲条 + 发光进度点，不抢遥控器焦点）
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp)
                            .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    val f = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                    seekSliderValue = f
                                    commitSeek(f)
                                }
                            }
                            .pointerInput(Unit) {
                                detectHorizontalDragGestures(
                                    onDragStart = {
                                        isSeeking = true
                                        dpadSeeking = false
                                    },
                                    onHorizontalDrag = { change, _ ->
                                        change.consume()
                                        seekSliderValue = (change.position.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                    },
                                    onDragEnd = { commitSeek(seekSliderValue) },
                                    onDragCancel = { isSeeking = false }
                                )
                            },
                        contentAlignment = Alignment.CenterStart
                    ) {
                        // 底轨
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(if (isSliderFocused) 6.dp else 4.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.20f))
                        )
                        // 已缓冲轨道（半透明冰蓝）
                        if (bufferedFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(bufferedFraction)
                                    .height(if (isSliderFocused) 6.dp else 4.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF7DD3FC).copy(alpha = 0.35f))
                            )
                        }
                        // 当前播放进度
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(seekSliderValue.coerceIn(0f, 1f))
                                .height(if (isSliderFocused) 6.dp else 4.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isSliderFocused) Color(0xFF7DD3FC) else Color.White
                                )
                        )
                        // 进度圆点（聚焦时变大并带冰蓝光晕）
                        val thumbSize = if (isSliderFocused || isSeeking || dpadSeeking) 16.dp else 12.dp
                        val thumbOffsetX = with(androidx.compose.ui.platform.LocalDensity.current) {
                            ((trackWidthPx * seekSliderValue.coerceIn(0f, 1f)) - (thumbSize.toPx() / 2f))
                                .coerceIn(0f, (trackWidthPx - thumbSize.toPx()).coerceAtLeast(0f))
                                .toDp()
                        }
                        Box(
                            modifier = Modifier
                                .offset(x = thumbOffsetX)
                                .size(thumbSize)
                                .clip(CircleShape)
                                .background(if (isSliderFocused) Color(0xFFBAE6FD) else Color.White)
                                .border(
                                    width = if (isSliderFocused) 2.dp else 1.dp,
                                    color = if (isSliderFocused) Color.White else Color.White.copy(alpha = 0.7f),
                                    shape = CircleShape
                                )
                        )
                    }

                    val speedBadge = if (cacheSpeedBytes > 1024.0) {
                        formatSpeed(cacheSpeedBytes)
                    } else if (bufferedSec > 0.5) {
                        "+${bufferedSec.toInt()}s"
                    } else {
                        ""
                    }
                    if (speedBadge.isNotEmpty()) {
                        Text(
                            text = speedBadge,
                            color = Color(0xFF7DD3FC),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Text(
                        text = if (durationSec > 0) formatTimecode(durationSec) else "--:--",
                        color = CineDeckColors.TextSecondary,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // 控制按钮行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    isPaused = !isPaused
                                    if (mpvReady) {
                                        runCatching { MPVLib.setPropertyBoolean("pause", isPaused) }
                                    }
                                }
                                .liquidGlassPill(selected = true),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                                contentDescription = "播放/暂停",
                                tint = CineDeckColors.DeepNight,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    if (mpvReady) runCatching { MPVLib.command("seek", "-10", "relative+keyframes") }
                                }
                                .liquidGlassPill(false)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("-10s", color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        }

                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    if (mpvReady) runCatching { MPVLib.command("seek", "10", "relative+keyframes") }
                                }
                                .liquidGlassPill(false)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("+10s", color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val epList = currentLine?.episodes ?: emptyList()
                        if (epList.size > 1) {
                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .tvFocusClickable(shape = CircleShape) {
                                        showSourceDrawer = false
                                        showEpisodeDrawer = !showEpisodeDrawer
                                    }
                                    .liquidGlassPill(false)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(if (isLive) "换台" else "选集", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                            }
                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .tvFocusClickable(shape = CircleShape) { switchToNextEpisode(false) }
                                    .liquidGlassPill(false)
                                    .padding(horizontal = 14.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(if (isLive) "下一台" else "下一集", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                            }
                        }

                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    aspectIdx = (aspectIdx + 1) % aspectModes.size
                                    applyAspectMode(aspectIdx)
                                    toastMessage = "画面比例：${aspectModes[aspectIdx]}"
                                }
                                .liquidGlassPill(false)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(aspectModes[aspectIdx], color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                        }

                        if (!isLive) {
                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .tvFocusClickable(shape = CircleShape) {
                                        danmakuEnabled = !danmakuEnabled
                                    }
                                    .liquidGlassPill(selected = danmakuEnabled)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (danmakuEnabled) "弹幕 开" else "弹幕",
                                    color = if (danmakuEnabled) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                    fontSize = 12.sp
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .tvFocusClickable(shape = CircleShape) {
                                        showSourceDrawer = false
                                        showEpisodeDrawer = false
                                        showToolsDrawer = !showToolsDrawer
                                    }
                                    .liquidGlassPill(selected = showToolsDrawer)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "字幕/片头尾",
                                    color = if (showToolsDrawer) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                    fontSize = 12.sp
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .height(36.dp)
                                    .tvFocusClickable(shape = CircleShape) {
                                        speedIdx = (speedIdx + 1) % speeds.size
                                        if (mpvReady) {
                                            runCatching { MPVLib.setPropertyDouble("speed", speeds[speedIdx].toDouble()) }
                                        }
                                    }
                                    .liquidGlassPill(false)
                                    .padding(horizontal = 12.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("${speeds[speedIdx]}x", color = CineDeckColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                            }
                        }

                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .tvFocusClickable(shape = CircleShape) {
                                    showEpisodeDrawer = false
                                    showToolsDrawer = false
                                    showSourceDrawer = !showSourceDrawer
                                }
                                .liquidGlassPill(false)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (isDiscoveringLines) "切换线路 (${allLines.size}+)" else "切换线路 (${allLines.size})",
                                color = CineDeckColors.TextPrimary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }
}
