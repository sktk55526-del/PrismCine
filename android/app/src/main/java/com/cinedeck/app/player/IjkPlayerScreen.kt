package com.cinedeck.app.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.media.AudioManager
import android.net.TrafficStats
import android.os.Process
import android.view.KeyEvent as AndroidKeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.IptvRepository
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.tvFocusClickable
import kotlinx.coroutines.delay
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import tv.danmaku.ijk.media.player.misc.ITrackInfo

private fun ijkFormatTime(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format("%02d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}

private fun ijkFormatSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 1024.0) return "0 KB/s"
    val kb = bytesPerSec / 1024.0
    return if (kb >= 1024.0) String.format("%.2f MB/s", kb / 1024.0)
    else String.format("%.0f KB/s", kb)
}

/**
 * 轻量 IJKPlayer 备用播放内核（双核全能派第二引擎）：
 * - 专治国内非标 IPTV 直播源（FLV / RTMP / 奇葩 HLS）与冷门编码
 * - 支持硬件解码 (MediaCodec) / 软件解码自由切换
 * - 与 ExoPlayer 共享全套液态玻璃播控、全网 15 站切源、选集抽屉、弹幕、断点续播与清屏返回
 */
@kotlin.OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun IjkPlayerScreen(
    movie: UiMovie,
    episodeIndex: Int,
    lines: List<UiPlayLine>,
    hwDecode: Boolean,
    adFilterEnabled: Boolean = true,
    isLive: Boolean = false,
    initialPositionSec: Long = 0L,
    initialToastMessage: String? = null,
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
    var skipCountdownType by remember(movie.id, currentEpIdx) { mutableStateOf<String?>(null) }
    var skipCountdownSec by remember(movie.id, currentEpIdx) { mutableIntStateOf(0) }
    var sleepTimerMode by remember { mutableIntStateOf(0) }
    var sleepRemainingSec by remember { mutableIntStateOf(0) }
    var gestureHudLabel by remember { mutableStateOf<String?>(null) }
    var gestureHudProgress by remember { mutableStateOf<Float?>(null) }
    var longPressBoostSpeed by remember { mutableStateOf<Float?>(null) }
    var playerWidthPx by remember { mutableIntStateOf(1) }
    var playerHeightPx by remember { mutableIntStateOf(1) }
    var pendingResumeSec by remember(movie.id, episodeIndex) {
        mutableDoubleStateOf(if (!isLive && initialPositionSec > 5L) initialPositionSec.toDouble() else 0.0)
    }

    var toastMessage by remember(movie.id, episodeIndex, initialToastMessage) { mutableStateOf(initialToastMessage) }
    var isPaused by remember { mutableStateOf(false) }
    var speedIdx by remember { mutableIntStateOf(0) }
    var danmakuEnabled by remember { mutableStateOf(false) }
    var danmakuItems by remember(movie.id, currentEpIdx) { mutableStateOf<List<DanmakuItem>>(emptyList()) }
    var showSourceDrawer by remember { mutableStateOf(false) }
    var showEpisodeDrawer by remember { mutableStateOf(false) }
    var showToolsDrawer by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var lastControlActivityTick by remember { mutableIntStateOf(0) }

    var positionSec by remember { mutableDoubleStateOf(0.0) }
    var durationSec by remember { mutableDoubleStateOf(0.0) }
    var isBuffering by remember { mutableStateOf(true) }
    var isPrepared by remember { mutableStateOf(false) }
    var isSeeking by remember { mutableStateOf(false) }
    var dpadSeeking by remember { mutableStateOf(false) }
    var dpadSeekTick by remember { mutableIntStateOf(0) }
    var dpadSeekStreak by remember { mutableIntStateOf(0) }
    var seekSliderValue by remember { mutableFloatStateOf(0f) }
    var netSpeedBytes by remember { mutableDoubleStateOf(0.0) }

    val context = LocalContext.current
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var currentVolume by remember { mutableIntStateOf(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    var isMuted by remember { mutableStateOf(false) }
    var ijkAudioTracks by remember { mutableStateOf<List<Pair<Int, String>>>(emptyList()) }
    var selectedAudioTrackIdx by remember { mutableIntStateOf(-1) }

    val speeds = remember { listOf(1.0f, 1.25f, 1.5f, 2.0f) }
    val sliderInteractionSource = remember { MutableInteractionSource() }
    val isSliderFocused by sliderInteractionSource.collectIsFocusedAsState()
    val seekFocusRequester = remember { FocusRequester() }
    val backBtnFocusRequester = remember { FocusRequester() }
    val cleanScreenFocusRequester = remember { FocusRequester() }

    val surfaceHolderRef = remember { mutableStateOf<SurfaceHolder?>(null) }
    val playerRef = remember { mutableStateOf<IjkMediaPlayer?>(null) }

    val currentLine = allLines.getOrNull(activeLineIdx) ?: allLines.firstOrNull()
    val currentEpisode = currentLine?.episodes?.find { it.index == currentEpIdx }
        ?: currentLine?.episodes?.getOrNull((currentEpIdx - 1).coerceAtLeast(0))
        ?: currentLine?.episodes?.firstOrNull()
    val rawStreamUrl = currentEpisode?.streamUrl?.trim().orEmpty()
    val isPanStream = NetdiskPanRepository.isPanStreamUrl(rawStreamUrl)
    val isNetdiskOrCloudStream = isPanStream || CloudDriveRepository.isCloudStreamUrl(rawStreamUrl)
    val needsAsyncResolve = WebStreamSniffer.isSniffUrl(rawStreamUrl) || isNetdiskOrCloudStream
    var resolvedRawUrl by remember(rawStreamUrl) {
        mutableStateOf(if (needsAsyncResolve) "" else rawStreamUrl)
    }
    var isSniffing by remember(rawStreamUrl) {
        mutableStateOf(needsAsyncResolve)
    }
    var cloudRefreshAttempt by remember(rawStreamUrl) { mutableIntStateOf(0) }
    var manualPanModeTick by remember(rawStreamUrl) { mutableIntStateOf(0) }
    var bypassNetdiskProxy by remember(rawStreamUrl, manualPanModeTick) { mutableStateOf(false) }
    var panPreferTranscode by remember { mutableStateOf(NetdiskPanRepository.getPreferTranscode(context)) }
    var autoFailoverRequest by remember { mutableStateOf<Pair<Long, String>?>(null) }
    LaunchedEffect(rawStreamUrl, cloudRefreshAttempt, manualPanModeTick) {
        if (WebStreamSniffer.isSniffUrl(rawStreamUrl)) {
            isSniffing = true
            isBuffering = true
            toastMessage = "正在后台嗅探高清流…"
            val sniffed = WebStreamSniffer.sniff(context, rawStreamUrl)
            isSniffing = false
            if (!sniffed.isNullOrBlank()) {
                resolvedRawUrl = sniffed
            } else {
                resolvedRawUrl = ""
                isBuffering = false
                toastMessage = "高清流嗅探超时，请切换线路重试"
            }
        } else if (CloudDriveRepository.isCloudStreamUrl(rawStreamUrl)) {
            isSniffing = true
            isBuffering = true
            toastMessage = if (cloudRefreshAttempt > 0) "网盘直链已过期，正在自动续签…" else "正在获取网盘原画直链…"
            val cloudRes = CloudDriveRepository.resolveCloudStream(context, rawStreamUrl)
            isSniffing = false
            if (cloudRes != null && cloudRes.playableRawUrl.isNotBlank()) {
                resolvedRawUrl = cloudRes.playableRawUrl
            } else {
                resolvedRawUrl = ""
                isBuffering = false
                toastMessage = "网盘直链获取失败，请检查 Alist 服务或 Token"
            }
        } else if (isPanStream) {
            isSniffing = true
            isBuffering = true
            toastMessage = when {
                cloudRefreshAttempt > 0 -> "4K 直链已过期，正在自动重拉续播…"
                manualPanModeTick > 0 -> if (panPreferTranscode) "正在切换云端转码秒播流…" else "正在切换 6 线程原画直连…"
                else -> if (panPreferTranscode) "正在获取云端转码秒播流…" else "正在提取 4K 直链并启动 6 线程加速…"
            }
            if (cloudRefreshAttempt > 0 || manualPanModeTick > 0) {
                NetdiskPanRepository.invalidateResolveCache(rawStreamUrl)
            }
            val panRes = NetdiskPanRepository.resolvePanStream(context, rawStreamUrl)
            isSniffing = false
            if (!panRes.playableRawUrl.isNullOrBlank()) {
                resolvedRawUrl = panRes.playableRawUrl
            } else {
                resolvedRawUrl = ""
                isBuffering = false
                val errMsg = panRes.errorMessage ?: "网盘 4K 直链获取失败"
                toastMessage = errMsg
                autoFailoverRequest = System.nanoTime() to errMsg
            }
        } else {
            isSniffing = false
            resolvedRawUrl = rawStreamUrl
        }
    }
    val parsedStreamParts = remember(resolvedRawUrl) {
        val parts = resolvedRawUrl.split("|")
        val cleanUrl = parts.firstOrNull()?.trim().orEmpty()
        val hdrs = mutableMapOf<String, String>()
        var noProxy = false
        parts.drop(1).forEach { seg ->
            val idx = seg.indexOf('=')
            if (idx > 0) {
                val k = seg.substring(0, idx).trim()
                val rawV = seg.substring(idx + 1).trim()
                val v = if (k.equals("Cookie", ignoreCase = true)) rawV.replace("%7C", "|", ignoreCase = true) else rawV
                if (k.equals("NoProxy", ignoreCase = true)) {
                    noProxy = v == "1" || v.equals("true", ignoreCase = true)
                } else if (!k.equals("Subtitle", ignoreCase = true) && !k.equals("CloudPath", ignoreCase = true) && k.isNotEmpty() && v.isNotEmpty()) {
                    hdrs[k] = v
                }
            }
        }
        Triple(cleanUrl, hdrs, noProxy)
    }
    val noProxyFlag = parsedStreamParts.third
    val streamUrl = remember(parsedStreamParts.first, parsedStreamParts.second, adFilterEnabled, isLive, isNetdiskOrCloudStream, noProxyFlag, bypassNetdiskProxy) {
        val clean = parsedStreamParts.first
        if (clean.isEmpty()) ""
        else if (isNetdiskOrCloudStream && !noProxyFlag && !bypassNetdiskProxy) LocalNetdiskStreamProxy.wrapIfDirectNetdiskStream(clean, parsedStreamParts.second)
        else if (isNetdiskOrCloudStream || isLive || parsedStreamParts.second.isNotEmpty()) clean
        else LocalAdFilterProxy.wrapIfEnabled(clean, adFilterEnabled)
    }
    val isProxyBoosted = remember(streamUrl) { LocalNetdiskStreamProxy.isProxyUrl(streamUrl) }

    fun releasePlayer() {
        playerRef.value?.let { p ->
            runCatching {
                p.stop()
                p.release()
            }
        }
        playerRef.value = null
        isPrepared = false
    }

    fun startPlayback(url: String, holder: SurfaceHolder) {
        releasePlayer()
        isBuffering = true
        isPrepared = false
        val p = IjkMediaPlayer().apply {
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", if (hwDecode) 1L else 0L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 2L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "start-on-prepared", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "enable-accurate-seek", 0L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", if (isNetdiskOrCloudStream) 24L * 1024L * 1024L else 15L * 1024L * 1024L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", 3L)
            // 广电直播 MPEG-TS 流需要足够探测窗口才能完整识别 MP2 / AC-3 / E-AC-3 音轨
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", if (isLive) 1_048_576L else 409_600L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", if (isLive) 1_500_000L else 600_000L)
            val defaultUa = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"
            if (LocalNetdiskStreamProxy.isProxyUrl(url)) {
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", defaultUa)
            } else {
                val customUa = parsedStreamParts.second.entries
                    .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", customUa ?: defaultUa)
                val extraHdrs = parsedStreamParts.second.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
                if (extraHdrs.isNotEmpty()) {
                    val hdrStr = extraHdrs.entries.joinToString("\r\n") { "${it.key}: ${it.value}" } + "\r\n"
                    setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "headers", hdrStr)
                }
            }
            setAudioStreamType(AudioManager.STREAM_MUSIC)
            setDisplay(holder)
            setOnPreparedListener { mp ->
                isPrepared = true
                isBuffering = false
                val ijk = mp as? IjkMediaPlayer
                ijk?.setSpeed(speeds[speedIdx])
                if (isMuted) mp.setVolume(0f, 0f)
                val tracks = runCatching {
                    mp.trackInfo?.mapIndexedNotNull { idx, info ->
                        if (info.trackType == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                            val lang = info.language?.takeIf { it.isNotBlank() && it != "und" } ?: "音轨${idx + 1}"
                            idx to lang
                        } else null
                    }.orEmpty()
                }.getOrDefault(emptyList())
                ijkAudioTracks = tracks
                selectedAudioTrackIdx = runCatching { ijk?.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) ?: -1 }.getOrDefault(-1)
                if (isPaused) mp.pause() else mp.start()
            }
            setOnInfoListener { _, what, _ ->
                when (what) {
                    IMediaPlayer.MEDIA_INFO_BUFFERING_START -> isBuffering = true
                    IMediaPlayer.MEDIA_INFO_BUFFERING_END,
                    IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> isBuffering = false
                }
                false
            }
            setOnErrorListener { _, _, _ ->
                if (isNetdiskOrCloudStream && isProxyBoosted && !bypassNetdiskProxy) {
                    if (positionSec > 2.0) pendingResumeSec = positionSec
                    bypassNetdiskProxy = true
                    toastMessage = "当前网盘节点不支持并发，已自动切换直连模式…"
                    true
                } else if (
                    isNetdiskOrCloudStream &&
                    cloudRefreshAttempt < 1
                ) {
                    if (positionSec > 2.0) pendingResumeSec = positionSec
                    cloudRefreshAttempt += 1
                    true
                } else {
                    isBuffering = false
                    toastMessage = "当前线路解码失败，正在尝试切换备用线路…"
                    autoFailoverRequest = System.nanoTime() to "当前线路解码失败"
                    true
                }
            }
            runCatching {
                dataSource = url
                prepareAsync()
            }
        }
        playerRef.value = p
    }

    fun commitSeek(fraction: Float) {
        val p = playerRef.value
        if (p != null && isPrepared && durationSec > 0.0) {
            val targetMs = (fraction.coerceIn(0f, 1f) * durationSec * 1000.0).toLong()
            positionSec = targetMs / 1000.0
            runCatching { p.seekTo(targetMs) }
        }
        isSeeking = false
        dpadSeeking = false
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

    LaunchedEffect(streamUrl, surfaceHolderRef.value, isSniffing) {
        if (isSniffing) {
            isBuffering = true
            return@LaunchedEffect
        }
        if (streamUrl.isBlank()) {
            releasePlayer()
            isBuffering = false
            toastMessage = "当前暂无可用播放源，请尝试切换线路"
            return@LaunchedEffect
        }
        val h = surfaceHolderRef.value ?: return@LaunchedEffect
        startPlayback(streamUrl, h)
    }

    LaunchedEffect(dpadSeekTick) {
        if (dpadSeeking && dpadSeekTick > 0) {
            delay(260)
            commitSeek(seekSliderValue)
        }
    }

    LaunchedEffect(showControls, showSourceDrawer, showEpisodeDrawer, showToolsDrawer) {
        delay(80)
        if (showControls && !showSourceDrawer && !showEpisodeDrawer && !showToolsDrawer) {
            runCatching { seekFocusRequester.requestFocus() }
        } else if (!showControls) {
            runCatching { cleanScreenFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(2200)
            toastMessage = null
        }
    }

    LaunchedEffect(danmakuEnabled, movie.title, currentEpIdx) {
        if (danmakuEnabled && !isLive) {
            val fetched = DanmakuRepository.fetchDanmaku(movie.title, currentEpIdx)
            danmakuItems = fetched
            toastMessage = if (fetched.isNotEmpty()) "已加载 ${fetched.size} 条弹幕" else "暂未匹配到该集弹幕"
        }
    }

    // 夸克/UC 4K 连播预热（IJK 软解模式同样在 65% 或距结束 <60s 时静默转存下一集）
    val shouldPreResolveNextPan = remember(positionSec, durationSec, isLive) {
        !isLive && durationSec > 90.0 && (positionSec / durationSec >= 0.65 || (durationSec - positionSec) <= 60.0)
    }
    LaunchedEffect(shouldPreResolveNextPan, currentLine, currentEpIdx) {
        if (shouldPreResolveNextPan) {
            val epList = currentLine?.episodes ?: emptyList()
            val pos = epList.indexOfFirst { it.index == currentEpIdx }
            val nextUrl = if (pos >= 0 && pos + 1 < epList.size) epList[pos + 1].streamUrl else null
            if (NetdiskPanRepository.isPanStreamUrl(nextUrl)) {
                NetdiskPanRepository.preResolveNextEpisode(context, nextUrl)
            }
        }
    }

    LaunchedEffect(movie.id) {
        if (onLoadCrossSiteLines != null) {
            isDiscoveringLines = true
            val merged = runCatching { onLoadCrossSiteLines() }.getOrNull()
            if (!merged.isNullOrEmpty()) allLines = merged
            isDiscoveringLines = false
        }
    }

    LaunchedEffect(currentLine, currentEpIdx) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PlayerAction) {
                val p = playerRef.value
                when (cmd.action) {
                    "toggle_pause" -> {
                        isPaused = !isPaused
                        if (isPaused) runCatching { p?.pause() } else runCatching { p?.start() }
                    }
                    "seek_fwd" -> runCatching { p?.seekTo((p.currentPosition + 10_000L).coerceAtLeast(0L)) }
                    "seek_rew" -> runCatching { p?.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L)) }
                    "next_ep" -> switchToNextEpisode(false)
                    "back" -> {
                        if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                        onBack()
                    }
                }
            }
        }
    }

    var triedFailoverLines by remember(movie.id, currentEpIdx) { mutableStateOf(emptySet<Int>()) }
    var prefetchedNextForEp by remember(movie.id, currentEpIdx, activeLineIdx) { mutableStateOf(false) }

    fun tryAutoFailover(reason: String): Boolean {
        if (allLines.size <= 1 || triedFailoverLines.size >= 4) return false
        val candidates = allLines.withIndex()
            .filter { (idx, line) ->
                idx != activeLineIdx &&
                    idx !in triedFailoverLines &&
                    line.healthy &&
                    if (isLive) {
                        line.episodes.any { it.index == currentEpIdx && it.streamUrl.isNotBlank() }
                    } else {
                        val epUrl = line.episodes.find { it.index == currentEpIdx }?.streamUrl
                            ?: line.episodes.getOrNull((currentEpIdx - 1).coerceAtLeast(0))?.streamUrl
                            ?: if (currentEpIdx <= 1) line.episodes.firstOrNull()?.streamUrl else null
                        !epUrl.isNullOrBlank() &&
                            NetdiskPanRepository.requiredMissingCookieProvider(context, epUrl) == null
                    }
            }
            .sortedBy { it.value.pingMs ?: 9_999 }
        val best = candidates.firstOrNull() ?: return false
        if (!isLive && positionSec > 2.0) {
            pendingResumeSec = positionSec
        }
        triedFailoverLines = triedFailoverLines + activeLineIdx
        activeLineIdx = best.index
        toastMessage = "$reason，已自动无感切至「${best.value.name}」"
        return true
    }

    LaunchedEffect(autoFailoverRequest) {
        val req = autoFailoverRequest ?: return@LaunchedEffect
        tryAutoFailover(req.second)
    }

    LaunchedEffect(Unit) {
        val uid = Process.myUid()
        var lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        var lastTs = System.currentTimeMillis()
        var tick = 0
        var stallTicks = 0
        while (true) {
            val stallLimit = if (isLive) 18 else 120
            if (isBuffering && !isPaused && !isSeeking && !dpadSeeking && streamUrl.isNotBlank()) {
                stallTicks++
                if (stallTicks >= stallLimit) {
                    stallTicks = 0
                    tryAutoFailover(if (isLive) "当前直播源卡顿" else "当前线路卡顿")
                }
            } else {
                stallTicks = 0
            }
            val p = playerRef.value
            if (p != null && isPrepared) {
                val pos = (runCatching { p.currentPosition }.getOrDefault(0L) / 1000.0).coerceAtLeast(0.0)
                val dur = (runCatching { p.duration }.getOrDefault(0L) / 1000.0).coerceAtLeast(0.0)
                if (!isSeeking && !dpadSeeking) {
                    positionSec = pos
                    durationSec = dur
                    seekSliderValue = if (dur > 0.0) (pos / dur).toFloat().coerceIn(0f, 1f) else 0f
                }
                if (pendingResumeSec > 3.0 && dur > pendingResumeSec) {
                    val target = pendingResumeSec
                    pendingResumeSec = 0.0
                    introSkippedForEp = true
                    toastMessage = "已为您从 ${ijkFormatTime(target)} 续播"
                    runCatching { p.seekTo((target * 1000.0).toLong()) }
                } else if (!isLive && !introSkippedForEp && skipCountdownType == null && savedIntroSec > 5L && dur > savedIntroSec + 15 && pos in 0.5..(savedIntroSec - 2).toDouble()) {
                    introSkippedForEp = true
                    skipCountdownType = "intro"
                    skipCountdownSec = 3
                }
                if (!isLive && tick % 32 == 0 && pos > 5.0) {
                    onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                }
                if (!isLive && !isPaused && !prefetchedNextForEp && dur > 45.0) {
                    val outroOffset = if (savedOutroSec > 5L) savedOutroSec.toDouble() else 0.0
                    val effectiveRemaining = (dur - pos) - outroOffset
                    if (effectiveRemaining in 1.5..32.0) {
                        val epList = currentLine?.episodes ?: emptyList()
                        val curPos = epList.indexOfFirst { it.index == currentEpIdx }
                        val nextEp = if (curPos >= 0) epList.getOrNull(curPos + 1) else null
                        if (nextEp != null && nextEp.streamUrl.isNotBlank()) {
                            prefetchedNextForEp = true
                            when {
                                NetdiskPanRepository.isPanStreamUrl(nextEp.streamUrl) -> Unit
                                CloudDriveRepository.isCloudStreamUrl(nextEp.streamUrl) -> Unit
                                WebStreamSniffer.isSniffUrl(nextEp.streamUrl) -> {
                                    WebStreamSniffer.prefetch(context, nextEp.streamUrl)
                                    toastMessage = "已预加载下一集「${nextEp.title}」"
                                }
                                else -> {
                                    LocalAdFilterProxy.prefetchNextEpisode(nextEp.streamUrl)
                                    toastMessage = "已预加载下一集「${nextEp.title}」"
                                }
                            }
                        }
                    }
                }
                if (!isLive && !outroTriggeredForEp && skipCountdownType == null && savedOutroSec > 5L && dur > savedOutroSec + 30 && pos >= dur - savedOutroSec && !isPaused) {
                    outroTriggeredForEp = true
                    if (sleepTimerMode == 1) {
                        runCatching { p.pause() }
                        isPaused = true
                        onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                        toastMessage = "本集已播完，睡眠定时自动停止"
                        onBack()
                    } else {
                        skipCountdownType = "outro"
                        skipCountdownSec = 3
                    }
                } else if (!isLive && dur > 30.0 && pos >= dur - 1.5 && !isPaused) {
                    if (sleepTimerMode == 1) {
                        runCatching { p.pause() }
                        isPaused = true
                        onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                        toastMessage = "本集已播完，睡眠定时自动停止"
                        onBack()
                    } else {
                        switchToNextEpisode(autoTriggered = true)
                    }
                }
            }
            tick++
            if (tick % 2 == 0) {
                val nowRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                val nowTs = System.currentTimeMillis()
                val dt = (nowTs - lastTs).coerceAtLeast(1L)
                val uidSpeed = ((nowRx - lastRx).coerceAtLeast(0L) * 1000.0) / dt
                netSpeedBytes = if (isProxyBoosted) {
                    maxOf(uidSpeed, LocalNetdiskStreamProxy.currentSpeedBytesPerSec())
                } else {
                    uidSpeed
                }
                lastRx = nowRx
                lastTs = nowTs
            }
            delay(250)
        }
    }

    LaunchedEffect(skipCountdownType, skipCountdownSec) {
        val kind = skipCountdownType ?: return@LaunchedEffect
        if (skipCountdownSec > 0) {
            delay(1000L)
            skipCountdownSec -= 1
        } else {
            skipCountdownType = null
            if (kind == "intro") {
                runCatching { playerRef.value?.seekTo(savedIntroSec * 1000L) }
                toastMessage = "已自动跳过片头"
            } else if (kind == "outro") {
                if (!switchToNextEpisode(autoTriggered = true)) toastMessage = "已到本剧片尾"
            }
        }
    }

    LaunchedEffect(sleepTimerMode) {
        if (sleepTimerMode == 2 || sleepTimerMode == 3) {
            while (sleepRemainingSec > 0) {
                delay(1000L)
                sleepRemainingSec -= 1
            }
            runCatching { playerRef.value?.pause() }
            isPaused = true
            if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            toastMessage = "睡眠定时已到，已自动停止播放"
            onBack()
        }
    }

    LaunchedEffect(gestureHudLabel) {
        if (gestureHudLabel != null && longPressBoostSpeed == null) {
            delay(1100L)
            gestureHudLabel = null
            gestureHudProgress = null
        }
    }

    BackHandler(enabled = true) {
        when {
            skipCountdownType != null -> {
                skipCountdownType = null
                toastMessage = "已取消自动跳过"
            }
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
            releasePlayer()
        }
    }

    val hostActivity = remember(context) {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) break
            c = c.baseContext
        }
        c as? Activity
    }

    LaunchedEffect(showControls, isPaused, showSourceDrawer, showEpisodeDrawer, showToolsDrawer, isSeeking, dpadSeeking, lastControlActivityTick) {
        if (showControls && !isPaused && !showSourceDrawer && !showEpisodeDrawer && !showToolsDrawer && !isSeeking && !dpadSeeking) {
            delay(6_000L)
            showControls = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown) {
                    if (showControls) lastControlActivityTick++
                    when (ev.nativeKeyEvent.keyCode) {
                        AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            isPaused = !isPaused
                            if (isPaused) runCatching { playerRef.value?.pause() } else runCatching { playerRef.value?.start() }
                            toastMessage = if (isPaused) "⏸ 已暂停" else "▶ 继续播放"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
                            isPaused = false
                            runCatching { playerRef.value?.start() }
                            toastMessage = "▶ 继续播放"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            isPaused = true
                            runCatching { playerRef.value?.pause() }
                            toastMessage = "⏸ 已暂停"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            if (!isLive && durationSec > 5.0) {
                                playerRef.value?.let { p ->
                                    val target = (p.currentPosition + 15_000L).coerceAtMost((durationSec * 1000.0).toLong())
                                    runCatching { p.seekTo(target) }
                                }
                                toastMessage = "⏩ 快进 15 秒"
                            }
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> {
                            if (!isLive && durationSec > 5.0) {
                                playerRef.value?.let { p ->
                                    val target = (p.currentPosition - 15_000L).coerceAtLeast(0L)
                                    runCatching { p.seekTo(target) }
                                }
                                toastMessage = "⏪ 快退 15 秒"
                            }
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_CHANNEL_UP -> {
                            switchToPrevEpisode()
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_CHANNEL_DOWN -> {
                            switchToNextEpisode(false)
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MENU -> {
                            showControls = !showControls
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                false
            }
            .onSizeChanged {
                playerWidthPx = it.width.coerceAtLeast(1)
                playerHeightPx = it.height.coerceAtLeast(1)
            }
            .pointerInput(isLive, durationSec) {
                detectTapGestures(
                    onTap = { showControls = !showControls },
                    onDoubleTap = { offset ->
                        val fracX = offset.x / playerWidthPx.toFloat()
                        when {
                            !isLive && durationSec > 5.0 && fracX < 0.30f -> {
                                playerRef.value?.let { p ->
                                    val targetMs = (p.currentPosition - 10_000L).coerceAtLeast(0L)
                                    runCatching { p.seekTo(targetMs) }
                                }
                                gestureHudLabel = "⏪ 快退 10 秒"
                                gestureHudProgress = null
                            }
                            !isLive && durationSec > 5.0 && fracX > 0.70f -> {
                                playerRef.value?.let { p ->
                                    val targetMs = (p.currentPosition + 10_000L).coerceAtMost((durationSec * 1000.0).toLong())
                                    runCatching { p.seekTo(targetMs) }
                                }
                                gestureHudLabel = "⏩ 快进 10 秒"
                                gestureHudProgress = null
                            }
                            else -> {
                                isPaused = !isPaused
                                if (isPaused) runCatching { playerRef.value?.pause() } else runCatching { playerRef.value?.start() }
                                gestureHudLabel = if (isPaused) "⏸ 已暂停" else "▶ 继续播放"
                                gestureHudProgress = null
                            }
                        }
                    }
                )
            }
            .pointerInput(isLive, speedIdx) {
                val boostLevels = listOf(1.25f, 1.5f, 2.0f, 3.0f)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startX = down.position.x
                    val isLeftHalf = startX < playerWidthPx * 0.5f
                    var totalDx = 0f
                    var totalDy = 0f
                    var mode = 0
                    var startBrightness = hostActivity?.window?.attributes?.screenBrightness
                        ?.takeIf { it in 0f..1f } ?: 0.5f
                    var startVolFloat = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume.toFloat()
                    var boostLevelIdx = 2
                    var boostAccumDx = 0f
                    val touchSlop = viewConfiguration.touchSlop

                    val initialResult = withTimeoutOrNull(420L) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) return@withTimeoutOrNull "UP"
                            val d = change.positionChange()
                            totalDx += d.x
                            totalDy += d.y
                            if (abs(totalDy) > touchSlop && abs(totalDy) > abs(totalDx) * 1.2f) {
                                mode = if (isLeftHalf) 1 else 2
                                change.consume()
                                return@withTimeoutOrNull "VDRAG"
                            }
                            if (abs(totalDx) > touchSlop * 1.5f) {
                                return@withTimeoutOrNull "CANCEL"
                            }
                        }
                        "UP"
                    }

                    if (initialResult == null && !isLive) {
                        mode = 3
                        longPressBoostSpeed = boostLevels[boostLevelIdx]
                        runCatching { playerRef.value?.setSpeed(boostLevels[boostLevelIdx]) }
                        gestureHudLabel = "⚡ ${boostLevels[boostLevelIdx]}x 倍速快放（左右滑切换）"
                        gestureHudProgress = null
                    }

                    if (mode == 1 || mode == 2 || mode == 3) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            val d = change.positionChange()
                            change.consume()
                            when (mode) {
                                1 -> {
                                    val delta = -d.y / (playerHeightPx * 0.65f)
                                    startBrightness = (startBrightness + delta).coerceIn(0.02f, 1.0f)
                                    hostActivity?.window?.let { win ->
                                        val lp = win.attributes
                                        lp.screenBrightness = startBrightness
                                        win.attributes = lp
                                    }
                                    gestureHudLabel = "☀ 亮度 ${(startBrightness * 100).toInt()}%"
                                    gestureHudProgress = startBrightness
                                }
                                2 -> {
                                    val delta = -d.y / (playerHeightPx * 0.65f)
                                    startVolFloat = (startVolFloat + delta).coerceIn(0f, 1f)
                                    val targetVol = (startVolFloat * maxVolume).toInt().coerceIn(0, maxVolume)
                                    if (targetVol != currentVolume) {
                                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                                        currentVolume = targetVol
                                        if (targetVol > 0 && isMuted) { isMuted = false; runCatching { playerRef.value?.setVolume(1f, 1f) } }
                                    }
                                    gestureHudLabel = "🔊 音量 ${(startVolFloat * 100).toInt()}%"
                                    gestureHudProgress = startVolFloat
                                }
                                3 -> {
                                    boostAccumDx += d.x
                                    val stepPx = (playerWidthPx * 0.12f).coerceAtLeast(60f)
                                    if (boostAccumDx > stepPx && boostLevelIdx < boostLevels.lastIndex) {
                                        boostLevelIdx++
                                        boostAccumDx = 0f
                                        val spd = boostLevels[boostLevelIdx]
                                        longPressBoostSpeed = spd
                                        runCatching { playerRef.value?.setSpeed(spd) }
                                        gestureHudLabel = "⚡ ${spd}x 倍速快放（左右滑切换）"
                                    } else if (boostAccumDx < -stepPx && boostLevelIdx > 0) {
                                        boostLevelIdx--
                                        boostAccumDx = 0f
                                        val spd = boostLevels[boostLevelIdx]
                                        longPressBoostSpeed = spd
                                        runCatching { playerRef.value?.setSpeed(spd) }
                                        gestureHudLabel = "⚡ ${spd}x 倍速快放（左右滑切换）"
                                    }
                                }
                            }
                        }
                        if (mode == 3) {
                            longPressBoostSpeed = null
                            runCatching { playerRef.value?.setSpeed(speeds[speedIdx]) }
                            gestureHudLabel = null
                            gestureHudProgress = null
                        }
                    }
                }
            }
    ) {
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
                                AndroidKeyEvent.KEYCODE_DPAD_LEFT -> {
                                    if (!isLive && durationSec > 0.0) {
                                        dpadSeekStreak++
                                        val jumpSec = when {
                                            dpadSeekStreak >= 8 -> 45.0
                                            dpadSeekStreak >= 4 -> 20.0
                                            else -> 10.0
                                        }
                                        val step = (jumpSec / durationSec).toFloat().coerceIn(0.008f, 0.15f)
                                        dpadSeeking = true
                                        seekSliderValue = (seekSliderValue - step).coerceIn(0f, 1f)
                                        dpadSeekTick++
                                    } else {
                                        showControls = true
                                    }
                                    true
                                }
                                AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> {
                                    if (!isLive && durationSec > 0.0) {
                                        dpadSeekStreak++
                                        val jumpSec = when {
                                            dpadSeekStreak >= 8 -> 45.0
                                            dpadSeekStreak >= 4 -> 20.0
                                            else -> 10.0
                                        }
                                        val step = (jumpSec / durationSec).toFloat().coerceIn(0.008f, 0.15f)
                                        dpadSeeking = true
                                        seekSliderValue = (seekSliderValue + step).coerceIn(0f, 1f)
                                        dpadSeekTick++
                                    } else {
                                        showControls = true
                                    }
                                    true
                                }
                                AndroidKeyEvent.KEYCODE_DPAD_CENTER,
                                AndroidKeyEvent.KEYCODE_ENTER -> {
                                    if (dpadSeeking) {
                                        dpadSeekStreak = 0
                                        commitSeek(seekSliderValue)
                                    } else showControls = true
                                    true
                                }
                                AndroidKeyEvent.KEYCODE_MENU -> {
                                    showControls = true
                                    true
                                }
                                else -> false
                            }
                        } else false
                    }
                    .focusable()
            )
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    keepScreenOn = true
                    holder.setFormat(PixelFormat.RGBA_8888)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surfaceHolderRef.value = holder
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            surfaceHolderRef.value = null
                            releasePlayer()
                        }
                    })
                }
            }
        )

        DanmakuOverlay(items = danmakuItems, positionSec = positionSec, enabled = danmakuEnabled && !isLive)

        if (isBuffering || isSeeking || dpadSeeking) {
            val previewSec = if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
            val speedText = if (netSpeedBytes > 1024.0) ijkFormatSpeed(netSpeedBytes) else "连接中..."
            val centerText = if (isSeeking || dpadSeeking) {
                "SEEK  ${ijkFormatTime(previewSec)} / ${if (durationSec > 0) ijkFormatTime(durationSec) else "--:--"}  ·  $speedText"
            } else if (isProxyBoosted) {
                "⚡ ${LocalNetdiskStreamProxy.WORKER_THREADS}线程加速 · IJK 缓冲中 · $speedText"
            } else {
                "BUFFERING · IJK 缓冲中 · $speedText"
            }
            Row(
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xEB14110F))
                    .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.AccentAmber))
                Text(centerText, color = CineDeckColors.AccentGold, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace)
            }
        }

        toastMessage?.let { msg ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xEB14110F))
                    .border(1.dp, CineDeckColors.AccentGold.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 18.dp, vertical = 8.dp)
            ) {
                Text(msg, color = CineDeckColors.TextPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            }
        }

        gestureHudLabel?.let { hud ->
            Column(
                modifier = Modifier
                    .align(if (longPressBoostSpeed != null) Alignment.TopCenter else Alignment.Center)
                    .padding(top = if (longPressBoostSpeed != null) 42.dp else 0.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xEB14110F))
                    .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.75f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(hud, color = CineDeckColors.AccentGold, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                gestureHudProgress?.let { prog ->
                    Box(
                        modifier = Modifier
                            .width(136.dp)
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0x55FFFFFF))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(prog.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .background(CineDeckColors.AccentAmber)
                        )
                    }
                }
            }
        }

        skipCountdownType?.let { kind ->
            val label = if (kind == "intro") "${skipCountdownSec}s 后自动跳过片头" else "${skipCountdownSec}s 后自动播放下一集"
            val actLabel = if (kind == "intro") "立即跳过" else "立即下一集"
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 26.dp, bottom = if (showControls) 128.dp else 32.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xEE14110F))
                    .border(1.dp, CineDeckColors.AccentAmber.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(label, color = CineDeckColors.AccentGold, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .tvFocusClickable(shape = RoundedCornerShape(5.dp)) {
                            skipCountdownType = null
                            if (kind == "intro") {
                                runCatching { playerRef.value?.seekTo(savedIntroSec * 1000L) }
                                toastMessage = "已跳过片头"
                            } else {
                                if (!switchToNextEpisode(autoTriggered = true)) toastMessage = "已到本剧片尾"
                            }
                        }
                        .darkroomButton(selected = true)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(actLabel, color = CineDeckColors.DeepNight, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .tvFocusClickable(shape = RoundedCornerShape(5.dp)) {
                            skipCountdownType = null
                            toastMessage = "已取消自动跳过"
                        }
                        .darkroomButton(selected = false)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("取消", color = CineDeckColors.TextSecondary, fontSize = 11.sp)
                }
            }
        }

        if (sleepTimerMode > 0) {
            val sleepText = when (sleepTimerMode) {
                1 -> "🌙 播完本集停播"
                else -> "🌙 ${ijkFormatTime(sleepRemainingSec.toDouble())} 后停播"
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = if (showControls) 56.dp else 14.dp, end = 22.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0xCC14110F))
                    .border(0.8.dp, CineDeckColors.AccentAmber.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(sleepText, color = CineDeckColors.AccentGold, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
            }
        }

        if (showControls) {
            val ijkClock by produceState(initialValue = "") {
                val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                while (true) {
                    value = fmt.format(java.util.Date())
                    delay(30_000L)
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(0xDC0A0807), Color(0x880A0807), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(start = 26.dp, end = 26.dp, top = 16.dp, bottom = 26.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .focusRequester(backBtnFocusRequester)
                            .focusProperties { down = seekFocusRequester }
                            .tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                                onBack()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "返回", tint = CineDeckColors.TextPrimary, modifier = Modifier.size(22.dp))
                    }
                    Text("${movie.title}${currentEpisode?.let { " · ${it.title}" } ?: ""}", color = CineDeckColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(CineDeckColors.AccentAmber)
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    ) {
                        Text(if (hwDecode) "IJK · 硬解" else "IJK · 软解", color = CineDeckColors.DeepNight, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                }
                val netInfo = if (netSpeedBytes > 1024.0) ijkFormatSpeed(netSpeedBytes) else "${currentLine?.pingMs ?: 32}ms"
                Text("$netInfo · $ijkClock", color = CineDeckColors.TextPrimary.copy(alpha = 0.92f), fontSize = 14.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // 右侧一体化三页签暗房抽屉（与 ExoPlayer 1:1 对齐：选集 | 切换线路 | 音轨/音量 + 自动锁焦 + 18 格 LED 音量条）
        val anyDrawerOpen = showEpisodeDrawer || showSourceDrawer || showToolsDrawer
        if (anyDrawerOpen) {
            val drawerTab = when {
                showEpisodeDrawer -> 0
                showSourceDrawer -> 1
                else -> 2
            }
            val drawerContentFocus = remember(drawerTab) { FocusRequester() }
            LaunchedEffect(drawerTab) {
                delay(70)
                runCatching { drawerContentFocus.requestFocus() }
            }
            val epList = currentLine?.episodes ?: emptyList()
            val volPct = ((currentVolume * 100f) / maxVolume).toInt().coerceIn(0, 100)
            val drawerShape = RoundedCornerShape(10.dp)

            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 70.dp, end = 26.dp, bottom = 122.dp)
                    .width(326.dp)
                    .clip(drawerShape)
                    .background(Color(0xEB14110F))
                    .border(1.dp, CineDeckColors.HairlineBorder, drawerShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    listOf(if (isLive) "频道" else "选集", "切换线路", "音轨/音量").forEachIndexed { idx, label ->
                        val active = drawerTab == idx
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(32.dp)
                                .tvFocusClickable(shape = RoundedCornerShape(5.dp), focusScale = 1.03f) {
                                    showEpisodeDrawer = idx == 0
                                    showSourceDrawer = idx == 1
                                    showToolsDrawer = idx == 2
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(label, color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary, fontSize = 12.5.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                            if (active) {
                                Box(Modifier.align(Alignment.BottomCenter).width(36.dp).height(2.dp).background(CineDeckColors.AccentAmber))
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

                Box(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    when (drawerTab) {
                        0 -> {
                            val targetFocusIdx = epList.indexOfFirst { it.index == currentEpIdx }.takeIf { it >= 0 } ?: 0
                            val epGridState = rememberLazyGridState(initialFirstVisibleItemIndex = (targetFocusIdx - 3).coerceAtLeast(0))
                            LaunchedEffect(drawerTab, targetFocusIdx) {
                                epGridState.scrollToItem((targetFocusIdx - 3).coerceAtLeast(0))
                                delay(40)
                                runCatching { drawerContentFocus.requestFocus() }
                            }
                            LazyVerticalGrid(
                                state = epGridState,
                                columns = GridCells.Fixed(if (isLive) 2 else 3),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(2.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                itemsIndexed(epList) { idx, ep ->
                                    val selected = ep.index == currentEpIdx
                                    val cellShape = RoundedCornerShape(6.dp)
                                    val shortTitle = if (!isLive && ep.title.matches(Regex("^第?0*\\d+集?$"))) {
                                        ep.index.toString().padStart(2, '0')
                                    } else ep.title
                                    Box(
                                        modifier = Modifier
                                            .height(42.dp)
                                            .then(if (idx == targetFocusIdx) Modifier.focusRequester(drawerContentFocus) else Modifier)
                                            .tvFocusClickable(shape = cellShape, focusScale = 1.04f) {
                                                if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                                                currentEpIdx = ep.index; pendingResumeSec = 0.0; showEpisodeDrawer = false
                                            }
                                            .clip(cellShape)
                                            .background(if (selected) CineDeckColors.AccentAmber else Color(0xCC1E1A17))
                                            .border(1.dp, if (selected) CineDeckColors.AccentGold else CineDeckColors.HairlineBorder, cellShape)
                                            .padding(horizontal = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(shortTitle, color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 13.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1)
                                    }
                                }
                            }
                        }
                        1 -> {
                            val safeLineIdx = activeLineIdx.coerceIn(0, (allLines.size - 1).coerceAtLeast(0))
                            val lineListState = rememberLazyListState(initialFirstVisibleItemIndex = (safeLineIdx - 1).coerceAtLeast(0))
                            LaunchedEffect(drawerTab, safeLineIdx) {
                                lineListState.scrollToItem((safeLineIdx - 1).coerceAtLeast(0))
                                delay(40)
                                runCatching { drawerContentFocus.requestFocus() }
                            }
                            LazyColumn(state = lineListState, verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(2.dp), modifier = Modifier.fillMaxWidth()) {
                                itemsIndexed(allLines) { idx, line ->
                                    val selected = idx == activeLineIdx
                                    val rowShape = RoundedCornerShape(6.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(if (idx == activeLineIdx.coerceIn(0, (allLines.size - 1).coerceAtLeast(0))) Modifier.focusRequester(drawerContentFocus) else Modifier)
                                            .tvFocusClickable(shape = rowShape, focusScale = 1.02f) {
                                                if (idx != activeLineIdx) { pendingResumeSec = positionSec; activeLineIdx = idx }
                                                showSourceDrawer = false
                                            }
                                            .clip(rowShape)
                                            .background(if (selected) CineDeckColors.AccentAmber else Color(0xCC1E1A17))
                                            .border(1.dp, if (selected) CineDeckColors.AccentGold else CineDeckColors.HairlineBorder, rowShape)
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(line.name, color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
                                        Text(line.pingMs?.let { "${it}ms" } ?: "${line.episodes.size}集", color = if (selected) CineDeckColors.DeepNight else CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }
                        else -> {
                            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier.weight(1f).height(32.dp).focusRequester(drawerContentFocus).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            isMuted = !isMuted
                                            val v = if (isMuted) 0f else 1f
                                            runCatching { playerRef.value?.setVolume(v, v) }
                                            toastMessage = if (isMuted) "已静音" else "已取消静音"
                                        }.darkroomButton(selected = isMuted),
                                        contentAlignment = Alignment.Center
                                    ) { Text(if (isMuted) "取消静音" else "静音", color = if (isMuted) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp) }
                                    Box(
                                        modifier = Modifier.width(46.dp).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val next = (currentVolume - 1).coerceAtLeast(0)
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                            currentVolume = next
                                            if (isMuted && next > 0) { isMuted = false; runCatching { playerRef.value?.setVolume(1f, 1f) } }
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("－", color = CineDeckColors.TextPrimary, fontSize = 13.sp) }
                                    Box(
                                        modifier = Modifier.width(46.dp).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val next = (currentVolume + 1).coerceAtMost(maxVolume)
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                            currentVolume = next
                                            if (isMuted) { isMuted = false; runCatching { playerRef.value?.setVolume(1f, 1f) } }
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("＋", color = CineDeckColors.TextPrimary, fontSize = 13.sp) }
                                }
                                if (ijkAudioTracks.size > 1) {
                                    Text("切换音轨（共 ${ijkAudioTracks.size} 条）", color = CineDeckColors.AccentGold, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                        ijkAudioTracks.take(4).forEach { (trackIdx, label) ->
                                            val active = trackIdx == selectedAudioTrackIdx
                                            Box(
                                                modifier = Modifier.weight(1f).height(30.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                                    runCatching { playerRef.value?.selectTrack(trackIdx) }
                                                    selectedAudioTrackIdx = trackIdx
                                                    toastMessage = "已切换音轨：$label"
                                                }.darkroomButton(selected = active),
                                                contentAlignment = Alignment.Center
                                            ) { Text(label, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 10.sp, maxLines = 1) }
                                        }
                                    }
                                }
                                Text("睡眠定时关闭", color = CineDeckColors.AccentGold, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                    val sleepOpts = listOf(0 to "关闭", 1 to "播完本集", 2 to "30分", 3 to "60分")
                                    sleepOpts.forEach { (mIdx, mLabel) ->
                                        val active = sleepTimerMode == mIdx
                                        Box(
                                            modifier = Modifier.weight(1f).height(30.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                                sleepTimerMode = mIdx
                                                sleepRemainingSec = when (mIdx) {
                                                    2 -> 30 * 60
                                                    3 -> 60 * 60
                                                    else -> 0
                                                }
                                                toastMessage = when (mIdx) {
                                                    0 -> "已关闭睡眠定时"
                                                    1 -> "已开启：播完本集自动停止"
                                                    2 -> "已开启：30 分钟后自动停止"
                                                    else -> "已开启：60 分钟后自动停止"
                                                }
                                            }.darkroomButton(selected = active),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(mLabel, color = if (active) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 10.sp, maxLines = 1)
                                        }
                                    }
                                }
                                Text(
                                    "片头 ${if (savedIntroSec > 0) "${savedIntroSec}s" else "未设"} · 片尾 ${if (savedOutroSec > 0) "剩${savedOutroSec}s跳过" else "未设"}",
                                    color = CineDeckColors.TextSecondary, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier.weight(1f).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val sec = positionSec.toLong().coerceAtLeast(1L)
                                            savedIntroSec = sec; onSaveSeriesSkipIntro(sec)
                                            toastMessage = "已记住本剧片头：${ijkFormatTime(sec.toDouble())}"
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("设当前为片头", color = CineDeckColors.TextPrimary, fontSize = 11.sp) }
                                    Box(
                                        modifier = Modifier.weight(1f).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val rem = (durationSec - positionSec).toLong().coerceAtLeast(5L)
                                            savedOutroSec = rem; onSaveSeriesSkipOutro(rem)
                                            toastMessage = "已记住本剧片尾：最后 ${rem}s 跳下集"
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("设当前为片尾", color = CineDeckColors.TextPrimary, fontSize = 11.sp) }
                                }
                            }
                        }
                    }
                }

                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (isMuted) "🔇" else "🔊", fontSize = 13.sp)
                    Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(2.5.dp), verticalAlignment = Alignment.CenterVertically) {
                        val totalBars = 18
                        val litBars = if (isMuted) 0 else ((volPct * totalBars) / 100).coerceIn(0, totalBars)
                        repeat(totalBars) { b ->
                            Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(1.dp)).background(if (b < litBars) CineDeckColors.AccentAmber else Color(0xFF3A322C)))
                        }
                    }
                    val trackShort = ijkAudioTracks.firstOrNull { it.first == selectedAudioTrackIdx }?.second ?: "原声"
                    Text("$trackShort · ${if (isMuted) "静音" else "$volPct%"}", color = CineDeckColors.TextSecondary, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        // 底部无边框电影渐变播控区（与 ExoPlayer 1:1 对齐：行内时码 + 凹槽进度条 + 竖直金指针 + 一排控制胶囊）
        if (showControls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xC80A0807), Color(0xF00A0807))))
                    .navigationBarsPadding()
                    .padding(start = 26.dp, end = 26.dp, top = 22.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                var trackWidthPx by remember { mutableIntStateOf(1) }
                val displayPos = if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
                val totalStr = if (durationSec > 0) ijkFormatTime(durationSec) else "--:--"

                Row(
                    modifier = Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("${ijkFormatTime(displayPos)} / $totalStr", color = CineDeckColors.TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(26.dp)
                            .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                            .pointerInput(Unit) {
                                detectTapGestures { offset ->
                                    val f = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                    seekSliderValue = f; commitSeek(f)
                                }
                            }
                            .pointerInput(Unit) {
                                detectHorizontalDragGestures(
                                    onDragStart = { isSeeking = true; dpadSeeking = false },
                                    onHorizontalDrag = { change, _ -> change.consume(); seekSliderValue = (change.position.x / trackWidthPx.toFloat()).coerceIn(0f, 1f) },
                                    onDragEnd = { commitSeek(seekSliderValue) },
                                    onDragCancel = { isSeeking = false }
                                )
                            },
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x883A322C)))
                        Box(Modifier.fillMaxWidth(seekSliderValue.coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brush.horizontalGradient(listOf(CineDeckColors.AccentAmber, CineDeckColors.AccentGold))))
                        val needleW = if (isSeeking || dpadSeeking) 4.dp else 3.5.dp
                        val needleH = if (isSeeking || dpadSeeking) 22.dp else 18.dp
                        val needleOffsetX = with(androidx.compose.ui.platform.LocalDensity.current) {
                            ((trackWidthPx * seekSliderValue.coerceIn(0f, 1f)) - (needleW.toPx() / 2f))
                                .coerceIn(0f, (trackWidthPx - needleW.toPx()).coerceAtLeast(0f))
                                .toDp()
                        }
                        Box(Modifier.offset(x = needleOffsetX).width(needleW).height(needleH).clip(RoundedCornerShape(2.dp)).background(CineDeckColors.AccentGold))
                    }
                }

                val epList = currentLine?.episodes ?: emptyList()
                val anyDrawerOpen = showEpisodeDrawer || showSourceDrawer || showToolsDrawer
                val pillShape = RoundedCornerShape(18.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .focusRequester(seekFocusRequester)
                            .focusProperties {
                                left = FocusRequester.Cancel
                                down = FocusRequester.Cancel
                                if (!anyDrawerOpen) up = backBtnFocusRequester
                            }
                            .tvFocusClickable(shape = pillShape) {
                                isPaused = !isPaused
                                if (isPaused) runCatching { playerRef.value?.pause() } else runCatching { playerRef.value?.start() }
                            }
                            .clip(pillShape).background(Color(0xCC241F1B)).border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = if (isPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                                contentDescription = if (isPaused) "播放" else "暂停",
                                tint = CineDeckColors.AccentGold,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(if (isPaused) "播放" else "暂停", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                        }
                    }
                    if (epList.size > 1) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) { switchToNextEpisode(false) }
                                .clip(pillShape).background(Color(0xCC241F1B)).border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.SkipNext,
                                    contentDescription = if (isLive) "下一台" else "下一集",
                                    tint = CineDeckColors.AccentGold,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(if (isLive) "下一台" else "下一集", color = CineDeckColors.TextPrimary, fontSize = 12.sp)
                            }
                        }
                    }
                    if (!isLive) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    speedIdx = (speedIdx + 1) % speeds.size
                                    runCatching { playerRef.value?.setSpeed(speeds[speedIdx]) }
                                }
                                .clip(pillShape).background(Color(0xCC241F1B)).border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text("${speeds[speedIdx]}x 倍速", color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                        val skipSec = if (savedIntroSec > 0L) savedIntroSec else 90L
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    playerRef.value?.let { p -> runCatching { p.seekTo(p.currentPosition + skipSec * 1000L) } }
                                    toastMessage = "已快进 ${skipSec} 秒跳过片头"
                                }
                                .clip(pillShape).background(Color(0xCC241F1B)).border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text("跳过片头 ${skipSec}s", color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    }
                    if (epList.size > 1) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    val next = !showEpisodeDrawer
                                    showSourceDrawer = false; showToolsDrawer = false; showEpisodeDrawer = next
                                }
                                .clip(pillShape)
                                .background(if (showEpisodeDrawer) CineDeckColors.AccentAmber.copy(alpha = 0.25f) else Color(0xCC241F1B))
                                .border(1.dp, if (showEpisodeDrawer) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(if (isLive) "频道" else "选集", color = if (showEpisodeDrawer) CineDeckColors.AccentGold else CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    }
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .focusProperties {
                                down = FocusRequester.Cancel
                                if (!anyDrawerOpen) up = backBtnFocusRequester
                            }
                            .tvFocusClickable(shape = pillShape) {
                                val next = !showSourceDrawer
                                showEpisodeDrawer = false; showToolsDrawer = false; showSourceDrawer = next
                            }
                            .clip(pillShape)
                            .background(if (showSourceDrawer) CineDeckColors.AccentAmber.copy(alpha = 0.25f) else Color(0xCC241F1B))
                            .border(1.dp, if (showSourceDrawer) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder, pillShape)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { Text("切换线路 (${allLines.size})", color = if (showSourceDrawer) CineDeckColors.AccentGold else CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    if (isLive) {
                        val liveChName = currentEpisode?.title?.ifBlank { movie.title } ?: movie.title
                        var liveFavNames by remember(liveChName) { mutableStateOf(IptvRepository.getFavoriteChannelNames(context)) }
                        val isLiveFav = liveChName in liveFavNames
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    right = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    liveFavNames = IptvRepository.toggleFavoriteChannel(context, liveChName)
                                    toastMessage = if (liveChName in liveFavNames) "★ 已收藏「$liveChName」" else "已取消收藏「$liveChName」"
                                }
                                .clip(pillShape)
                                .background(if (isLiveFav) CineDeckColors.AccentAmber.copy(alpha = 0.25f) else Color(0xCC241F1B))
                                .border(1.dp, if (isLiveFav) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(if (isLiveFav) "★ 已收藏" else "☆ 收藏频道", color = if (isLiveFav) CineDeckColors.AccentGold else CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    }
                    if (isPanStream && !isLive) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    val next = !panPreferTranscode
                                    panPreferTranscode = next
                                    NetdiskPanRepository.setPreferTranscode(context, next)
                                    if (positionSec > 2.0) pendingResumeSec = positionSec
                                    manualPanModeTick += 1
                                    toastMessage = if (next) "已切换「☁ 云端转码秒播」，保留进度重连中…" else "已切换「⚡ 6线程原画直连」，保留进度重连中…"
                                }
                                .clip(pillShape)
                                .background(if (panPreferTranscode) Color(0xCC1E2C24) else CineDeckColors.AccentAmber.copy(alpha = 0.22f))
                                .border(1.dp, if (panPreferTranscode) Color(0xFF4ADE80) else CineDeckColors.AccentAmber, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (panPreferTranscode) "☁ 云端转码" else "⚡ 6线程原画",
                                color = if (panPreferTranscode) Color(0xFF86EFAC) else CineDeckColors.AccentGold,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    if (!isLive) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    right = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    val next = !showToolsDrawer
                                    showEpisodeDrawer = false; showSourceDrawer = false; showToolsDrawer = next
                                }
                                .clip(pillShape)
                                .background(if (showToolsDrawer) CineDeckColors.AccentAmber.copy(alpha = 0.25f) else Color(0xCC241F1B))
                                .border(1.dp, if (showToolsDrawer) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text("音轨/音量", color = if (showToolsDrawer) CineDeckColors.AccentGold else CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}
