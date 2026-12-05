package com.cinedeck.app.ui.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.cinedeck.app.bridge.CineDeckRepository
import com.cinedeck.app.bridge.UiMovie
import com.cinedeck.app.ui.theme.CineDeckColors
import com.cinedeck.app.ui.theme.CinePosterImage
import com.cinedeck.app.ui.theme.liquidGlassPill
import com.cinedeck.app.ui.theme.liquidGlassSurface
import kotlinx.coroutines.launch

enum class MobileTab(val label: String) {
    Home("首页"), Library("片库"), History("历史"), Settings("设置"), Search("搜索")
}

@Composable
fun MobileAppShell(
    repo: CineDeckRepository,
    glassOpacity: Int,
    onGlassOpacityChange: (Int) -> Unit,
    onPlayMovie: (UiMovie, Int) -> Unit,
    onHomeReady: () -> Unit = {}
) {
    var activeTab by remember { mutableStateOf(MobileTab.Home) }
    var movies by remember { mutableStateOf<List<UiMovie>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var subUrlInput by remember { mutableStateOf(repo.subscriptionUrl) }
    var syncStatus by remember { mutableStateOf("") }
    var isSyncing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        movies = repo.loadHomeFeed()
        onHomeReady()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(Color(0xFF2B2220), Color(0xFF131926), CineDeckColors.DeepNight)
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 主页面内容
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .padding(bottom = 84.dp)
        ) {
            when (activeTab) {
                MobileTab.Home -> Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 12.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            androidx.compose.foundation.Image(
                                painter = androidx.compose.ui.res.painterResource(com.cinedeck.app.R.drawable.ic_prism_mark),
                                contentDescription = null,
                                modifier = Modifier.size(24.dp)
                            )
                            Text("PrismCine", color = CineDeckColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Row(
                            modifier = Modifier.liquidGlassPill(false).padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(CineDeckColors.StatusHealthy))
                            Text("38ms", color = CineDeckColors.TextPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }

                    // 顶部焦点续播玻璃卡
                    movies.firstOrNull()?.let { hero ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(168.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(Brush.linearGradient(listOf(Color(hero.accentHex), Color(0xFF1A2233))))
                                .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(24.dp))
                                .clickable { onPlayMovie(hero, 1) }
                                .padding(16.dp),
                            contentAlignment = Alignment.BottomStart
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                                Column {
                                    Text("继续观看 · ${hero.lastTimeText}", color = Color.White.copy(alpha = 0.78f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                    Text(hero.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                }
                                Box(
                                    modifier = Modifier.size(38.dp).liquidGlassPill(selected = true),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, null, tint = CineDeckColors.DeepNight, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }

                    Text("最近更新", color = CineDeckColors.TextSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        items(movies) { m ->
                            Column(
                                modifier = Modifier.clickable { onPlayMovie(m, 1) },
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(2f / 3f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Brush.linearGradient(listOf(Color(m.accentHex), Color(0xFF141824))))
                                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
                                ) {
                                    CinePosterImage(
                                        url = m.posterUrl,
                                        contentDescription = m.title,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }

                MobileTab.Library -> Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 12.dp)) {
                    Text("片库", color = CineDeckColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        items(movies) { m ->
                            Column(modifier = Modifier.clickable { onPlayMovie(m, 1) }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(2f / 3f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Brush.linearGradient(listOf(Color(m.accentHex), Color(0xFF141824))))
                                )
                                Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                }

                MobileTab.Search -> Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 12.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("搜索电影、剧集、动漫...", color = CineDeckColors.TextMuted) },
                        singleLine = true,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth()
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(movies.filter { searchQuery.isBlank() || it.title.contains(searchQuery, true) }) { m ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .liquidGlassSurface(RoundedCornerShape(20.dp))
                                    .clickable { onPlayMovie(m, 1) }
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text("${m.siteName} · ${m.quality}", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                                }
                                Text("${m.pingMs ?: 38}ms", color = CineDeckColors.StatusHealthy, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            }
                        }
                    }
                }

                MobileTab.History -> Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 12.dp)) {
                    Text("继续观看", color = CineDeckColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(movies.filter { it.progressPercent > 0 }) { m ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .liquidGlassSurface(RoundedCornerShape(20.dp))
                                    .clickable { onPlayMovie(m, 1) }
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text(m.title, color = CineDeckColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                    Text(m.lastTimeText, color = CineDeckColors.TextSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                                }
                                Text("${m.progressPercent}%", color = CineDeckColors.TextPrimary, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            }
                        }
                    }
                }

                MobileTab.Settings -> Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 12.dp)) {
                    Text("源与设置", color = CineDeckColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Column(
                        modifier = Modifier.fillMaxWidth().liquidGlassSurface(RoundedCornerShape(24.dp)).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("TVBox 订阅链接", color = CineDeckColors.TextSecondary, fontSize = 12.sp)
                        OutlinedTextField(
                            value = subUrlInput,
                            onValueChange = { subUrlInput = it },
                            placeholder = { Text("https://example.com/tvbox.json") },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .liquidGlassPill(selected = true)
                                .clickable(enabled = !isSyncing) {
                                    scope.launch {
                                        isSyncing = true
                                        syncStatus = "正在拉取 TVBox 订阅并并发测速..."
                                        val res = repo.syncSubscription(subUrlInput)
                                        isSyncing = false
                                        syncStatus = res.fold(
                                            onSuccess = { count ->
                                                movies = repo.loadHomeFeed()
                                                "已载入 $count 个可用站点，首页已刷新"
                                            },
                                            onFailure = { err -> err.message ?: "订阅解析失败" }
                                        )
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(if (isSyncing) "测速中..." else "保存并自动测速", color = CineDeckColors.DeepNight, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                        if (syncStatus.isNotBlank()) {
                            Text(syncStatus, color = CineDeckColors.StatusHealthy, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth().liquidGlassSurface(RoundedCornerShape(24.dp)).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("液态玻璃通透度", color = CineDeckColors.TextPrimary, fontSize = 13.sp)
                            Text("${glassOpacity}%", color = CineDeckColors.TextSecondary, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        }
                        Slider(
                            value = glassOpacity.toFloat(),
                            onValueChange = { onGlassOpacityChange(it.toInt()) },
                            valueRange = 18f..82f
                        )
                    }
                }
            }
        }

        // iOS 27 招牌：底部悬浮液态玻璃胶囊 + 独立圆形搜索球
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .liquidGlassPill(false)
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf(MobileTab.Home, MobileTab.Library, MobileTab.History, MobileTab.Settings).forEach { tab ->
                    val selected = activeTab == tab
                    Box(
                        modifier = Modifier
                            .height(42.dp)
                            .liquidGlassPill(selected = selected)
                            .clickable { activeTab = tab }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            tab.label,
                            color = if (selected) CineDeckColors.DeepNight else CineDeckColors.TextPrimary.copy(alpha = 0.8f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(56.dp)
                    .liquidGlassPill(selected = activeTab == MobileTab.Search)
                    .clickable { activeTab = MobileTab.Search },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = "搜索",
                    tint = if (activeTab == MobileTab.Search) CineDeckColors.DeepNight else CineDeckColors.TextPrimary
                )
            }
        }
    }
}
