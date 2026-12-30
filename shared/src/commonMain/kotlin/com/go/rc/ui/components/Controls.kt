package com.go.rc.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import org.jetbrains.compose.resources.DrawableResource

// 触摸目标：这里的按钮视觉高度多在 34–50dp，clickable 会按系统的最小触摸尺寸（48dp）向外扩大可点区域（docs/05 §4）。

/** 按钮的几种外观（docs/01 §9.6）。一屏里渐变的主按钮只有一个。 */
internal enum class ButtonTone {
    /** 主要操作：渐变底白字。 */
    ACCENT,

    /** 次要操作：浅底。 */
    SOFT,

    /** 次要操作，放在已经是浅底的区域里。 */
    SURFACE,

    /** 大渐变上的主要操作：白底蓝字。 */
    ON_GRADIENT,

    /** 大渐变上的次要操作：压暗一块，白字才看得清。 */
    ON_GRADIENT_SOFT,

    /** 断开等结束类操作。 */
    DANGER,

    /** 浮层上的“断开”：实心红底，任何背景上都醒目。 */
    DANGER_SOLID,
}

@Composable
internal fun AppButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: ButtonTone = ButtonTone.ACCENT,
    enabled: Boolean = true,
    height: Dp = 46.dp,
    icon: DrawableResource? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(height * 0.34f)
    val background: Brush =
        when (tone) {
            ButtonTone.ACCENT -> AccentGradient
            ButtonTone.SOFT -> SolidColor(scheme.surfaceVariant)
            ButtonTone.SURFACE -> SolidColor(scheme.surface)
            ButtonTone.ON_GRADIENT -> SolidColor(Color.White)
            ButtonTone.ON_GRADIENT_SOFT -> SolidColor(OnGradientSoft)
            ButtonTone.DANGER -> SolidColor(scheme.errorContainer)
            ButtonTone.DANGER_SOLID -> SolidColor(GoRcColors.Danger)
        }
    val content =
        when (tone) {
            ButtonTone.ACCENT, ButtonTone.ON_GRADIENT_SOFT, ButtonTone.DANGER_SOLID -> Color.White
            ButtonTone.SOFT, ButtonTone.SURFACE -> scheme.onSurface
            ButtonTone.ON_GRADIENT -> GoRcColors.DawnBlue
            ButtonTone.DANGER -> scheme.onErrorContainer
        }
    Row(
        modifier =
            modifier
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .clip(shape)
                .background(background)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .defaultMinSize(minHeight = height)
                .padding(horizontal = height * 0.38f),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) LineIcon(icon, contentDescription = null, size = 17.dp, tint = content)
        Text(
            text,
            color = content,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 只有图标的按钮；[contentDescription] 必填，读屏软件靠它知道这是什么。 */
@Composable
internal fun IconAction(
    icon: DrawableResource,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    selected: Boolean = false,
    enabled: Boolean = true,
) {
    Box(
        modifier =
            modifier
                .size(size)
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .clip(RoundedCornerShape(size * 0.3f))
                .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        LineIcon(
            icon,
            contentDescription,
            size = size * 0.52f,
            tint = if (selected) MaterialTheme.colorScheme.primary else tint,
        )
    }
}

/** 纯文字的按钮（“粘贴”“移除”等）。 */
@Composable
internal fun TextAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Text(
        text,
        color = color,
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        modifier =
            modifier
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .clip(RoundedCornerShape(11.dp))
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 9.dp),
    )
}

