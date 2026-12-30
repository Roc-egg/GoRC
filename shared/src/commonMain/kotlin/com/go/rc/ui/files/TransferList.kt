package com.go.rc.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.go.rc.core.protocol.file.FileProblem
import com.go.rc.core.session.link.FileTransfer
import com.go.rc.core.session.link.FileTransferState
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcTheme
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.files_all_done
import gorc.shared.generated.resources.files_clear
import gorc.shared.generated.resources.files_done_failed
import gorc.shared.generated.resources.files_failed
import gorc.shared.generated.resources.files_interrupted
import gorc.shared.generated.resources.files_left_hours
import gorc.shared.generated.resources.files_left_minutes
import gorc.shared.generated.resources.files_left_seconds
import gorc.shared.generated.resources.files_name_count
import gorc.shared.generated.resources.files_pause
import gorc.shared.generated.resources.files_pause_all
import gorc.shared.generated.resources.files_paused
import gorc.shared.generated.resources.files_preparing
import gorc.shared.generated.resources.files_problem_canceled
import gorc.shared.generated.resources.files_progress
import gorc.shared.generated.resources.files_received
import gorc.shared.generated.resources.files_remove
import gorc.shared.generated.resources.files_resume
import gorc.shared.generated.resources.files_resume_all
import gorc.shared.generated.resources.files_retry
import gorc.shared.generated.resources.files_reveal
import gorc.shared.generated.resources.files_running
import gorc.shared.generated.resources.files_running_waiting
import gorc.shared.generated.resources.files_sent
import gorc.shared.generated.resources.files_speed
import gorc.shared.generated.resources.files_stop
import gorc.shared.generated.resources.files_to_here
import gorc.shared.generated.resources.files_to_peer
import gorc.shared.generated.resources.files_transfers
import gorc.shared.generated.resources.files_waiting
import gorc.shared.generated.resources.ic_arrow_left
import gorc.shared.generated.resources.ic_arrow_right
import gorc.shared.generated.resources.ic_close
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_pause
import gorc.shared.generated.resources.ic_play
import gorc.shared.generated.resources.ic_refresh
import org.jetbrains.compose.resources.stringResource

/** 传输列表：没有传完的在前、按先后，已经结束的在后、从新到旧。[idle] 为还没有传过时的说明。 */
@Composable
internal fun ColumnScope.TransferList(
    state: FilesState,
    rows: List<FileTransfer>,
    idle: String,
    listModifier: Modifier,
) {
    val running = rows.filterNot { it.finished }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 11.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(Res.string.files_transfers), style = MaterialTheme.typography.titleSmall)
        HintText(if (rows.isEmpty()) idle else transfersSummary(rows), Modifier.weight(1f))
        if (running.isNotEmpty()) {
            val paused = running.all { it.state == FileTransferState.PAUSED }
            AppButton(
                stringResource(if (paused) Res.string.files_resume_all else Res.string.files_pause_all),
                { running.forEach { if (paused) state.transfers.resume(it.id) else state.transfers.pause(it.id) } },
                tone = ButtonTone.SOFT,
                height = 32.dp,
            )
        }
        if (rows.size > running.size) {
            AppButton(stringResource(Res.string.files_clear), state.transfers::clearFinished, tone = ButtonTone.SOFT, height = 32.dp)
        }
    }
    if (rows.isEmpty()) return
    LazyColumn(modifier = listModifier) {
        items(running + rows.filter { it.finished }.asReversed(), key = { it.id }) { TransferRow(state, it) }
    }
}

@Composable
internal fun transfersSummary(rows: List<FileTransfer>): String {
    val running = rows.filterNot { it.finished }
    val failed = rows.count { it.state == FileTransferState.STOPPED && it.reason != FileProblem.CANCELED }
    val waiting = running.count { it.state == FileTransferState.WAITING }
    val active = running.size - waiting
    return when {
        running.isEmpty() && failed > 0 -> stringResource(Res.string.files_done_failed, "$failed")
        running.isEmpty() -> stringResource(Res.string.files_all_done)
        running.all { it.state == FileTransferState.PAUSED } -> stringResource(Res.string.files_paused)
        waiting == 0 || active == 0 -> stringResource(Res.string.files_running, "${running.size}")
        else -> stringResource(Res.string.files_running_waiting, "$active", "$waiting")
    }
}

@Composable
private fun TransferRow(
    state: FilesState,
    transfer: FileTransfer,
) {
    val scheme = MaterialTheme.colorScheme
    HorizontalDivider(color = scheme.outlineVariant)
    BoxWithConstraints {
        val wide = maxWidth >= 560.dp
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 9.dp, bottom = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val color = if (transfer.incoming) GoRcTheme.palette.lan else scheme.primary
            Box(
                modifier = Modifier.size(30.dp).background(color.copy(alpha = 0.13f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                val arrow = if (transfer.incoming) Res.drawable.ic_arrow_left else Res.drawable.ic_arrow_right
                LineIcon(arrow, contentDescription = null, size = 17.dp, tint = color)
            }
            if (wide) {
                TransferNames(state, transfer, Modifier.weight(1.2f))
                TransferProgress(transfer, Modifier.weight(1f))
            } else {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TransferNames(state, transfer, Modifier.fillMaxWidth())
                    TransferProgress(transfer, Modifier.fillMaxWidth())
                }
            }
            TransferActions(state, transfer)
        }
    }
}

