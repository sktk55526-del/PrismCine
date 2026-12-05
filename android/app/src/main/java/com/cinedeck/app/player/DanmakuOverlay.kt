package com.cinedeck.app.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

data class DanmakuItem(
    val timeSec: Double,
    val text: String,
    val colorInt: Int = 0xFFFFFF
)

/**
 * 轻量级在线弹幕客户端（借鉴 tvbox-desktop）：
 * - 尝试从公开弹幕接口（弹弹play）按片名 + 集数拉取真实弹幕
 * - 所有网络异常静默降级为空列表，绝不干扰正常播放
 */
object DanmakuRepository {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    suspend fun fetchDanmaku(title: String, episodeIndex: Int): List<DanmakuItem> = withContext(Dispatchers.IO) {
        val clean = title.trim()
            .replace(Regex("(第[0-9一二三四五六七八九十百]+[季部])"), "")
            .trim()
        if (clean.isEmpty()) return@withContext emptyList()

        runCatching {
            val encoded = URLEncoder.encode(clean, "UTF-8")
            val searchReq = Request.Builder()
                .url("https://api.dandanplay.net/api/v2/search/episodes?anime=$encoded")
                .header("Accept", "application/json")
                .header("User-Agent", "PrismCine/1.0")
                .build()
            val episodeId = client.newCall(searchReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                val animes = root.optJSONArray("animes") ?: return@use null
                if (animes.length() == 0) return@use null
                val firstAnime = animes.optJSONObject(0) ?: return@use null
                val eps = firstAnime.optJSONArray("episodes") ?: return@use null
                if (eps.length() == 0) return@use null
                val targetIdx = (episodeIndex - 1).coerceIn(0, eps.length() - 1)
                eps.optJSONObject(targetIdx)?.optLong("episodeId")
            } ?: return@withContext emptyList()

            val commentReq = Request.Builder()
                .url("https://api.dandanplay.net/api/v2/comment/$episodeId?withRelated=true")
                .header("Accept", "application/json")
                .header("User-Agent", "PrismCine/1.0")
                .build()
            client.newCall(commentReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val comments = JSONObject(resp.body?.string().orEmpty()).optJSONArray("comments")
                    ?: return@use emptyList()
                val out = ArrayList<DanmakuItem>(comments.length().coerceAtMost(800))
                for (i in 0 until comments.length().coerceAtMost(800)) {
                    val c = comments.optJSONObject(i) ?: continue
                    val p = c.optString("p").split(",")
                    val m = c.optString("m").trim()
                    if (m.isEmpty() || p.isEmpty()) continue
                    val t = p[0].toDoubleOrNull() ?: continue
                    val col = p.getOrNull(2)?.toIntOrNull() ?: 0xFFFFFF
                    out.add(DanmakuItem(t, m, col))
                }
                out.sortedBy { it.timeSec }
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * 极简高效屏幕上方 1/3 弹幕飘屏层（不遮挡底部字幕，60fps 轻量渲染）
 */
@Composable
fun DanmakuOverlay(
    items: List<DanmakuItem>,
    positionSec: Double,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    if (!enabled || items.isEmpty()) return
    var widthPx by remember { mutableIntStateOf(1280) }
    val density = LocalDensity.current
    val durationOnScreen = 7.5 // 每条弹幕横穿屏幕耗时 7.5 秒

    val activeItems = remember(items, (positionSec * 4).toInt()) {
        items.filter { it.timeSec <= positionSec && positionSec - it.timeSec <= durationOnScreen }.take(18)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { widthPx = it.width.coerceAtLeast(320) }
    ) {
        val topPaddingPx = with(density) { 46.dp.toPx() }
        val rowHeightPx = with(density) { 28.dp.toPx() }

        activeItems.forEach { item ->
            val progress = ((positionSec - item.timeSec) / durationOnScreen).coerceIn(0.0, 1.0)
            val lane = abs(item.text.hashCode() + item.timeSec.toInt()) % 5
            val xPx = (widthPx * (1.05 - progress * 1.45)).roundToInt()
            val yPx = (topPaddingPx + lane * rowHeightPx).roundToInt()
            val color = Color(0xFF000000L or (item.colorInt.toLong() and 0xFFFFFFL)).copy(alpha = 0.88f)

            Text(
                text = item.text,
                color = color,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                style = TextStyle(
                    shadow = Shadow(
                        color = Color.Black.copy(alpha = 0.85f),
                        offset = Offset(1.5f, 1.5f),
                        blurRadius = 3f
                    )
                ),
                modifier = Modifier.offset { IntOffset(xPx, yPx) }
            )
        }
    }
}