/** 分段选择器：几个选项里总有一个选中。 */
@Composable
internal fun Segmented(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(3.dp)
                .selectableGroup(),
    ) {
        options.forEachIndexed { index, option ->
            val chosen = index == selected
            Box(
                modifier =
                    Modifier
                        .clip(CircleShape)
                        .background(if (chosen) GoRcTheme.palette.selected else Color.Transparent)
                        .selectable(selected = chosen, role = Role.RadioButton, onClick = { onSelect(index) })
                        .defaultMinSize(minWidth = 36.dp, minHeight = 30.dp)
                        .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (chosen) FontWeight.Medium else FontWeight.Normal,
                    color = if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 一组里可以换行的单选项（帧率）；选中项用渐变。 */
@Composable
internal fun ChoicePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(CircleShape)
                .then(
                    if (selected) Modifier.background(AccentGradient) else Modifier.background(MaterialTheme.colorScheme.surfaceVariant),
                ).selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
                .defaultMinSize(minWidth = 48.dp, minHeight = 34.dp)
                .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
internal fun GradientSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    enabled: Boolean = true,
) {
    val knob by animateDpAsState(if (checked) 21.dp else 3.dp)
    Box(
        modifier =
            Modifier
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .size(44.dp, 26.dp)
                .clip(CircleShape)
                .then(
                    if (checked) {
                        Modifier.background(AccentGradient)
                    } else {
                        Modifier.background(MaterialTheme.colorScheme.outline.copy(alpha = 0.6f))
                    },
                ).toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
                .semantics { contentDescription = label },
    ) {
        Box(
            Modifier
                .offset(x = knob, y = 3.dp)
                .size(20.dp)
                .shadow(1.dp, CircleShape)
                .background(Color.White, CircleShape),
        )
    }
}

/** 圆角白卡片。浅色下有一层很淡的投影，深色靠底色区分层次。 */
@Composable
internal fun Modifier.card(shape: Shape): Modifier {
    val lifted =
        if (GoRcTheme.palette.dark) {
            this
        } else {
            shadow(elevation = 6.dp, shape = shape, ambientColor = CardShadow, spotColor = CardShadow)
        }
    return lifted.background(MaterialTheme.colorScheme.surface, shape)
}

/** 单行输入框：标签在上、说明在下，框本身只是一块浅底（设置页、密码框）。 */
@Composable
internal fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    hint: String? = null,
    enabled: Boolean = true,
    border: Brush? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    fieldModifier: Modifier = Modifier,
) {
    Column(modifier = modifier.alpha(if (enabled) 1f else DISABLED_ALPHA), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        PlainField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            enabled = enabled,
            border = border,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            modifier = fieldModifier.fillMaxWidth(),
        )
        if (hint != null) HintText(hint)
    }
}

/** 输入框本体；[label] 只给读屏软件。[border] 不为 null 时描一圈渐变，表示这是页面上的主要输入。 */
@Composable
internal fun PlainField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    enabled: Boolean = true,
    height: Dp = 46.dp,
    border: Brush? = null,
    background: Color = if (border != null) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceVariant,
    textStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    placeholderStyle: TextStyle = textStyle,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val shape = RoundedCornerShape(height * 0.31f)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = textStyle.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        modifier = modifier.semantics { contentDescription = label },
        decorationBox = { field ->
            Row(
                modifier =
                    Modifier
                        .clip(shape)
                        .background(background)
                        .then(if (border != null) Modifier.border(2.dp, border, shape) else Modifier)
                        .defaultMinSize(minHeight = height)
                        .padding(contentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                leading?.invoke()
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(
                            placeholder,
                            style = placeholderStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    field()
                }
                trailing?.invoke()
            }
        },
    )
}

@Composable
internal fun HintText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    textAlign: TextAlign? = null,
) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = color, textAlign = textAlign)
}

/** 设备码、地址、延迟这类数字。只用于没有中文的文字（[GoRcTheme.numbers]）。 */
@Composable
internal fun NumberText(
    text: String,
    modifier: Modifier = Modifier,
    size: Int = 14,
    weight: FontWeight = FontWeight.Normal,
    color: Color = MaterialTheme.colorScheme.onSurface,
    maxLines: Int = 1,
) {
    Text(
        text,
        modifier = modifier,
        color = color,
        fontFamily = GoRcTheme.numbers,
        fontSize = size.sp,
        lineHeight = (size * 1.3f).sp,
        fontWeight = weight,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 小标签（“免密”“仅查看”）。 */
@Composable
internal fun Tag(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

internal const val DISABLED_ALPHA = 0.45f

/** 大渐变上压暗的一块：粉、橙的亮处也能让白字保持 4.5:1。 */
internal val OnGradientSoft = Color(0x70061246)

private val CardShadow = Color(0x66162250)
