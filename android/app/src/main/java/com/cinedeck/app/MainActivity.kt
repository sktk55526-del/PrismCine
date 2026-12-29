package com.cinedeck.app

import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.CloudDriveRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.NetdiskPanRepository
import com.cinedeck.app.bridge.TvDeviceProfiler
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.player.ExoPlayerScreen
import com.cinedeck.app.player.IjkPlayerScreen
import com.cinedeck.app.player.LocalAdFilterProxy
import com.cinedeck.app.ui.mobile.MobileAppShell
import com.cinedeck.app.ui.theme.LocalTvFocusEnabled
import com.cinedeck.app.ui.theme.PosterImageLoader
import com.cinedeck.app.ui.tv.TvAppShell
import com.cinedeck.app.ui.tv.TvNavState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private fun isTelevisionDevice(): Boolean {
        val uiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
        return uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_PrismCine)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        PosterImageLoader.init(applicationContext)
        LocalAdFilterProxy.ensureStarted()
        LanRemoteServer.ensureStarted()

        val repo = CineDeckRepository(applicationContext)
        val deviceProfile = TvDeviceProfiler.detect(applicationContext)
        val isTv = if (intent.getBooleanExtra("force_mobile", false)) false else isTelevisionDevice()

        setContent {
            var playingMovie by remember { mutableStateOf<Pair<UiMovie, Int>?>(null) }
            // Triple(reasonToast, currentEpIdx, currentPosSec) preserved seamlessly when ExoPlayer falls back to IJK
            var ijkFallbackState by remember(playingMovie) { mutableStateOf<Triple<String, Int, Long>?>(null) }
            var activeLines by remember { mutableStateOf<List<UiPlayLine>>(emptyList()) }
            var showSplash by remember { mutableStateOf(true) }
            var homeDataReady by remember { mutableStateOf(false) }
            var minSplashElapsed by remember { mutableStateOf(false) }
            val tvNavState = remember { TvNavState() }
            val scope = rememberCoroutineScope()

            // 最少展示 1.2s，等首页片单与海报预加载就绪后再淡出（最长 3.2s 兜底，绝不卡死）
            LaunchedEffect(Unit) {
                delay(1200)
                minSplashElapsed = true
                delay(2000)
                showSplash = false
            }
            LaunchedEffect(homeDataReady, minSplashElapsed) {
                if (homeDataReady && minSplashElapsed) {
                    delay(250)
                    showSplash = false
                }
            }

            // 手机端进入播放自动横屏沉浸全屏，退出播放自动恢复竖屏与系统栏
            LaunchedEffect(playingMovie != null) {
                if (!isTv) {
                    val isPlaying = playingMovie != null
                    requestedOrientation = if (isPlaying) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    if (isPlaying) {
                        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                    } else {
                        controller.show(WindowInsetsCompat.Type.systemBars())
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                val playing = playingMovie
                val onPlay: (UiMovie, Int) -> Unit = { movie, ep ->
                    scope.launch {
                        val isSpecial = movie.siteKey == "iptv" || movie.siteKey.startsWith("cloud_")
                        if (!isSpecial) repo.recordPlayStart(movie, ep)
                        activeLines = repo.loadPlayLines(movie)
                        playingMovie = movie to ep
                    }
                }

                // 保持主壳始终挂载在底层（不因进出播放器而重建）；播片时通过 LocalTvFocusEnabled=false 屏蔽底层焦点，彻底杜绝播放器内按方向键焦点穿透到底层
                val isPlayerOpen = playing != null
                if (isTv) {
                    CompositionLocalProvider(LocalTvFocusEnabled provides !isPlayerOpen) {
                        TvAppShell(
                            repo = repo,
                            deviceProfile = deviceProfile,
                            navState = tvNavState,
                            isPlayerOpen = isPlayerOpen,
                            onPlayMovie = onPlay,
                            onExitApp = { finish() },
                            onHomeReady = { homeDataReady = true }
                        )
                    }
                } else {
                    MobileAppShell(
                        repo = repo,
                        isPlayerOpen = isPlayerOpen,
                        onPlayMovie = onPlay,
                        onHomeReady = { homeDataReady = true }
                    )
                }

                if (playing != null) {
                    val isLive = playing.first.siteKey == "iptv"
                    val isCloud = playing.first.siteKey.startsWith("cloud_")
                    val firstEpStreamUrl = activeLines.firstOrNull()?.episodes
                        ?.find { it.index == playing.second }?.streamUrl
                        ?: activeLines.firstOrNull()?.episodes?.getOrNull((playing.second - 1).coerceAtLeast(0))?.streamUrl
                        ?: ""
                    val isFirstEpCloud = isCloud ||
                        CloudDriveRepository.isCloudStreamUrl(firstEpStreamUrl) ||
                        NetdiskPanRepository.isPanStreamUrl(firstEpStreamUrl)
                    val initialPos = when {
                        isLive -> 0L
                        isFirstEpCloud -> CloudDriveRepository.getCloudProgressSec(applicationContext, playing.first.siteKey, firstEpStreamUrl)
                        else -> repo.getSavedProgressSec(playing.first, playing.second)
                    }
                    val seriesIntro = if (isLive) 0L else repo.getSeriesSkipIntro(playing.first.title)
                    val seriesOutro = if (isLive) 0L else repo.getSeriesSkipOutro(playing.first.title)
                    val crossLoader: (suspend () -> List<UiPlayLine>)? = if (isLive || isFirstEpCloud) null else {
                        { repo.loadCrossSiteLines(playing.first, activeLines) }
                    }
                    val saveProgressCallback: (Int, Long, Long) -> Unit = { ep, pos, dur ->
                        tvNavState.selectedEpisode = ep
                        val epUrl = activeLines.firstOrNull()?.episodes
                            ?.find { it.index == ep }?.streamUrl
                            ?: activeLines.firstOrNull()?.episodes?.getOrNull((ep - 1).coerceAtLeast(0))?.streamUrl
                            ?: firstEpStreamUrl
                        val epIsCloud = isCloud ||
                            CloudDriveRepository.isCloudStreamUrl(epUrl) ||
                            NetdiskPanRepository.isPanStreamUrl(epUrl)
                        if (epIsCloud) {
                            CloudDriveRepository.saveCloudProgress(applicationContext, playing.first.siteKey, epUrl, pos, dur)
                        }
                        if (!isCloud) {
                            repo.saveWatchProgress(playing.first, ep, pos, dur)
                        }
                    }
                    if (repo.useExoPlayer && ijkFallbackState == null) {
                        ExoPlayerScreen(
                            movie = playing.first,
                            episodeIndex = playing.second,
                            lines = activeLines,
                            skipIntroSec = repo.skipIntroSec,
                            adFilterEnabled = repo.adFilterEnabled,
                            isLive = isLive,
                            deviceProfile = deviceProfile,
                            initialPositionSec = initialPos,
                            seriesSkipIntroSec = seriesIntro,
                            seriesSkipOutroSec = seriesOutro,
                            onSaveSeriesSkipIntro = { sec -> repo.setSeriesSkipIntro(playing.first.title, sec) },
                            onSaveSeriesSkipOutro = { secFromEnd -> repo.setSeriesSkipOutro(playing.first.title, secFromEnd) },
                            onSaveProgress = saveProgressCallback,
                            onLoadCrossSiteLines = crossLoader,
                            onFallbackToIjk = { reason, epIdx, posSec ->
                                ijkFallbackState = Triple(reason, epIdx, posSec)
                            },
                            onBack = { playingMovie = null }
                        )
                    } else {
                        val fb = ijkFallbackState
                        val ijkEp = fb?.second ?: playing.second
                        val ijkPos = fb?.third?.takeIf { it > 0L } ?: initialPos
                        IjkPlayerScreen(
                            movie = playing.first,
                            episodeIndex = ijkEp,
                            lines = activeLines,
                            hwDecode = repo.hwDecode,
                            adFilterEnabled = repo.adFilterEnabled,
                            isLive = isLive,
                            initialPositionSec = ijkPos,
                            initialToastMessage = fb?.first,
                            seriesSkipIntroSec = seriesIntro,
                            seriesSkipOutroSec = seriesOutro,
                            onSaveSeriesSkipIntro = { sec -> repo.setSeriesSkipIntro(playing.first.title, sec) },
                            onSaveSeriesSkipOutro = { secFromEnd -> repo.setSeriesSkipOutro(playing.first.title, secFromEnd) },
                            onSaveProgress = saveProgressCallback,
                            onLoadCrossSiteLines = crossLoader,
                            onBack = { playingMovie = null }
                        )
                    }
                }

                    // 冷启动大图标过渡层：无缝衔接系统原生 Splash，0.65s 后平滑淡出进入首页
                    AnimatedVisibility(
                        visible = showSplash,
                        exit = fadeOut(animationSpec = tween(durationMillis = 380))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.radialGradient(
                                        colors = listOf(
                                            Color(0xFF332316),
                                            Color(0xFF1E1814),
                                            Color(0xFF14110F)
                                        )
                                    )
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.ic_splash_logo),
                                    contentDescription = "PrismCine",
                                    modifier = Modifier.size(148.dp)
                                )
                                Text(
                                    text = "PrismCine",
                                    color = Color(0xFFF5EFE6),
                                    fontSize = 28.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 2.sp
                                )
                                Text(
                                    text = "棱镜影视",
                                    color = Color(0xFFA89F91),
                                    fontSize = 13.sp,
                                    letterSpacing = 4.sp
                                )
                            }
                        }
                    }
                }
        }
    }
}
