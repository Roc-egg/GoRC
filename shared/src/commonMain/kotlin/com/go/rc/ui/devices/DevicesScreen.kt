package com.go.rc.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.go.rc.core.signal.LanDevice
import com.go.rc.data.RecentConnection
import com.go.rc.ui.components.LanDeviceList
import com.go.rc.ui.components.RecentConnectionList
import com.go.rc.ui.components.SectionCard
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.devices_lan_empty
import gorc.shared.generated.resources.devices_lan_title
import gorc.shared.generated.resources.home_recent_title
import org.jetbrains.compose.resources.stringResource

/**
 * 设备页（docs/01-product-design.md §8.3）：局域网发现的设备与最近连接。选中局域网设备后由 [onSelectLanDevice]
 * 回首页填好地址（docs/01 §7.5）；不支持局域网发现的平台列表一直为空。
 */
@Composable
fun DevicesScreen(
    lanDevices: List<LanDevice>,
    recentConnections: List<RecentConnection>,
    onSelectLanDevice: (LanDevice) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionCard(title = stringResource(Res.string.devices_lan_title)) {
            if (lanDevices.isEmpty()) {
                EmptyHint(stringResource(Res.string.devices_lan_empty))
            } else {
                LanDeviceList(lanDevices, onSelect = onSelectLanDevice)
            }
        }
        SectionCard(title = stringResource(Res.string.home_recent_title)) {
            RecentConnectionList(recentConnections)
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
