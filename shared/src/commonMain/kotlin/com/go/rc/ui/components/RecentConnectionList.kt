package com.go.rc.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.ConnectionPath
import com.go.rc.data.RecentConnection
import com.go.rc.ui.theme.GoRcColors
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.devices_recent_empty
import gorc.shared.generated.resources.path_lan
import gorc.shared.generated.resources.path_p2p
import gorc.shared.generated.resources.path_relay
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * 最近连接列表（docs/01 §8.3）：名称（缺省显示设备码）、设备码、上次连接时间与链路。
 * [onSelect] 为 null 时条目不可点击。
 */
@Composable
fun RecentConnectionList(
    connections: List<RecentConnection>,
    modifier: Modifier = Modifier,
    onSelect: ((RecentConnection) -> Unit)? = null,
) {
    if (connections.isEmpty()) {
        Text(
            stringResource(Res.string.devices_recent_empty),
            modifier = modifier,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        connections.forEach { connection ->
            val rowModifier = if (onSelect != null) Modifier.clickable { onSelect(connection) } else Modifier
            Row(
                modifier = rowModifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(connection.name.ifBlank { connection.deviceId.formatted() }, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "${connection.deviceId.formatted()} · ${formatLocalTime(connection.lastConnectedAtMillis)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    stringResource(connection.lastPath.label),
                    style = MaterialTheme.typography.labelMedium,
                    color = connection.lastPath.color,
                )
            }
        }
    }
}

private val ConnectionPath.label: StringResource
    get() =
        when (this) {
            ConnectionPath.LAN_DIRECT -> Res.string.path_lan
            ConnectionPath.P2P -> Res.string.path_p2p
            ConnectionPath.RELAY -> Res.string.path_relay
        }

private val ConnectionPath.color: Color
    get() =
        when (this) {
            ConnectionPath.LAN_DIRECT -> GoRcColors.PathLan
            ConnectionPath.P2P -> GoRcColors.PathP2p
            ConnectionPath.RELAY -> GoRcColors.PathRelay
        }

/** 本地时区的 `yyyy-MM-dd HH:mm`。 */
@OptIn(ExperimentalTime::class)
private fun formatLocalTime(epochMillis: Long): String {
    val time = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(TimeZone.currentSystemDefault())

    fun Int.pad() = toString().padStart(2, '0')
    return "${time.year}-${time.month.ordinal.plus(1).pad()}-${time.day.pad()} ${time.hour.pad()}:${time.minute.pad()}"
}
