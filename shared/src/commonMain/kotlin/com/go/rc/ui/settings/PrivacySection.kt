package com.go.rc.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.PrivacyBackground
import com.go.rc.controlled.ImageChoice
import com.go.rc.controlled.PrivacyHost
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.PlainField
import com.go.rc.ui.components.Segmented
import com.go.rc.ui.components.TextAction
import com.go.rc.ui.controlled.PrivacyCoverContent
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.privacy_default_text
import gorc.shared.generated.resources.settings_lock_after_control
import gorc.shared.generated.resources.settings_lock_after_control_hint
import gorc.shared.generated.resources.settings_privacy
import gorc.shared.generated.resources.settings_privacy_background
import gorc.shared.generated.resources.settings_privacy_black
import gorc.shared.generated.resources.settings_privacy_blocked
import gorc.shared.generated.resources.settings_privacy_change_image
import gorc.shared.generated.resources.settings_privacy_dawn
import gorc.shared.generated.resources.settings_privacy_hint
import gorc.shared.generated.resources.settings_privacy_image
import gorc.shared.generated.resources.settings_privacy_image_unreadable
import gorc.shared.generated.resources.settings_privacy_text
import gorc.shared.generated.resources.settings_privacy_text_placeholder
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * 隐私屏（docs/01 §8.4、§8.5），“安全”分组的一部分。[enabled] 为 false 表示正在被控：对方的键鼠也点得到
 * 这里，这时改了就等于由对方决定本机屏幕上显示什么。
 */
@Composable
internal fun PrivacyOptions(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    host: PrivacyHost,
    enabled: Boolean,
) {
    SwitchRow(
        title = stringResource(Res.string.settings_privacy),
        hint = stringResource(if (enabled) Res.string.settings_privacy_hint else Res.string.settings_privacy_blocked),
        checked = settings.privacyScreen,
        enabled = enabled,
        onCheckedChange = { onChange(settings.copy(privacyScreen = it)) },
    )
    if (settings.privacyScreen) PrivacyContentOptions(settings, onChange, host, enabled)
}

/** 断开后锁定电脑（docs/01 §8.4）；没有隐私屏的 Linux 也有。 */
@Composable
internal fun LockOption(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    enabled: Boolean,
) {
    SwitchRow(
        title = stringResource(Res.string.settings_lock_after_control),
        hint = stringResource(Res.string.settings_lock_after_control_hint),
        checked = settings.lockAfterControl,
        enabled = enabled,
        onCheckedChange = { onChange(settings.copy(lockAfterControl = it)) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrivacyContentOptions(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    host: PrivacyHost,
    enabled: Boolean,
) {
    val scope = rememberCoroutineScope()
    val image by host.image.collectAsState()
    var unreadable by remember { mutableStateOf(false) }
    val text = settings.privacyText ?: stringResource(Res.string.privacy_default_text)
    // 选了图片才算换成图片背景：取消选择时保持原来的背景。
    val pickImage: () -> Unit = {
        scope.launch {
            when (host.chooseImage()) {
                ImageChoice.CHOSEN -> {
                    unreadable = false
                    onChange(settings.copy(privacyBackground = PrivacyBackground.IMAGE))
                }

                ImageChoice.UNREADABLE -> {
                    unreadable = true
                }

                ImageChoice.CANCELLED -> {}
            }
        }
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        PrivacyCoverContent(
            settings.privacyBackground,
            image,
            text,
            modifier =
                Modifier
                    .widthIn(max = 260.dp)
                    .fillMaxWidth()
                    .aspectRatio(1.6f)
                    .clip(RoundedCornerShape(14.dp)),
        )
        Column(modifier = Modifier.weight(1f).widthIn(min = 280.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OptionRow(stringResource(Res.string.settings_privacy_background)) {
                val names =
                    listOf(
                        stringResource(Res.string.settings_privacy_dawn),
                        stringResource(Res.string.settings_privacy_black),
                        stringResource(Res.string.settings_privacy_image),
                    )
                Segmented(names, settings.privacyBackground.ordinal, { index ->
                    val next = PrivacyBackground.entries[index]
                    when {
                        !enabled -> {}

                        next == PrivacyBackground.IMAGE && image == null -> {
                            pickImage()
                        }

                        else -> {
                            onChange(settings.copy(privacyBackground = next))
                        }
                    }
                })
            }
            if (settings.privacyBackground == PrivacyBackground.IMAGE) {
                TextAction(stringResource(Res.string.settings_privacy_change_image), pickImage, enabled = enabled)
            }
            if (unreadable) {
                HintText(stringResource(Res.string.settings_privacy_image_unreadable), color = MaterialTheme.colorScheme.error)
            }
            PlainField(
                value = text,
                onValueChange = { onChange(settings.copy(privacyText = it.limitTo(MAX_PRIVACY_TEXT))) },
                label = stringResource(Res.string.settings_privacy_text),
                placeholder = stringResource(Res.string.settings_privacy_text_placeholder),
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 最多 [limit] 个字符，不把一个表情（代理对）截成两半。 */
internal fun String.limitTo(limit: Int): String =
    when {
        length <= limit -> this
        this[limit - 1].isHighSurrogate() -> take(limit - 1)
        else -> take(limit)
    }

private const val MAX_PRIVACY_TEXT = 60
