package com.go.rc.ui.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import com.go.rc.PictureOverlay
import com.go.rc.core.session.link.ClipboardCard
import com.go.rc.core.session.link.ClipboardStage
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.files.FileNameText
import com.go.rc.ui.files.ProgressBar
import com.go.rc.ui.files.formatBytes
import com.go.rc.ui.files.label
import com.go.rc.ui.files.visibleName
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcColors
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.clipboard_count
import gorc.shared.generated.resources.clipboard_fetch
import gorc.shared.generated.resources.clipboard_fetch_failed
import gorc.shared.generated.resources.clipboard_fetched
import gorc.shared.generated.resources.clipboard_fetched_hint
import gorc.shared.generated.resources.clipboard_fetching
import gorc.shared.generated.resources.clipboard_offered
import gorc.shared.generated.resources.clipboard_offered_many
import gorc.shared.generated.resources.clipboard_pasted
import gorc.shared.generated.resources.clipboard_placed
import gorc.shared.generated.resources.clipboard_placed_hint
import gorc.shared.generated.resources.clipboard_send_failed
import gorc.shared.generated.resources.clipboard_sending
import gorc.shared.generated.resources.files_cancel
import gorc.shared.generated.resources.files_problem_canceled
import gorc.shared.generated.resources.ic_check
import gorc.shared.generated.resources.ic_file
import gorc.shared.generated.resources.ic_warning
import org.jetbrains.compose.resources.stringResource

/** 画面右下角的小卡片：复制粘贴文件进行到哪一步（docs/01 §8.2、ADR-044）。压在画面上，固定用深底。 */
@Composable
internal fun ClipboardCardView(
    card: ClipboardCard,
    onFetch: () -> Unit,
    onCancel: () -> Unit,
) {
    // 压在画面上，不随深浅色变化。
    GoRcTheme(darkTheme = true) { CardContent(card, onFetch, onCancel) }
}

@Composable
private fun CardContent(
    card: ClipboardCard,
    onFetch: () -> Unit,
    onCancel: () -> Unit,
) {
    val running = card.stage == ClipboardStage.SENDING || card.stage == ClipboardStage.FETCHING
    Column(
        modifier =
            Modifier
                .width(CARD_WIDTH.dp)
                .background(GoRcColors.Hud, RoundedCornerShape(PictureOverlay.CORNER_RADIUS.dp))
                .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(11.dp), verticalAlignment = Alignment.CenterVertically) {
            StageIcon(card.stage)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title(card), color = GoRcColors.OnHud, style = MaterialTheme.typography.labelLarge)
                Detail(card)
            }
            if (card.stage == ClipboardStage.OFFERED) {
                AppButton(stringResource(Res.string.clipboard_fetch), onFetch, height = BUTTON_HEIGHT.dp)
            } else if (running) {
                AppButton(stringResource(Res.string.files_cancel), onCancel, tone = ButtonTone.SOFT, height = BUTTON_HEIGHT.dp)
            }
        }
        val total = card.totalBytes ?: 0
        if (running) {
            Box(Modifier.fillMaxWidth()) {
                ProgressBar(if (total > 0) card.doneBytes / total.toFloat() else 0f, track = GoRcColors.OnHud.copy(alpha = 0.12f))
            }
        }
    }
}

@Composable
private fun StageIcon(stage: ClipboardStage) {
    val (icon, tint, background) =
        when (stage) {
            ClipboardStage.PASTED, ClipboardStage.PLACED, ClipboardStage.FETCHED -> {
                Triple(Res.drawable.ic_check, GoRcColors.HudGood, SolidColor(GoRcColors.HudGood.copy(alpha = 0.18f)))
            }

            ClipboardStage.FAILED -> {
                Triple(Res.drawable.ic_warning, GoRcColors.HudDanger, SolidColor(GoRcColors.HudDanger.copy(alpha = 0.18f)))
            }

            ClipboardStage.SENDING, ClipboardStage.OFFERED, ClipboardStage.FETCHING -> {
                Triple(Res.drawable.ic_file, Color.White, AccentGradient)
            }
        }
    Box(Modifier.size(36.dp).background(background, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        LineIcon(icon, contentDescription = null, size = 19.dp, tint = tint)
    }
}

@Composable
private fun title(card: ClipboardCard): String =
    when (card.stage) {
        ClipboardStage.SENDING -> {
            stringResource(Res.string.clipboard_sending)
        }

        ClipboardStage.PASTED -> {
            stringResource(Res.string.clipboard_pasted)
        }

        ClipboardStage.PLACED -> {
            stringResource(Res.string.clipboard_placed)
        }

        ClipboardStage.OFFERED -> {
            if (card.items > 1) {
                stringResource(Res.string.clipboard_offered_many, "${card.items}")
            } else {
                stringResource(Res.string.clipboard_offered)
            }
        }

        ClipboardStage.FETCHING -> {
            stringResource(Res.string.clipboard_fetching)
        }

        ClipboardStage.FETCHED -> {
            stringResource(Res.string.clipboard_fetched)
        }

        ClipboardStage.FAILED -> {
            stringResource(if (card.incoming) Res.string.clipboard_fetch_failed else Res.string.clipboard_send_failed)
        }
    }

@Composable
private fun Detail(card: ClipboardCard) {
    val style = MaterialTheme.typography.bodySmall
    val size = card.totalBytes?.let { formatBytes(it) }
    val text =
        when (card.stage) {
            ClipboardStage.PLACED -> {
                stringResource(Res.string.clipboard_placed_hint)
            }

            ClipboardStage.FETCHED -> {
                stringResource(Res.string.clipboard_fetched_hint)
            }

            ClipboardStage.FAILED -> {
                stringResource(card.reason?.label ?: Res.string.files_problem_canceled)
            }

            else -> {
                if (card.items == 1) {
                    // 名字太长时截中间，扩展名与大小总看得见。
                    Row {
                        FileNameText(visibleName(card.name), style, GoRcColors.OnHudMuted, Modifier.weight(1f, fill = false))
                        size?.let { Text(" · $it", color = GoRcColors.OnHudMuted, style = style, maxLines = 1) }
                    }
                    return
                }
                val count = stringResource(Res.string.clipboard_count, "${card.items}").takeIf { card.stage != ClipboardStage.OFFERED }
                listOfNotNull(count, size).joinToString(" · ").ifEmpty { return }
            }
        }
    val color = if (card.stage == ClipboardStage.FAILED) GoRcColors.HudDanger else GoRcColors.OnHudMuted
    Text(text, color = color, style = style)
}

private const val CARD_WIDTH = 320
private const val BUTTON_HEIGHT = 32
