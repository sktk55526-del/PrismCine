package com.cinedeck.app

import android.app.UiModeManager
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.LanRemoteServer
import com.cinedeck.app.bridge.TvDeviceProfiler
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.bridge.UiPlayLine
import com.cinedeck.app.player.ExoPlayerScreen
import com.cinedeck.app.player.LocalAdFilterProxy
import com.cinedeck.app.player.MpvPlayerScreen
import com.cinedeck.app.ui.mobile.MobileAppShell
import com.cinedeck.app.ui.theme.LiquidGlassConfig
import com.cinedeck.app.ui.theme.PosterImageLoader
import com.cinedeck.app.ui.theme.ProvideLiquidGlass
import com.cinedeck.app.ui.tv.TvAppShell
import com.cinedeck.app.ui.tv.TvNavState
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private fun isTelevisionDevice(): Boolean {
        val uiModeManager = getSystemService(UI_MODE_SERVICE) as UiModeManager
        return uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PosterImageLoader.init(applicationContext)
        LocalAdFilterProxy.ensureStarted()
        LanRemoteServer.ensureStarted()

        val repo = CineDeckRepository(applicationContext)
        val deviceProfile = TvDeviceProfiler.detect(applicationContext)
        val isTv = isTelevisionDevice()

        setContent {
            var glassOpacity by remember { mutableIntStateOf(repo.glassOpacity) }
            var playingMovie by remember { mutableStateOf<Pair<UiMovie, Int>?>(null) }
            var activeLines by remember { mutableStateOf<List<UiPlayLine>>(emptyList()) }
            val tvNavState = remember { TvNavState() }
            val scope = rememberCoroutineScope()

            ProvideLiquidGlass(
                config = LiquidGlassConfig(
                    opacity = glassOpacity / 100f,
                    lowPowerMode = deviceProfile.lowPowerGlass
                )
            ) {
                val playing = playingMovie
                if (playing != null) {
                    val isLive = playing.first.siteKey == "iptv"
                    val initialPos = if (isLive) 0L else repo.getSavedProgressSec(playing.first, playing.second)
                    val seriesIntro = if (isLive) 0L else repo.getSeriesSkipIntro(playing.first.title)
                    val seriesOutro = if (isLive) 0L else repo.getSeriesSkipOutro(playing.first.title)
                    val crossLoader: (suspend () -> List<UiPlayLine>)? = if (isLive) null else {
                        { repo.loadCrossSiteLines(playing.first, activeLines) }
                    }
                    if (repo.useExoPlayer) {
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
                            onSaveProgress = { ep, pos, dur ->
                                repo.saveWatchProgress(playing.first, ep, pos, dur)
                            },
                            onLoadCrossSiteLines = crossLoader,
                            onBack = { playingMovie = null }
                        )
                    } else {
                        MpvPlayerScreen(
                            movie = playing.first,
                            episodeIndex = playing.second,
                            lines = activeLines,
                            hwDecode = repo.hwDecode,
                            skipIntroSec = repo.skipIntroSec,
                            adFilterEnabled = repo.adFilterEnabled,
                            isLive = isLive,
                            initialPositionSec = initialPos,
                            seriesSkipIntroSec = seriesIntro,
                            seriesSkipOutroSec = seriesOutro,
                            onSaveSeriesSkipIntro = { sec -> repo.setSeriesSkipIntro(playing.first.title, sec) },
                            onSaveSeriesSkipOutro = { secFromEnd -> repo.setSeriesSkipOutro(playing.first.title, secFromEnd) },
                            onSaveProgress = { ep, pos, dur ->
                                repo.saveWatchProgress(playing.first, ep, pos, dur)
                            },
                            onLoadCrossSiteLines = crossLoader,
                            onBack = { playingMovie = null }
                        )
                    }
                } else {
                    val onPlay: (UiMovie, Int) -> Unit = { movie, ep ->
                        scope.launch {
                            repo.recordPlayStart(movie, ep)
                            activeLines = repo.loadPlayLines(movie)
                            playingMovie = movie to ep
                        }
                    }

                    if (isTv) {
                        TvAppShell(
                            repo = repo,
                            deviceProfile = deviceProfile,
                            navState = tvNavState,
                            glassOpacity = glassOpacity,
                            onGlassOpacityChange = {
                                glassOpacity = it
                                repo.savePreferences(it, repo.hwDecode)
                            },
                            onPlayMovie = onPlay,
                            onExitApp = { finish() }
                        )
                    } else {
                        MobileAppShell(
                            repo = repo,
                            glassOpacity = glassOpacity,
                            onGlassOpacityChange = {
                                glassOpacity = it
                                repo.savePreferences(it, repo.hwDecode)
                            },
                            onPlayMovie = onPlay
                        )
                    }
                }
            }
        }
    }
}
