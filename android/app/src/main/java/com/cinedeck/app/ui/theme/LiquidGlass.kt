package com.cinedeck.app.ui.theme

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/**
 * iOS 27 Liquid Glass 视觉参数：
 * - opacity: 0.15f..0.85f，对应右上角/设置里的“玻璃通透度滑块”
 * - lowPowerMode: 老电视盒子可开启轻量降级，保证遥控器 60fps 丝滑不掉帧
 */
data class LiquidGlassConfig(
    val opacity: Float = 0.44f,
    val lowPowerMode: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
)

val LocalLiquidGlass = staticCompositionLocalOf { LiquidGlassConfig() }

object CineDeckColors {
    val DeepNight = Color(0xFF0C0E14)
    val TextPrimary = Color(0xFFF5F7FA)
    val TextSecondary = Color(0xFFB8C0CC)
    val TextMuted = Color(0xFF828B99)
    val StatusHealthy = Color(0xFF34D399)
    val StatusError = Color(0xFFF87171)
    val ProgressBlue = Color(0xFF93C5FD)
}

@Composable
fun ProvideLiquidGlass(
    config: LiquidGlassConfig,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalLiquidGlass provides config, content = content)
}

/**
 * 液态玻璃表面修饰器：
 * 还原 iOS 27 的半透明折射填充 + 顶部镜面高光边线 + 微暗外轮廓。
 */
@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape = RoundedCornerShape(24.dp),
    elevated: Boolean = false,
    borderWidth: Dp = 1.dp
): Modifier {
    val cfg = LocalLiquidGlass.current
    val baseAlpha = (if (elevated) cfg.opacity + 0.12f else cfg.opacity).coerceIn(0.18f, 0.90f)
    val topHighlightAlpha = if (cfg.lowPowerMode) 0.16f else 0.24f

    val fillBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = topHighlightAlpha * (1f - baseAlpha * 0.35f)),
            Color(0xFF1C202A).copy(alpha = baseAlpha),
            Color(0xFF11141C).copy(alpha = (baseAlpha + 0.10f).coerceAtMost(0.92f))
        )
    )

    val rimBrush = Brush.verticalGradient(
        colors = listOf(
            Color.White.copy(alpha = 0.36f),
            Color.White.copy(alpha = 0.14f),
            Color.Black.copy(alpha = 0.32f)
        )
    )

    return this
        .clip(shape)
        .background(fillBrush)
        .border(borderWidth, rimBrush, shape)
}

@Composable
fun Modifier.liquidGlassPill(selected: Boolean = false): Modifier {
    return if (selected) {
        this
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFFF5F7FA), Color(0xFFE3E8F2))
                )
            )
            .border(1.dp, Color.White.copy(alpha = 0.9f), CircleShape)
    } else {
        this.liquidGlassSurface(shape = CircleShape, elevated = false)
    }
}

/**
 * TV 遥控器焦点选中框（PrismCine 棱镜冰蓝光环）：
 * - 放在背景（liquidGlassPill / background）之前调用，确保整个控件和背景一起平滑放大，
 *   且高光选中框永远画在内容最上层，不会被海报图或浅色按钮背景盖住。
 * - 使用 clickable 自带的 interactionSource 监听焦点，避免叠加 .focusable() 造成双重焦点。
 */
@Composable
fun Modifier.tvFocusClickable(
    shape: Shape = CircleShape,
    enabled: Boolean = true,
    focusScale: Float = 1.06f,
    borderWidth: Dp = 2.5.dp,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isFocused) focusScale else 1f,
        animationSpec = tween(durationMillis = 120),
        label = "tvFocusScale"
    )

    LaunchedEffect(isFocused) {
        if (isFocused) onFocused?.invoke()
    }

    val focusBrush = remember {
        Brush.linearGradient(
            colors = listOf(
                Color(0xFF7DD3FC), // 棱镜冰蓝
                Color(0xFFFFFFFF), // 镜面纯白高光
                Color(0xFF38BDF8)  // 电光天蓝
            )
        )
    }

    return this
        .zIndex(if (isFocused) 2f else 0f)
        .scale(scale)
        .drawWithContent {
            drawContent()
            if (isFocused) {
                val outline = shape.createOutline(size, layoutDirection, this)
                val strokePx = borderWidth.toPx()
                // 外层柔和冰蓝光晕
                drawOutline(
                    outline = outline,
                    color = Color(0xFF38BDF8).copy(alpha = 0.42f),
                    style = Stroke(width = strokePx * 2.2f)
                )
                // 主选中框：棱镜冰蓝到纯白渐变
                drawOutline(
                    outline = outline,
                    brush = focusBrush,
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
