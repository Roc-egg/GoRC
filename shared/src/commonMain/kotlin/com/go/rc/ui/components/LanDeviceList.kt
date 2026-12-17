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
import androidx.compose.ui.unit.dp
import com.go.rc.core.model.ConnectionPath
import com.go.rc.core.signal.LanDevice
import com.go.rc.ui.theme.GoRcColors
import org.jetbrains.compose.resources.stringResource

/**
 * 局域网里发现的设备（docs/01 §8.3）：名称、平台、设备码（对方有时）与地址。名称与设备码是对方自报，
 * 连接时仍要输入临时密码，握手才证明对方身份（docs/03 §10）。[onSelect] 为 null 时条目不可点击。
 */
@Composable
fun LanDeviceList(
    devices: List<LanDevice>,
    modifier: Modifier = Modifier,
    onSelect: ((LanDevice) -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        devices.forEach { device ->
            val rowModifier = if (onSelect != null) Modifier.clickable { onSelect(device) } else Modifier
            Row(
                modifier = rowModifier.fillMaxWidth().padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(device.name.ifBlank { device.address.toString() }, style = MaterialTheme.typography.bodyLarge)
                    val platform = device.platform?.let { stringResource(it.label) }
                    Text(
                        listOfNotNull(platform, device.deviceId?.formatted(), device.address.toString()).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    stringResource(ConnectionPath.LAN_DIRECT.label),
                    style = MaterialTheme.typography.labelMedium,
                    color = GoRcColors.PathLan,
                )
            }
        }
    }
}
