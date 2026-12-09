package com.cinedeck.app.player

import android.content.Context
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
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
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
@Composable
fun IjkPlayerScreen(
    movie: UiMovie,
    episodeIndex: Int,
    lines: List<UiPlayLine>,
    hwDecode: Boolean,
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
    var danmakuEnabled by remember { mutableStateOf(false) }
    var danmakuItems by remember(movie.id, currentEpIdx) { mutableStateOf<List<DanmakuItem>>(emptyList()) }
    var showSourceDrawer by remember { mutableStateOf(false) }
    var showEpisodeDrawer by remember { mutableStateOf(false) }
    var showToolsDrawer by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }

    var positionSec by remember { mutableDoubleStateOf(0.0) }
    var durationSec by remember { mutableDoubleStateOf(0.0) }
    var isBuffering by remember { mutableStateOf(true) }
    var isPrepared by remember { mutableStateOf(false) }
    var isSeeking by remember { mutableStateOf(false) }
    var dpadSeeking by remember { mutableStateOf(false) }
    var dpadSeekTick by remember { mutableIntStateOf(0) }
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
    val cleanScreenFocusRequester = remember { FocusRequester() }

    val surfaceHolderRef = remember { mutableStateOf<SurfaceHolder?>(null) }
    val playerRef = remember { mutableStateOf<IjkMediaPlayer?>(null) }

    val currentLine = allLines.getOrNull(activeLineIdx) ?: allLines.firstOrNull()
    val currentEpisode = currentLine?.episodes?.find { it.index == currentEpIdx }
        ?: currentLine?.episodes?.getOrNull((currentEpIdx - 1).coerceAtLeast(0))
        ?: currentLine?.episodes?.firstOrNull()
    val rawStreamUrl = currentEpisode?.streamUrl?.trim().orEmpty()
    val parsedStreamParts = remember(rawStreamUrl) {
        val parts = rawStreamUrl.split("|")
        val cleanUrl = parts.firstOrNull()?.trim().orEmpty()
        val hdrs = mutableMapOf<String, String>()
        parts.drop(1).forEach { seg ->
            val idx = seg.indexOf('=')
            if (idx > 0) {
                val k = seg.substring(0, idx).trim()
                val v = seg.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) hdrs[k] = v
            }
        }
        cleanUrl to hdrs
    }
    val streamUrl = remember(parsedStreamParts.first, adFilterEnabled, isLive) {
        val clean = parsedStreamParts.first
        if (clean.isEmpty()) ""
        else if (isLive || parsedStreamParts.second.isNotEmpty()) clean
        else LocalAdFilterProxy.wrapIfEnabled(clean, adFilterEnabled)
    }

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
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "max-buffer-size", 15L * 1024L * 1024L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_streamed", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect_delay_max", 3L)
            // 广电直播 MPEG-TS 流需要足够探测窗口才能完整识别 MP2 / AC-3 / E-AC-3 音轨
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", if (isLive) 1_048_576L else 409_600L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "analyzeduration", if (isLive) 1_500_000L else 600_000L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "user_agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124.0.0.0 Mobile Safari/537.36")
            if (parsedStreamParts.second.isNotEmpty()) {
                val hdrStr = parsedStreamParts.second.entries.joinToString("\r\n") { "${it.key}: ${it.value}" } + "\r\n"
                setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "headers", hdrStr)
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
                isBuffering = false
                toastMessage = "当前线路解码失败，建议切换其他线路"
                true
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

    LaunchedEffect(streamUrl, surfaceHolderRef.value) {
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
                        (line.episodes.any { it.index == currentEpIdx && it.streamUrl.isNotBlank() } ||
                            line.episodes.getOrNull((currentEpIdx - 1).coerceAtLeast(0))?.streamUrl?.isNotBlank() == true ||
                            (currentEpIdx <= 1 && line.episodes.firstOrNull()?.streamUrl?.isNotBlank() == true))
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
                } else if (!isLive && !introSkippedForEp && savedIntroSec > 5L && dur > savedIntroSec + 15 && pos in 0.5..(savedIntroSec - 2).toDouble()) {
                    introSkippedForEp = true
                    toastMessage = "已按本剧记忆跳过片头"
                    runCatching { p.seekTo(savedIntroSec * 1000L) }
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
                            LocalAdFilterProxy.prefetchNextEpisode(nextEp.streamUrl)
                            toastMessage = "已预加载下一集「${nextEp.title}」"
                        }
                    }
                }
                if (!isLive && !outroTriggeredForEp && savedOutroSec > 5L && dur > savedOutroSec + 30 && pos >= dur - savedOutroSec && !isPaused) {
                    outroTriggeredForEp = true
                    switchToNextEpisode(autoTriggered = true)
                } else if (!isLive && dur > 30.0 && pos >= dur - 1.5 && !isPaused) {
                    switchToNextEpisode(autoTriggered = true)
                }
            }
            tick++
            if (tick % 2 == 0) {
                val nowRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
                val nowTs = System.currentTimeMillis()
                val dt = (nowTs - lastTs).coerceAtLeast(1L)
                netSpeedBytes = ((nowRx - lastRx).coerceAtLeast(0L) * 1000.0) / dt
                lastRx = nowRx
                lastTs = nowTs
            }
            delay(250)
        }
    }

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
            releasePlayer()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { showControls = !showControls } }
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
                                        val step = (10.0 / durationSec).toFloat().coerceIn(0.008f, 0.12f)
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
                                        val step = (10.0 / durationSec).toFloat().coerceIn(0.008f, 0.12f)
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
                                    if (dpadSeeking) commitSeek(seekSliderValue)
                                    else showControls = true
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
                            LazyVerticalGrid(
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
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(2.dp), modifier = Modifier.fillMaxWidth()) {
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
                val pillShape = RoundedCornerShape(18.dp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .focusRequester(seekFocusRequester)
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
                                .height(34.dp).tvFocusClickable(shape = pillShape) { switchToNextEpisode(false) }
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
                                .height(34.dp).tvFocusClickable(shape = pillShape) {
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
                                .height(34.dp).tvFocusClickable(shape = pillShape) {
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
                                .height(34.dp).tvFocusClickable(shape = pillShape) {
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
                            .height(34.dp).tvFocusClickable(shape = pillShape) {
                                val next = !showSourceDrawer
                                showEpisodeDrawer = false; showToolsDrawer = false; showSourceDrawer = next
                            }
                            .clip(pillShape)
                            .background(if (showSourceDrawer) CineDeckColors.AccentAmber.copy(alpha = 0.25f) else Color(0xCC241F1B))
                            .border(1.dp, if (showSourceDrawer) CineDeckColors.AccentAmber else CineDeckColors.HairlineBorder, pillShape)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) { Text("切换线路 (${allLines.size})", color = if (showSourceDrawer) CineDeckColors.AccentGold else CineDeckColors.TextPrimary, fontSize = 12.sp) }
                    if (!isLive) {
                        Box(
                            modifier = Modifier
                                .height(34.dp).tvFocusClickable(shape = pillShape) {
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
