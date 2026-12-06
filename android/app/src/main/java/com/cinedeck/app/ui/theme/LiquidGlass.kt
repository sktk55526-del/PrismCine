package com.cinedeck.app.ui.theme

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * PrismCine · 柯达 35mm 胶片暗房设计系统（Suite G）
 * 彻底移除液态玻璃模糊/高光折射，采用哑光暗房底片材质 + 1dp 精密细线 + 钨丝琥珀光学取景器焦点框。
 */
data class LiquidGlassConfig(
    val opacity: Float = 0.94f,
    val lowPowerMode: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
)

val LocalLiquidGlass = staticCompositionLocalOf { LiquidGlassConfig() }

object CineDeckColors {
    val DeepNight = Color(0xFF14110F)       // 暖炭暗房画布
    val FilmSurface = Color(0xFF1E1A17)     // 熏黑哑光底片面板
    val FilmElevated = Color(0xFF27221E)    // 暗房弹窗 / 抽屉层
    val HairlineBorder = Color(0xFF332C26)  // 1dp 胶片细线边框
    val StrongBorder = Color(0xFF4A4037)    // 强化胶片边框
    val AccentAmber = Color(0xFFF59E0B)     // 钨丝琥珀主强调色
    val AccentGold = Color(0xFFFFD166)      // 柯达底片金（帧码 / 时码）
    val DarkroomRuby = Color(0xFFD93829)    // 暗房安全灯红（LIVE / 4K / 警示）

    val TextPrimary = Color(0xFFF5EFE6)     // 暖象牙白主字
    val TextSecondary = Color(0xFFA89F91)   // 暖灰褐副字
    val TextMuted = Color(0xFF786E62)       // 暗房弱化字
    val StatusHealthy = Color(0xFF4ADE80)   // 健康绿灯
    val StatusError = Color(0xFFD93829)     // 暗房警示红
    val ProgressBlue = Color(0xFFF59E0B)    // 钨丝琥珀进度条
}

@Composable
fun ProvideLiquidGlass(
    config: LiquidGlassConfig,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalLiquidGlass provides config, content = content)
}

/**
 * 顶部极细 35mm 胶片齿孔装饰带（柯达暗房视觉标志）
 */
@Composable
fun KodakSprocketStrip(modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(5.dp)
    ) {
        val pitch = 22.dp.toPx()
        val holeW = 7.dp.toPx()
        val holeH = 2.6.dp.toPx()
        val topY = (size.height - holeH) / 2f
        val color = CineDeckColors.AccentAmber.copy(alpha = 0.16f)
        var x = 8.dp.toPx()
        while (x + holeW < size.width) {
            drawRoundRect(
                color = color,
                topLeft = Offset(x, topY),
                size = Size(holeW, holeH),
                cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx())
            )
            x += pitch
        }
        drawLine(
            color = CineDeckColors.HairlineBorder,
            start = Offset(0f, size.height - 0.5f),
            end = Offset(size.width, size.height - 0.5f),
            strokeWidth = 1f
        )
    }
}

/**
 * 纯哑光暗房面板（零玻璃渐变、零镜面反光）
 */
@Composable
fun Modifier.darkroomPanel(
    shape: Shape = RoundedCornerShape(8.dp),
    elevated: Boolean = false,
    borderWidth: Dp = 1.dp,
    borderColor: Color = if (elevated) CineDeckColors.StrongBorder else CineDeckColors.HairlineBorder
): Modifier {
    val bg = if (elevated) CineDeckColors.FilmElevated else CineDeckColors.FilmSurface
    return this
        .clip(shape)
        .background(bg)
        .border(borderWidth, borderColor, shape)
}

/**
 * 暗房 6dp 直角按键 / 芯片
 */
@Composable
fun Modifier.darkroomButton(selected: Boolean = false): Modifier {
    val shape = RoundedCornerShape(6.dp)
    return if (selected) {
        this
            .clip(shape)
            .background(CineDeckColors.AccentAmber)
            .border(1.dp, CineDeckColors.AccentGold, shape)
    } else {
        this
            .clip(shape)
            .background(CineDeckColors.FilmSurface)
            .border(1.dp, CineDeckColors.HairlineBorder, shape)
    }
}

/**
 * 暗房 5dp 筛选标签（选中态：半透琥珀底 + 1dp 琥珀细框，不再刺眼大黄块）
 */
@Composable
fun Modifier.darkroomChip(selected: Boolean = false): Modifier {
    val shape = RoundedCornerShape(5.dp)
    return if (selected) {
        this
            .clip(shape)
            .background(CineDeckColors.AccentAmber.copy(alpha = 0.18f))
            .border(1.dp, CineDeckColors.AccentAmber, shape)
    } else {
        this
            .clip(shape)
            .background(CineDeckColors.FilmSurface)
            .border(1.dp, CineDeckColors.HairlineBorder, shape)
    }
}

// 兼容旧引用：全部统一映射到哑光柯达暗房材质（彻底告别液态玻璃）
@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape = RoundedCornerShape(8.dp),
    elevated: Boolean = false,
    borderWidth: Dp = 1.dp
): Modifier = darkroomPanel(
    shape = RoundedCornerShape(8.dp),
    elevated = elevated,
    borderWidth = borderWidth
)

@Composable
fun Modifier.liquidGlassPill(selected: Boolean = false): Modifier = darkroomButton(selected = selected)

/**
 * TV 遥控器焦点框（款式 2 · 钨丝双层柔光环）：
 * - 内圈 2.5dp 极亮底片金实框 + 外层柔和钨丝琥珀双层光晕，客厅 4 米外一眼锁焦。
 */
@Composable
fun Modifier.tvFocusClickable(
    shape: Shape = RoundedCornerShape(6.dp),
    enabled: Boolean = true,
    focusScale: Float = 1.04f,
    borderWidth: Dp = 2.4.dp,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isFocused) focusScale else 1f,
        animationSpec = tween(durationMillis = 110),
        label = "tvFocusScale"
    )

    LaunchedEffect(isFocused) {
        if (isFocused) onFocused?.invoke()
    }

    return this
        .zIndex(if (isFocused) 2f else 0f)
        .scale(scale)
        .drawWithContent {
            drawContent()
            if (isFocused) {
                val outline = shape.createOutline(size, layoutDirection, this)
                val strokePx = borderWidth.toPx()
                // 1) 最外层柔和弥散钨丝琥珀光晕
                drawOutline(
                    outline = outline,
                    color = CineDeckColors.AccentAmber.copy(alpha = 0.24f),
                    style = Stroke(width = strokePx * 3.6f)
                )
                // 2) 中层琥珀光环
                drawOutline(
                    outline = outline,
                    color = CineDeckColors.AccentAmber.copy(alpha = 0.48f),
                    style = Stroke(width = strokePx * 2.0f)
                )
                // 3) 内层极亮底片金实框
                drawOutline(
                    outline = outline,
                    color = CineDeckColors.AccentGold,
                    style = Stroke(width = strokePx)
                )
            }
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            onClick = onClick
        )
}
