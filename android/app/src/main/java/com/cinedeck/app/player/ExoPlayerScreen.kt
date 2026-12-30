package com.cinedeck.app.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.net.TrafficStats
import android.net.Uri
import android.os.Process
import android.view.KeyEvent as AndroidKeyEvent
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.DeviceAdaptationProfile
import com.cinedeck.app.bridge.IptvRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.RemoteCommand
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.darkroomButton
import com.cinedeck.app.ui.theme.tvFocusClickable
import kotlinx.coroutines.delay

private fun exoFormatTime(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format("%02d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}

private data class ExoAudioTrackOption(
    val label: String,
    val group: Tracks.Group,
    val trackIndex: Int,
    val selected: Boolean
)

private fun extractExoAudioTracks(tracks: Tracks): List<ExoAudioTrackOption> {
    val result = mutableListOf<ExoAudioTrackOption>()
    var idx = 1
    for (group in tracks.groups) {
        if (group.type != C.TRACK_TYPE_AUDIO) continue
        for (i in 0 until group.length) {
            if (!group.isTrackSupported(i)) continue
            val fmt = group.getTrackFormat(i)
            val lang = fmt.language?.takeIf { it.isNotBlank() && it != "und" } ?: "音轨$idx"
            val ch = if (fmt.channelCount > 0) " ${fmt.channelCount}ch" else ""
            val lbl = fmt.label?.takeIf { it.isNotBlank() } ?: "$lang$ch"
            result.add(ExoAudioTrackOption(lbl, group, i, group.isTrackSelected(i)))
            idx++
        }
    }
    return result
}

private fun exoFormatSpeed(bytesPerSec: Double): String {
    if (bytesPerSec <= 1024.0) return "0 KB/s"
    val kb = bytesPerSec / 1024.0
    return if (kb >= 1024.0) String.format("%.2f MB/s", kb / 1024.0)
    else String.format("%.0f KB/s", kb)
}

/**
 * 基于 Google 官方 AndroidX Media3 (ExoPlayer) 的电视原生极速播放内核：
 * - 100% 走 Android TV 原生硬件视频管线，彻底解决国产电视盒子偏蓝与卡顿问题
 * - 极速起播缓冲策略（0.5s 首帧即播 + 50s 平滑预加载）
 * - 完整支持全网 15 站无缝切源、M3U8 去广告、断点续播、按剧跳片头片尾、在线弹幕、外挂字幕与遥控器进度条
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun ExoPlayerScreen(
    movie: UiMovie,
    episodeIndex: Int,
    lines: List<UiPlayLine>,
    skipIntroSec: Int,
    adFilterEnabled: Boolean = true,
    isLive: Boolean = false,
    deviceProfile: DeviceAdaptationProfile? = null,
    initialPositionSec: Long = 0L,
    seriesSkipIntroSec: Long = 0L,
    seriesSkipOutroSec: Long = 0L,
    onSaveSeriesSkipIntro: (Long) -> Unit = {},
    onSaveSeriesSkipOutro: (Long) -> Unit = {},
    onSaveProgress: (Int, Long, Long) -> Unit = { _, _, _ -> },
    onLoadCrossSiteLines: (suspend () -> List<UiPlayLine>)? = null,
    onFallbackToIjk: ((String, Int, Long) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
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
    // 睡眠定时：0=关闭, 1=播完本集, 2=30分钟, 3=60分钟
    var sleepTimerMode by remember { mutableIntStateOf(0) }
    var sleepRemainingSec by remember { mutableIntStateOf(0) }
    // 手机全屏触控手势 HUD 状态（亮度/音量/双击快进退/长按倍速）
    var gestureHudLabel by remember { mutableStateOf<String?>(null) }
    var gestureHudProgress by remember { mutableStateOf<Float?>(null) }
    var longPressBoostSpeed by remember { mutableStateOf<Float?>(null) }
    var playerWidthPx by remember { mutableIntStateOf(1) }
    var playerHeightPx by remember { mutableIntStateOf(1) }
    val hostActivity = remember(context) {
        var c = context
        while (c is ContextWrapper) {
            if (c is Activity) break
            c = c.baseContext
        }
        c as? Activity
    }
    var pendingResumeSec by remember(movie.id, episodeIndex) {
        mutableDoubleStateOf(if (!isLive && initialPositionSec > 5L) initialPositionSec.toDouble() else 0.0)
    }

    var toastMessage by remember { mutableStateOf<String?>(null) }
    var isPaused by remember { mutableStateOf(false) }
    var speedIdx by remember { mutableIntStateOf(0) }
    var aspectIdx by remember { mutableIntStateOf(0) }
    var danmakuEnabled by remember { mutableStateOf(false) }
    var danmakuItems by remember(movie.id, currentEpIdx) { mutableStateOf<List<DanmakuItem>>(emptyList()) }
    var customSubUrl by remember { mutableStateOf("") }
    var activeSubtitleUrl by remember(movie.id, currentEpIdx) { mutableStateOf<String?>(null) }
    var autoCloudSubtitleUrl by remember(movie.id, currentEpIdx) { mutableStateOf<String?>(null) }
    var showSourceDrawer by remember { mutableStateOf(false) }
    var showEpisodeDrawer by remember { mutableStateOf(false) }
    var showToolsDrawer by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var lastControlActivityTick by remember { mutableIntStateOf(0) }

    var positionSec by remember { mutableDoubleStateOf(0.0) }
    var durationSec by remember { mutableDoubleStateOf(0.0) }
    var bufferedSec by remember { mutableDoubleStateOf(0.0) }
    var isBuffering by remember { mutableStateOf(true) }
    var isSeeking by remember { mutableStateOf(false) }
    var dpadSeeking by remember { mutableStateOf(false) }
    var dpadSeekTick by remember { mutableIntStateOf(0) }
    var dpadSeekStreak by remember { mutableIntStateOf(0) }
    var seekSliderValue by remember { mutableFloatStateOf(0f) }
    var netSpeedBytes by remember { mutableDoubleStateOf(0.0) }

    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var currentVolume by remember { mutableIntStateOf(audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    var isMuted by remember { mutableStateOf(false) }
    var audioTracks by remember { mutableStateOf<List<ExoAudioTrackOption>>(emptyList()) }

    val speeds = remember { listOf(1.0f, 1.25f, 1.5f, 2.0f) }
    val aspectLabels = remember { listOf("自适应", "铺满", "拉伸") }
    val aspectModes = remember {
        listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL
        )
    }

    val sliderInteractionSource = remember { MutableInteractionSource() }
    val isSliderFocused by sliderInteractionSource.collectIsFocusedAsState()
    val seekFocusRequester = remember { FocusRequester() }
    val backBtnFocusRequester = remember { FocusRequester() }
    val cleanScreenFocusRequester = remember { FocusRequester() }

        val httpFactory = remember {
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(8_000)
                .setReadTimeoutMs(15_000)
                .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36")
        }

        val exoPlayer = remember {

        // 直播快启缓冲（1.5s 起播 / 3s 重缓冲）；点播/网盘 4K 给足 60s 缓冲上限防晚高峰抖动
        val minBuf = if (isLive) 12_000 else (deviceProfile?.minBufferMs ?: 18_000)
        val maxBuf = if (isLive) 30_000 else (deviceProfile?.maxBufferMs?.coerceAtLeast(60_000) ?: 60_000)
        val startBuf = if (isLive) 1_500 else (deviceProfile?.playbackStartMs ?: 500)
        val rebufMs = if (isLive) 3_000 else (deviceProfile?.rebufferMs ?: 1_000)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minBuf, maxBuf, startBuf, rebufMs)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val renderersFactory = DefaultRenderersFactory(context)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(if (isLive) 2 else 3))

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .build()
            .apply {
                playWhenReady = true
            }
    }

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
    var slowPanHintShown by remember(rawStreamUrl, manualPanModeTick) { mutableStateOf(false) }
    var autoFailoverRequest by remember { mutableStateOf<Pair<Long, String>?>(null) }
    LaunchedEffect(rawStreamUrl, cloudRefreshAttempt, manualPanModeTick) {
        if (activeSubtitleUrl == autoCloudSubtitleUrl) {
            activeSubtitleUrl = null
            autoCloudSubtitleUrl = null
        }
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
                if (!cloudRes.subtitleUrl.isNullOrBlank() && activeSubtitleUrl.isNullOrBlank()) {
                    activeSubtitleUrl = cloudRes.subtitleUrl
                    autoCloudSubtitleUrl = cloudRes.subtitleUrl
                }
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
                if (!panRes.subtitleUrl.isNullOrBlank() && activeSubtitleUrl.isNullOrBlank()) {
                    activeSubtitleUrl = panRes.subtitleUrl
                    autoCloudSubtitleUrl = panRes.subtitleUrl
                }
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
        var inlineSub: String? = null
        var noProxy = false
        parts.drop(1).forEach { seg ->
            val idx = seg.indexOf('=')
            if (idx > 0) {
                val k = seg.substring(0, idx).trim()
                val rawV = seg.substring(idx + 1).trim()
                val v = if (k.equals("Cookie", ignoreCase = true)) rawV.replace("%7C", "|", ignoreCase = true) else rawV
                if (k.equals("Subtitle", ignoreCase = true)) {
                    if (v.isNotEmpty()) inlineSub = v
                } else if (k.equals("CloudPath", ignoreCase = true)) {
                    // Metadata token used for cloud drive resume tracking, not an HTTP header
                } else if (k.equals("NoProxy", ignoreCase = true)) {
                    noProxy = v == "1" || v.equals("true", ignoreCase = true)
                } else if (k.isNotEmpty() && v.isNotEmpty()) {
                    hdrs[k] = v
                }
            }
        }
        Triple(cleanUrl, hdrs, inlineSub to noProxy)
    }
    LaunchedEffect(parsedStreamParts.third.first) {
        val sub = parsedStreamParts.third.first
        if (!sub.isNullOrBlank() && activeSubtitleUrl.isNullOrBlank()) {
            activeSubtitleUrl = sub
            autoCloudSubtitleUrl = sub
        }
    }
    val noProxyFlag = parsedStreamParts.third.second
    val streamUrl = remember(parsedStreamParts.first, parsedStreamParts.second, adFilterEnabled, isLive, isNetdiskOrCloudStream, noProxyFlag, bypassNetdiskProxy) {
        val clean = parsedStreamParts.first
        if (clean.isEmpty()) ""
        else if (isNetdiskOrCloudStream && !noProxyFlag && !bypassNetdiskProxy) LocalNetdiskStreamProxy.wrapIfDirectNetdiskStream(clean, parsedStreamParts.second)
        else if (isNetdiskOrCloudStream || isLive || parsedStreamParts.second.isNotEmpty()) clean
        else LocalAdFilterProxy.wrapIfEnabled(clean, adFilterEnabled)
    }
    val isProxyBoosted = remember(streamUrl) { LocalNetdiskStreamProxy.isProxyUrl(streamUrl) }

    fun commitSeek(fraction: Float) {
        if (durationSec > 0.0) {
            val targetMs = (fraction.coerceIn(0f, 1f) * durationSec * 1000.0).toLong()
            positionSec = targetMs / 1000.0
            exoPlayer.seekTo(targetMs)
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

    // 加载播放源（含外挂字幕支持与空链接容错）
    LaunchedEffect(streamUrl, activeSubtitleUrl, isSniffing) {
        if (isSniffing) {
            isBuffering = true
            return@LaunchedEffect
        }
        if (streamUrl.isBlank()) {
            isBuffering = false
            exoPlayer.stop()
            toastMessage = "当前暂无可用播放源，请尝试切换线路"
            return@LaunchedEffect
        }
        isBuffering = true
        val defaultUa = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36"
        if (LocalNetdiskStreamProxy.isProxyUrl(streamUrl)) {
            // Headers (Cookie / Referer / User-Agent) are attached by LocalNetdiskStreamProxy's 6 upstream workers
            httpFactory.setUserAgent(defaultUa)
            httpFactory.setDefaultRequestProperties(emptyMap())
        } else {
            val customUa = parsedStreamParts.second.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            val otherHeaders = parsedStreamParts.second.filterKeys { !it.equals("User-Agent", ignoreCase = true) }
            httpFactory.setUserAgent(customUa ?: defaultUa)
            httpFactory.setDefaultRequestProperties(otherHeaders)
        }
        val builder = MediaItem.Builder().setUri(Uri.parse(streamUrl))
        if (streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains("/m3u8?", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        if (isLive) {
            builder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(4_000)
                    .setMinOffsetMs(2_000)
                    .setMaxOffsetMs(15_000)
                    .setMaxPlaybackSpeed(1.02f)
                    .build()
            )
        }
        val sub = activeSubtitleUrl?.trim()
        if (!sub.isNullOrEmpty()) {
            val subPathOnly = sub.substringBefore('?').substringBefore('#')
            val mime = when {
                subPathOnly.endsWith(".ass", true) || subPathOnly.endsWith(".ssa", true) -> MimeTypes.TEXT_SSA
                subPathOnly.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                else -> MimeTypes.APPLICATION_SUBRIP
            }
            val subCfg = MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub))
                .setMimeType(mime)
                .setLanguage("zh")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(listOf(subCfg))
        }
        exoPlayer.setMediaItem(builder.build())
        exoPlayer.prepare()
        exoPlayer.playWhenReady = !isPaused
    }

    // 遥控器连按左右键防抖
    LaunchedEffect(dpadSeekTick) {
        if (dpadSeeking && dpadSeekTick > 0) {
            delay(320)
            dpadSeekStreak = 0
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

    // 播放中无操作 6 秒自动隐藏播控栏（暂停、拖动进度或打开任意抽屉时不自动隐藏）
    LaunchedEffect(showControls, isPaused, showSourceDrawer, showEpisodeDrawer, showToolsDrawer, isSeeking, dpadSeeking, lastControlActivityTick) {
        if (showControls && !isPaused && !showSourceDrawer && !showEpisodeDrawer && !showToolsDrawer && !isSeeking && !dpadSeeking) {
            delay(6_000L)
            showControls = false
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

    // 夸克/UC 4K 连播预热：当前集播到后半段（>65% 或距结束 <60s）时后台静默提前转存下一集，实现 0 秒无缝连播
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
            if (!merged.isNullOrEmpty()) {
                allLines = merged
            }
            isDiscoveringLines = false
        }
    }

    // 局域网手机无线遥控指令
    LaunchedEffect(currentLine, currentEpIdx) {
        LanRemoteServer.commands.collect { cmd ->
            if (cmd is RemoteCommand.PlayerAction) {
                when (cmd.action) {
                    "toggle_pause" -> {
                        isPaused = !isPaused
                        exoPlayer.playWhenReady = !isPaused
                        if (isPaused && !isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                    }
                    "seek_fwd" -> exoPlayer.seekTo((exoPlayer.currentPosition + 10_000L).coerceAtLeast(0L))
                    "seek_rew" -> exoPlayer.seekTo((exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L))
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

    // 250ms 实时同步进度、缓冲进度、真实应用网速、卡顿自动切最快线、下一集预加载与断点续播
    LaunchedEffect(exoPlayer) {
        val uid = Process.myUid()
        var lastRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        var lastTs = System.currentTimeMillis()
        var tick = 0
        var stallTicks = 0
        while (true) {
            val posMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val durMs = exoPlayer.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
            val bufMs = exoPlayer.bufferedPosition.coerceAtLeast(posMs)
            val pos = posMs / 1000.0
            val dur = durMs / 1000.0
            bufferedSec = ((bufMs - posMs) / 1000.0).coerceAtLeast(0.0)
            isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING

            // 1) 卡顿自动无感切最快线路：直播连续转圈 > 4.5s（18*250ms）、点播 > 30s（120*250ms）自动切换备用线
            val stallLimit = if (isLive) 18 else 120
            if (isBuffering && !isPaused && !isSeeking && !dpadSeeking && streamUrl.isNotBlank()) {
                stallTicks++
                if (isPanStream && !panPreferTranscode && !slowPanHintShown && stallTicks == 24 && netSpeedBytes < 900_000.0) {
                    slowPanHintShown = true
                    toastMessage = "当前网盘原画节点较慢，可点底部「⚡ 6线程原画」一键切换云端转码秒播"
                }
                if (stallTicks >= stallLimit) {
                    stallTicks = 0
                    tryAutoFailover(if (isLive) "当前直播源卡顿" else "当前线路卡顿")
                }
            } else {
                stallTicks = 0
            }

            if (!isSeeking && !dpadSeeking) {
                positionSec = pos
                durationSec = dur
                seekSliderValue = if (dur > 0.0) (pos / dur).toFloat().coerceIn(0f, 1f) else 0f
            }

            // 真实下载网速（每 500ms 刷新一次避免抖动；网盘多线程代理优先展示真实 6 线程聚合速度）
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

            if (pendingResumeSec > 3.0 && dur > pendingResumeSec) {
                val target = pendingResumeSec
                pendingResumeSec = 0.0
                introSkippedForEp = true
                toastMessage = "已为您从 ${exoFormatTime(target)} 续播"
                exoPlayer.seekTo((target * 1000.0).toLong())
            } else if (!isLive && !introSkippedForEp && skipCountdownType == null && savedIntroSec > 5L && dur > savedIntroSec + 15 && pos in 0.5..(savedIntroSec - 2).toDouble()) {
                introSkippedForEp = true
                skipCountdownType = "intro"
                skipCountdownSec = 3
            }

            if (!isLive && tick % 32 == 0 && pos > 5.0) {
                onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
            }

            // 2) 下一集片尾 30 秒提前预加载（预清洗下一集 .m3u8 + 预热首片连接，实现几乎 0 秒连播）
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
                            NetdiskPanRepository.isPanStreamUrl(nextEp.streamUrl) -> {
                                // Already pre-resolved silently at 65% / last 60s
                            }
                            CloudDriveRepository.isCloudStreamUrl(nextEp.streamUrl) -> {
                                // Resolved fresh via Alist /api/fs/get right on episode switch
                            }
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
                    exoPlayer.playWhenReady = false
                    isPaused = true
                    onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                    toastMessage = "本集已播完，睡眠定时自动停止"
                    onBack()
                } else {
                    skipCountdownType = "outro"
                    skipCountdownSec = 3
                }
            } else if (!isLive && (exoPlayer.playbackState == Player.STATE_ENDED || (dur > 30.0 && pos >= dur - 1.5)) && !isPaused) {
                if (sleepTimerMode == 1) {
                    exoPlayer.playWhenReady = false
                    isPaused = true
                    onSaveProgress(currentEpIdx, pos.toLong(), dur.toLong())
                    toastMessage = "本集已播完，睡眠定时自动停止"
                    onBack()
                } else {
                    switchToNextEpisode(autoTriggered = true)
                }
            }

            delay(250)
        }
    }

    // 3 秒跳过片头/片尾倒计时执行器
    LaunchedEffect(skipCountdownType, skipCountdownSec) {
        val kind = skipCountdownType ?: return@LaunchedEffect
        if (skipCountdownSec > 0) {
            delay(1000L)
            skipCountdownSec -= 1
        } else {
            skipCountdownType = null
            if (kind == "intro") {
                exoPlayer.seekTo(savedIntroSec * 1000L)
                toastMessage = "已自动跳过片头 (${exoFormatTime(savedIntroSec.toDouble())})"
            } else if (kind == "outro") {
                if (!switchToNextEpisode(autoTriggered = true)) toastMessage = "已到本剧片尾"
            }
        }
    }

    // 睡眠定时关闭倒计时（30 分钟 / 60 分钟）
    LaunchedEffect(sleepTimerMode) {
        if (sleepTimerMode == 2 || sleepTimerMode == 3) {
            while (sleepRemainingSec > 0) {
                delay(1000L)
                sleepRemainingSec -= 1
            }
            exoPlayer.playWhenReady = false
            isPaused = true
            if (!isLive) onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            toastMessage = "睡眠定时已到，已自动停止播放"
            onBack()
        }
    }

    // 触控手势 HUD 自动淡出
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

    var audioFallbackTriggered by remember(streamUrl) { mutableStateOf(false) }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // 直播流落后于直播窗口时自动跳回最新直播点续播，不报错卡死
                if (isLive && error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    exoPlayer.seekToDefaultPosition()
                    exoPlayer.prepare()
                    toastMessage = "直播流波动，已自动重新对齐最新画面"
                    return
                }
                // 若网盘 6 线程加速代理遇到不支持并发/风控的 CDN 节点，先零感知降级为单线程直连重试
                if (isNetdiskOrCloudStream && isProxyBoosted && !bypassNetdiskProxy) {
                    if (positionSec > 2.0) pendingResumeSec = positionSec
                    bypassNetdiskProxy = true
                    toastMessage = "当前网盘节点不支持并发，已自动切换直连模式…"
                    return
                }
                // 网盘 4K 直链暂停过久过期（403/410/IO 错误）时，自动静默续签新鲜直链并跳回原进度
                if (
                    isNetdiskOrCloudStream &&
                    cloudRefreshAttempt < 1
                ) {
                    if (positionSec > 2.0) pendingResumeSec = positionSec
                    cloudRefreshAttempt += 1
                    return
                }
                // 优先自动无缝切换当前频道/影片的最快备用线路（直播+点播双支持）
                if (tryAutoFailover(if (isLive) "当前直播源异常" else "当前线路异常")) {
                    return
                }
                // 所有备用线都失败且为直播特殊封装编码时，自动切换 IJK(FFmpeg) 兜底
                if (isLive && !audioFallbackTriggered && onFallbackToIjk != null) {
                    audioFallbackTriggered = true
                    onFallbackToIjk("当前频道采用特殊编码，已自动切换 FFmpeg 软解", currentEpIdx, positionSec.toLong())
                    return
                }
                isBuffering = false
                toastMessage = "播放失败（${error.errorCodeName}），建议点击「切换线路」换源"
            }
            override fun onTracksChanged(tracks: Tracks) {
                audioTracks = extractExoAudioTracks(tracks)
                // 检测广电直播与 4K MKV 常见的 MP2 / AC-3 / E-AC-3 / DTS 等系统不支持硬解的无声音轨，自动切 FFmpeg 软解发声并继承集数与进度
                if (!audioFallbackTriggered && onFallbackToIjk != null) {
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    val hasAnySupportedAudio = audioGroups.any { g ->
                        (0 until g.length).any { idx -> g.isTrackSupported(idx) }
                    }
                    if (audioGroups.isNotEmpty() && !hasAnySupportedAudio) {
                        audioFallbackTriggered = true
                        if (!isLive && positionSec > 2.0) {
                            onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
                        }
                        onFallbackToIjk("检测到杜比/DTS/MP2 音轨，已自动切换 FFmpeg 软解发声", currentEpIdx, positionSec.toLong())
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            if (!isLive && positionSec > 2.0) {
                onSaveProgress(currentEpIdx, positionSec.toLong(), durationSec.toLong())
            }
            exoPlayer.release()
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
                            exoPlayer.playWhenReady = !isPaused
                            toastMessage = if (isPaused) "⏸ 已暂停" else "▶ 继续播放"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PLAY -> {
                            isPaused = false
                            exoPlayer.playWhenReady = true
                            toastMessage = "▶ 继续播放"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            isPaused = true
                            exoPlayer.playWhenReady = false
                            toastMessage = "⏸ 已暂停"
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            if (!isLive && durationSec > 5.0) {
                                val target = (exoPlayer.currentPosition + 15_000L).coerceAtMost((durationSec * 1000.0).toLong())
                                exoPlayer.seekTo(target)
                                toastMessage = "⏩ 快进 15 秒"
                            }
                            return@onPreviewKeyEvent true
                        }
                        AndroidKeyEvent.KEYCODE_MEDIA_REWIND -> {
                            if (!isLive && durationSec > 5.0) {
                                val target = (exoPlayer.currentPosition - 15_000L).coerceAtLeast(0L)
                                exoPlayer.seekTo(target)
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
                                val targetMs = (exoPlayer.currentPosition - 10_000L).coerceAtLeast(0L)
                                exoPlayer.seekTo(targetMs)
                                gestureHudLabel = "⏪ 快退 10 秒"
                                gestureHudProgress = null
                            }
                            !isLive && durationSec > 5.0 && fracX > 0.70f -> {
                                val targetMs = (exoPlayer.currentPosition + 10_000L).coerceAtMost((durationSec * 1000.0).toLong())
                                exoPlayer.seekTo(targetMs)
                                gestureHudLabel = "⏩ 快进 10 秒"
                                gestureHudProgress = null
                            }
                            else -> {
                                isPaused = !isPaused
                                exoPlayer.playWhenReady = !isPaused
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
                    var mode = 0 // 0=undecided, 1=brightness, 2=volume, 3=longpress_boost
                    var startBrightness = hostActivity?.window?.attributes?.screenBrightness
                        ?.takeIf { it in 0f..1f } ?: 0.5f
                    var startVolFloat = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume.toFloat()
                    var boostLevelIdx = 2 // 2.0x default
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
                        // 长按触发 2.0x 倍速快放，支持继续左右滑切换 1.25x~3.0x
                        mode = 3
                        longPressBoostSpeed = boostLevels[boostLevelIdx]
                        exoPlayer.playbackParameters = PlaybackParameters(boostLevels[boostLevelIdx])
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
                                        if (targetVol > 0 && isMuted) { isMuted = false; exoPlayer.volume = 1f }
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
                                        exoPlayer.playbackParameters = PlaybackParameters(spd)
                                        gestureHudLabel = "⚡ ${spd}x 倍速快放（左右滑切换）"
                                    } else if (boostAccumDx < -stepPx && boostLevelIdx > 0) {
                                        boostLevelIdx--
                                        boostAccumDx = 0f
                                        val spd = boostLevels[boostLevelIdx]
                                        longPressBoostSpeed = spd
                                        exoPlayer.playbackParameters = PlaybackParameters(spd)
                                        gestureHudLabel = "⚡ ${spd}x 倍速快放（左右滑切换）"
                                    }
                                }
                            }
                        }
                        if (mode == 3) {
                            longPressBoostSpeed = null
                            exoPlayer.playbackParameters = PlaybackParameters(speeds[speedIdx])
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
                                    } else {
                                        showControls = true
                                    }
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

        // Google 原生 Media3 PlayerView（直接硬件通道渲染，色彩 100% 准确不偏蓝、0 卡顿）
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    keepScreenOn = true
                    resizeMode = aspectModes[aspectIdx]
                }
            },
            update = { view ->
                view.resizeMode = aspectModes[aspectIdx]
            }
        )

        DanmakuOverlay(
            items = danmakuItems,
            positionSec = positionSec,
            enabled = danmakuEnabled && !isLive
        )

        if (isBuffering || isSeeking || dpadSeeking) {
            val previewSec = if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
            val speedText = if (netSpeedBytes > 1024.0) exoFormatSpeed(netSpeedBytes) else "连接中..."
            val centerText = if (isSeeking || dpadSeeking) {
                val totalStr = if (durationSec > 0) exoFormatTime(durationSec) else "--:--"
                "SEEK  ${exoFormatTime(previewSec)} / $totalStr  ·  $speedText"
            } else if (isProxyBoosted) {
                "⚡ ${LocalNetdiskStreamProxy.WORKER_THREADS}线程加速缓冲 · $speedText"
            } else {
                "BUFFERING · 正在缓冲视频流 · $speedText"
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

        // 手机端触控手势 HUD（亮度 / 音量 / 双击快进退 / 长按倍速）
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

        // 3 秒跳过片头 / 片尾倒计时浮窗（电视遥控 + 手机触控双支持）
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
                                exoPlayer.seekTo(savedIntroSec * 1000L)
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

        // 睡眠定时激活常驻角标（不遮挡画面）
        if (sleepTimerMode > 0) {
            val sleepText = when (sleepTimerMode) {
                1 -> "🌙 播完本集停播"
                else -> "🌙 ${exoFormatTime(sleepRemainingSec.toDouble())} 后停播"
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

        // 顶部无边框电影渐变蒙层 OSD（完全还原柯达 35mm 播放器设计稿：左返回+大标题+实心琥珀标 / 右网速与时钟）
        val playerClock by produceState(initialValue = "") {
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            while (true) {
                value = fmt.format(java.util.Date())
                delay(30_000L)
            }
        }
        if (showControls) {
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
                    Text(
                        text = "${movie.title}${currentEpisode?.let { " · ${it.title}" } ?: ""}",
                        color = CineDeckColors.TextPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    // 实心钨丝琥珀规格徽章（4K · 硬解 · 去广告开）
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(CineDeckColors.AccentAmber)
                            .padding(horizontal = 9.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = buildString {
                                append(if (movie.quality.isNotBlank() && movie.quality != "正片") "${movie.quality} · " else "")
                                append("硬解")
                                if (adFilterEnabled && !isLive) append(" · 去广告开")
                            },
                            color = CineDeckColors.DeepNight,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                val netInfo = if (netSpeedBytes > 1024.0) exoFormatSpeed(netSpeedBytes) else "${currentLine?.pingMs ?: 32}ms"
                Text(
                    "$netInfo · $playerClock",
                    color = CineDeckColors.TextPrimary.copy(alpha = 0.92f),
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // 右侧一体化三页签暗房抽屉（选集 | 切换线路 | 音轨/音量 + 底部 LED 分段音量条；打开后首帧自动聚焦进抽屉内容）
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
                // 顶部三页签切换条（琥珀下划线）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val tabs = listOf(
                        if (isLive) "频道" else "选集",
                        "切换线路",
                        "音轨/音量"
                    )
                    tabs.forEachIndexed { idx, label ->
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
                            Text(
                                label,
                                color = if (active) CineDeckColors.AccentGold else CineDeckColors.TextSecondary,
                                fontSize = 12.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                            if (active) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .width(36.dp)
                                        .height(2.dp)
                                        .background(CineDeckColors.AccentAmber)
                                )
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))

                // 中间内容区（随当前页签切换）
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
                                                currentEpIdx = ep.index
                                                pendingResumeSec = 0.0
                                                showEpisodeDrawer = false
                                            }
                                            .clip(cellShape)
                                            .background(if (selected) CineDeckColors.AccentAmber else Color(0xCC1E1A17))
                                            .border(1.dp, if (selected) CineDeckColors.AccentGold else CineDeckColors.HairlineBorder, cellShape)
                                            .padding(horizontal = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            shortTitle,
                                            color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1
                                        )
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
                            LazyColumn(
                                state = lineListState,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(2.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                itemsIndexed(allLines) { idx, line ->
                                    val selected = idx == activeLineIdx
                                    val rowShape = RoundedCornerShape(6.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(if (idx == activeLineIdx.coerceIn(0, (allLines.size - 1).coerceAtLeast(0))) Modifier.focusRequester(drawerContentFocus) else Modifier)
                                            .tvFocusClickable(shape = rowShape, focusScale = 1.02f) {
                                                if (idx != activeLineIdx) {
                                                    pendingResumeSec = positionSec
                                                    activeLineIdx = idx
                                                }
                                                showSourceDrawer = false
                                            }
                                            .clip(rowShape)
                                            .background(if (selected) CineDeckColors.AccentAmber else Color(0xCC1E1A17))
                                            .border(1.dp, if (selected) CineDeckColors.AccentGold else CineDeckColors.HairlineBorder, rowShape)
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(line.name, color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
                                        Text(line.pingMs?.let { "${it}ms" } ?: "${line.episodes.size}集", color = if (selected) CineDeckColors.DeepNight else CineDeckColors.AccentGold, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                    }
                                }
                            }
                        }
                        else -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                // 音量加减与静音
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier.weight(1f).height(32.dp).focusRequester(drawerContentFocus).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            isMuted = !isMuted
                                            exoPlayer.volume = if (isMuted) 0f else 1f
                                            toastMessage = if (isMuted) "已静音" else "已取消静音"
                                        }.darkroomButton(selected = isMuted),
                                        contentAlignment = Alignment.Center
                                    ) { Text(if (isMuted) "取消静音" else "静音", color = if (isMuted) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 11.sp) }
                                    Box(
                                        modifier = Modifier.width(46.dp).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val next = (currentVolume - 1).coerceAtLeast(0)
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                            currentVolume = next
                                            if (isMuted && next > 0) { isMuted = false; exoPlayer.volume = 1f }
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("－", color = CineDeckColors.TextPrimary, fontSize = 13.sp) }
                                    Box(
                                        modifier = Modifier.width(46.dp).height(32.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                            val next = (currentVolume + 1).coerceAtMost(maxVolume)
                                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                            currentVolume = next
                                            if (isMuted) { isMuted = false; exoPlayer.volume = 1f }
                                        }.darkroomButton(false),
                                        contentAlignment = Alignment.Center
                                    ) { Text("＋", color = CineDeckColors.TextPrimary, fontSize = 13.sp) }
                                }
                                if (audioTracks.size > 1) {
                                    Text("切换音轨（共 ${audioTracks.size} 条）", color = CineDeckColors.AccentGold, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                        audioTracks.take(4).forEach { opt ->
                                            Box(
                                                modifier = Modifier.weight(1f).height(30.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                                    exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                                                        .buildUpon()
                                                        .setOverrideForType(TrackSelectionOverride(opt.group.mediaTrackGroup, opt.trackIndex))
                                                        .build()
                                                    toastMessage = "已切换音轨：${opt.label}"
                                                }.darkroomButton(selected = opt.selected),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(opt.label, color = if (opt.selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary, fontSize = 10.sp, maxLines = 1)
                                            }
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
                                            toastMessage = "已记住本剧片头：${exoFormatTime(sec.toDouble())}"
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
                                var editingSubUrl by remember(showToolsDrawer) { mutableStateOf(false) }
                                if (!editingSubUrl) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(36.dp)
                                            .tvFocusClickable(shape = RoundedCornerShape(6.dp)) { editingSubUrl = true }
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color(0x6614110F))
                                            .border(1.dp, CineDeckColors.HairlineBorder, RoundedCornerShape(6.dp))
                                            .padding(horizontal = 10.dp),
                                        contentAlignment = Alignment.CenterStart
                                    ) {
                                        Text(
                                            text = customSubUrl.ifBlank { "外挂字幕 URL（按 OK 输入 .srt/.ass）" },
                                            color = if (customSubUrl.isBlank()) CineDeckColors.TextMuted else CineDeckColors.TextPrimary,
                                            fontSize = 10.5.sp,
                                            maxLines = 1
                                        )
                                    }
                                } else {
                                    OutlinedTextField(
                                        value = customSubUrl,
                                        onValueChange = { customSubUrl = it },
                                        placeholder = { Text("输入外挂字幕 URL (.srt/.ass/.vtt)", color = CineDeckColors.TextMuted, fontSize = 10.5.sp) },
                                        singleLine = true,
                                        shape = RoundedCornerShape(6.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = CineDeckColors.TextPrimary,
                                            unfocusedTextColor = CineDeckColors.TextPrimary,
                                            focusedBorderColor = CineDeckColors.AccentAmber,
                                            unfocusedBorderColor = CineDeckColors.HairlineBorder,
                                            cursorColor = CineDeckColors.AccentGold
                                        ),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                Box(
                                    modifier = Modifier.fillMaxWidth().height(34.dp).tvFocusClickable(shape = RoundedCornerShape(6.dp)) {
                                        val u = customSubUrl.trim()
                                        if (u.isNotEmpty()) {
                                            pendingResumeSec = positionSec
                                            activeSubtitleUrl = u
                                            toastMessage = "正在挂载外挂字幕..."
                                            showToolsDrawer = false
                                        }
                                    }.darkroomButton(selected = true),
                                    contentAlignment = Alignment.Center
                                ) { Text("加载外挂字幕", color = CineDeckColors.DeepNight, fontSize = 11.5.sp, fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }

                // 底部常驻柯达 LED 分段音量指示条（🔊 ||||||||||||||.... 原声 · 68%）
                Box(Modifier.fillMaxWidth().height(1.dp).background(CineDeckColors.HairlineBorder))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(if (isMuted) "🔇" else "🔊", fontSize = 13.sp)
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val totalBars = 18
                        val litBars = if (isMuted) 0 else ((volPct * totalBars) / 100).coerceIn(0, totalBars)
                        repeat(totalBars) { b ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(10.dp)
                                    .clip(RoundedCornerShape(1.dp))
                                    .background(if (b < litBars) CineDeckColors.AccentAmber else Color(0xFF3A322C))
                            )
                        }
                    }
                    val trackShort = audioTracks.firstOrNull { it.selected }?.label ?: "原声"
                    Text(
                        "$trackShort · ${if (isMuted) "静音" else "$volPct%"}",
                        color = CineDeckColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        // 底部无边框电影渐变蒙层播控区（行内时码 + 凹槽琥珀进度条 + 竖直金指针 + 7 枚底部胶囊控制键）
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
                val bufferedFraction = if (durationSec > 0.0) ((positionSec + bufferedSec) / durationSec).toFloat().coerceIn(0f, 1f) else 0f
                val displayPos = if ((isSeeking || dpadSeeking) && durationSec > 0) seekSliderValue * durationSec else positionSec
                val totalStr = if (durationSec > 0) exoFormatTime(durationSec) else "--:--"

                // 行内时码 + 凹槽进度条 + 竖直金指针（TV 左右快进仅在清屏后生效；播控栏展开时方向键顺畅切按钮，触屏仍支持点按/拖拽进度）
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        "${exoFormatTime(displayPos)} / $totalStr",
                        color = if (isSliderFocused) CineDeckColors.AccentGold else CineDeckColors.TextPrimary,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(26.dp)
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
                                    onDragStart = { isSeeking = true; dpadSeeking = false },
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
                        val trackH = if (isSliderFocused) 8.dp else 6.dp
                        Box(Modifier.fillMaxWidth().height(trackH).clip(RoundedCornerShape(3.dp)).background(Color(0x883A322C)))
                        if (bufferedFraction > 0f) {
                            Box(Modifier.fillMaxWidth(bufferedFraction).height(trackH).clip(RoundedCornerShape(3.dp)).background(CineDeckColors.AccentGold.copy(alpha = 0.28f)))
                        }
                        Box(
                            Modifier
                                .fillMaxWidth(seekSliderValue.coerceIn(0f, 1f))
                                .height(trackH)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Brush.horizontalGradient(listOf(CineDeckColors.AccentAmber, CineDeckColors.AccentGold)))
                        )
                        val needleW = if (isSliderFocused || isSeeking || dpadSeeking) 4.dp else 3.5.dp
                        val needleH = if (isSliderFocused || isSeeking || dpadSeeking) 22.dp else 18.dp
                        val needleOffsetX = with(androidx.compose.ui.platform.LocalDensity.current) {
                            ((trackWidthPx * seekSliderValue.coerceIn(0f, 1f)) - (needleW.toPx() / 2f))
                                .coerceIn(0f, (trackWidthPx - needleW.toPx()).coerceAtLeast(0f))
                                .toDp()
                        }
                        Box(
                            Modifier
                                .offset(x = needleOffsetX)
                                .width(needleW)
                                .height(needleH)
                                .clip(RoundedCornerShape(2.dp))
                                .background(CineDeckColors.AccentGold)
                        )
                    }
                }

                // 底部一排控制胶囊（可横向滚动避免小屏裁切 + 显式上下左右焦点边界，焦点绝不丢失）
                val epList = currentLine?.episodes ?: emptyList()
                val anyDrawerOpen = showEpisodeDrawer || showSourceDrawer || showToolsDrawer
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val pillShape = RoundedCornerShape(18.dp)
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
                                exoPlayer.playWhenReady = !isPaused
                            }
                            .clip(pillShape)
                            .background(Color(0xCC241F1B))
                            .border(1.dp, CineDeckColors.HairlineBorder, pillShape)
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
                                .clip(pillShape)
                                .background(Color(0xCC241F1B))
                                .border(1.dp, CineDeckColors.HairlineBorder, pillShape)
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
                                    exoPlayer.playbackParameters = PlaybackParameters(speeds[speedIdx])
                                }
                                .clip(pillShape)
                                .background(Color(0xCC241F1B))
                                .border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text("${speeds[speedIdx]}x 倍速", color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    }
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .focusProperties {
                                down = FocusRequester.Cancel
                                if (!anyDrawerOpen) up = backBtnFocusRequester
                            }
                            .tvFocusClickable(shape = pillShape) {
                                aspectIdx = (aspectIdx + 1) % aspectLabels.size
                                toastMessage = "画面比例：${aspectLabels[aspectIdx]}"
                            }
                            .clip(pillShape)
                            .background(Color(0xCC241F1B))
                            .border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { Text("画面 ${aspectLabels[aspectIdx]}", color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    if (!isLive && skipIntroSec > 0) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .focusProperties {
                                    down = FocusRequester.Cancel
                                    if (!anyDrawerOpen) up = backBtnFocusRequester
                                }
                                .tvFocusClickable(shape = pillShape) {
                                    exoPlayer.seekTo(exoPlayer.currentPosition + skipIntroSec * 1000L)
                                    toastMessage = "已快进 ${skipIntroSec} 秒跳过片头"
                                }
                                .clip(pillShape)
                                .background(Color(0xCC241F1B))
                                .border(1.dp, CineDeckColors.HairlineBorder, pillShape)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) { Text("跳过片头 ${skipIntroSec}s", color = CineDeckColors.TextPrimary, fontSize = 12.sp) }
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