@Composable
private fun TransferNames(
    state: FilesState,
    transfer: FileTransfer,
    modifier: Modifier,
) {
    Column(modifier = modifier) {
        FileNameText(transferName(transfer), MaterialTheme.typography.labelLarge)
        val target = if (transfer.incoming) Res.string.files_to_here else Res.string.files_to_peer
        val folder = transfer.into.orEmpty()
        val place = (if (transfer.incoming) state.local else state.remote).placeLabel(folder)
        Text(
            stringResource(target, place ?: visibleName(folder)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.StartEllipsis,
        )
    }
}

/** “素材 等 3 项”；只有一项时就是它的名字。 */
@Composable
internal fun transferName(transfer: FileTransfer): String {
    val name = visibleName(transfer.name)
    return if (transfer.itemCount > 1) stringResource(Res.string.files_name_count, name, "${transfer.itemCount}") else name
}

@Composable
private fun TransferProgress(
    transfer: FileTransfer,
    modifier: Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        val started = transfer.totalBytes > 0 && (transfer.state == FileTransferState.ACTIVE || transfer.doneBytes > 0)
        if (started && !transfer.finished) ProgressBar(transfer.doneBytes / transfer.totalBytes.toFloat())
        Text(
            transferStatus(transfer),
            style = MaterialTheme.typography.bodySmall,
            color =
                when (transfer.state) {
                    FileTransferState.DONE -> GoRcTheme.palette.lan
                    FileTransferState.STOPPED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ProgressBar(
    fraction: Float,
    track: Color = MaterialTheme.colorScheme.surfaceVariant,
) {
    Box(Modifier.fillMaxWidth().height(6.dp).background(track, CircleShape)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.01f, 1f)).fillMaxHeight().background(AccentGradient, CircleShape))
    }
}

/** 进度、速度与还剩多久；没在传时说明原因。 */
@Composable
internal fun transferStatus(transfer: FileTransfer): String {
    val progress = stringResource(Res.string.files_progress, formatBytes(transfer.doneBytes), formatBytes(transfer.totalBytes))
    val reason = transfer.reason
    return when (transfer.state) {
        FileTransferState.WAITING -> {
            stringResource(if (transfer.fileCount == 0) Res.string.files_preparing else Res.string.files_waiting)
        }

        FileTransferState.ACTIVE -> {
            val speed = transfer.bytesPerSecond
            listOfNotNull(
                progress,
                if (speed > 0) stringResource(Res.string.files_speed, formatBytes(speed)) else null,
                if (speed > 0) timeLeft((transfer.totalBytes - transfer.doneBytes) / speed) else null,
            ).joinToString(" · ")
        }

        FileTransferState.PAUSED -> {
            stringResource(Res.string.files_paused) + if (transfer.doneBytes > 0) " · $progress" else ""
        }

        FileTransferState.INTERRUPTED -> {
            stringResource(Res.string.files_interrupted)
        }

        FileTransferState.DONE -> {
            stringResource(if (transfer.incoming) Res.string.files_received else Res.string.files_sent, formatBytes(transfer.totalBytes))
        }

        FileTransferState.STOPPED -> {
            when (reason) {
                null, FileProblem.CANCELED -> stringResource(Res.string.files_problem_canceled)
                else -> stringResource(Res.string.files_failed, stringResource(reason.label))
            }
        }
    }
}

@Composable
private fun timeLeft(seconds: Long): String =
    when {
        seconds < 100 -> stringResource(Res.string.files_left_seconds, "${seconds.coerceAtLeast(1)}")
        seconds < 100 * 60 -> stringResource(Res.string.files_left_minutes, "${(seconds + 30) / 60}")
        else -> stringResource(Res.string.files_left_hours, "${(seconds + 1800) / 3600}")
    }

@Composable
private fun TransferActions(
    state: FilesState,
    transfer: FileTransfer,
) {
    val transfers = state.transfers
    Row {
        if (transfer.finished) {
            val location = transfer.location
            val reveal = state.host.reveal
            if (location != null && reveal != null) {
                IconAction(Res.drawable.ic_folder, stringResource(Res.string.files_reveal), { reveal(location) }, size = 32.dp)
            }
            if (transfer.state == FileTransferState.STOPPED) {
                IconAction(Res.drawable.ic_refresh, stringResource(Res.string.files_retry), { transfers.retry(transfer.id) }, size = 32.dp)
            }
            IconAction(Res.drawable.ic_close, stringResource(Res.string.files_remove), { transfers.remove(transfer.id) }, size = 32.dp)
        } else {
            val paused = transfer.state == FileTransferState.PAUSED
            IconAction(
                if (paused) Res.drawable.ic_play else Res.drawable.ic_pause,
                stringResource(if (paused) Res.string.files_resume else Res.string.files_pause),
                { if (paused) transfers.resume(transfer.id) else transfers.pause(transfer.id) },
                size = 32.dp,
            )
            IconAction(Res.drawable.ic_close, stringResource(Res.string.files_stop), { transfers.cancel(transfer.id) }, size = 32.dp)
        }
    }
}
