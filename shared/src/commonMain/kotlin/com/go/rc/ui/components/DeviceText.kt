package com.go.rc.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.ConnectionPath
import com.go.rc.ui.devices.DeviceEntry
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.device_controller_only
import gorc.shared.generated.resources.device_nearby_view_only
import gorc.shared.generated.resources.device_never_connected
import gorc.shared.generated.resources.device_passwordless
import gorc.shared.generated.resources.devices_lan_empty
import gorc.shared.generated.resources.devices_lan_none
import gorc.shared.generated.resources.devices_none
import gorc.shared.generated.resources.trusted_nearby
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** 设备名（可免密的带标签）与下面一行说明：平台，加上在不在局域网里或上次连接的时间。 */
@Composable
internal fun DeviceText(
    entry: DeviceEntry,
    modifier: Modifier = Modifier,
    detail: String = listOfNotNull(entry.platform?.let { stringResource(it.label) }, entry.presence()).joinToString(" · "),
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (entry.passwordless) Tag(stringResource(Res.string.device_passwordless))
        }
        Text(
            detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** “在局域网内”，或上次连接的时间；都没有时说明还没连过。只共享画面的写明只能看；还没打开共享的说明怎么才能看。 */
@Composable
internal fun DeviceEntry.presence(): String =
    when {
        !controllable -> stringResource(Res.string.device_controller_only)
        nearby && viewOnly -> stringResource(Res.string.device_nearby_view_only)
        nearby -> stringResource(Res.string.trusted_nearby)
        else -> lastConnectedAtMillis?.let { formatShortTime(it) } ?: stringResource(Res.string.device_never_connected)
    }

/** 链路符号与名称。 */
@Composable
internal fun PathLabel(
    path: ConnectionPath,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        PathMark(path)
        Text(
            stringResource(path.label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * 还没有设备时的说明。刚打开时在查找；过一会儿仍没有就说明哪些设备会出现——只有能被控的平台才在局域网里发布自己，
 * 一直显示“正在查找”会让人以为 iPhone、鸿蒙手机也该出现（docs/01 §8.3）。[discoversLan] 为 false 的平台（浏览器）没有局域网发现。
 */
@Composable
internal fun NoDevicesText(
    discoversLan: Boolean,
    modifier: Modifier = Modifier,
) {
    var waited by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(SEARCH_HINT_MILLIS)
        waited = true
    }
    val text =
        when {
            !discoversLan -> Res.string.devices_none
            waited -> Res.string.devices_lan_none
            else -> Res.string.devices_lan_empty
        }
    HintText(stringResource(text), modifier)
}

/** 开着的设备通常一两秒内就会应答（docs/02 §5.4）。 */
private const val SEARCH_HINT_MILLIS = 8_000L
