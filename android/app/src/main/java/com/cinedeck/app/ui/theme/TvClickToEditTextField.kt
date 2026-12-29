package com.cinedeck.app.ui.theme

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * TV 大屏专用“按确认键才呼出输入法”输入框（公共组件）：
 * - 遥控器方向键路过时只亮焦点框，绝不自动弹出虚拟键盘抢走方向键；
 * - 只有按「确认 / OK」进入编辑态时才真正聚焦 OutlinedTextField 并弹输入法；
 * - 按键盘完成/搜索或返回键自动收起输入法并把焦点还回输入框。
 */
@Composable
fun TvSharedClickToEditTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    placeholderFontSize: TextUnit = 12.5.sp,
    imeAction: ImeAction = ImeAction.Done,
    maskText: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onImeSubmit: (() -> Unit)? = null
) {
    var isEditing by remember { mutableStateOf(false) }
    var restoreBoxFocus by remember { mutableStateOf(false) }
    val boxFocusRequester = remember { FocusRequester() }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val shape = RoundedCornerShape(6.dp)

    if (!isEditing) {
        LaunchedEffect(restoreBoxFocus) {
            if (restoreBoxFocus) {
                delay(30)
                runCatching { boxFocusRequester.requestFocus() }
                restoreBoxFocus = false
            }
        }
        val shownValue = when {
            value.isBlank() -> placeholder
            maskText -> "•".repeat(value.length.coerceAtMost(24))
            else -> value
        }
        Row(
            modifier = modifier
                .height(48.dp)
                .focusRequester(boxFocusRequester)
                .tvFocusClickable(shape = shape, focusScale = 1.0f) { isEditing = true }
                .clip(shape)
                .background(CineDeckColors.DeepNight.copy(alpha = 0.65f))
                .border(1.dp, CineDeckColors.HairlineBorder, shape)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = shownValue,
                color = if (value.isBlank()) CineDeckColors.TextMuted else CineDeckColors.TextPrimary,
                fontSize = if (value.isBlank()) placeholderFontSize else 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "按确认输入",
                color = CineDeckColors.TextMuted.copy(alpha = 0.72f),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    } else {
        var hasEverFocused by remember { mutableStateOf(false) }
        BackHandler(enabled = true) {
            keyboardController?.hide()
            restoreBoxFocus = true
            isEditing = false
        }
        LaunchedEffect(Unit) {
            delay(40)
            runCatching { inputFocusRequester.requestFocus() }
            keyboardController?.show()
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text(placeholder, color = CineDeckColors.TextMuted, fontSize = placeholderFontSize) },
            singleLine = true,
            shape = shape,
            visualTransformation = visualTransformation,
            keyboardOptions = KeyboardOptions(imeAction = imeAction),
            keyboardActions = KeyboardActions(
                onSearch = {
                    keyboardController?.hide()
                    restoreBoxFocus = true
                    isEditing = false
                    onImeSubmit?.invoke()
                },
                onDone = {
                    keyboardController?.hide()
                    restoreBoxFocus = true
                    isEditing = false
                    onImeSubmit?.invoke()
                }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = CineDeckColors.TextPrimary,
                unfocusedTextColor = CineDeckColors.TextPrimary,
                focusedBorderColor = CineDeckColors.AccentAmber,
                unfocusedBorderColor = CineDeckColors.HairlineBorder,
                cursorColor = CineDeckColors.AccentGold
            ),
            modifier = modifier
                .focusRequester(inputFocusRequester)
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        hasEverFocused = true
                    } else if (hasEverFocused) {
                        keyboardController?.hide()
                        isEditing = false
                    }
                }
        )
    }
}
