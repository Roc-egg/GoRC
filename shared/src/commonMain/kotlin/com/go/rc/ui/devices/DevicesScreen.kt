package com.go.rc.ui.devices

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.go.rc.ConnectPurpose
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.DeviceText
import com.go.rc.ui.components.DeviceTile
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.IconAction
import com.go.rc.ui.components.LineIcon
import com.go.rc.ui.components.NoDevicesText
import com.go.rc.ui.components.NumberText
import com.go.rc.ui.components.PathLabel
import com.go.rc.ui.components.PlainField
import com.go.rc.ui.components.Segmented
import com.go.rc.ui.components.card
import com.go.rc.ui.components.label
import com.go.rc.ui.components.presence
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.device_not_controllable
import gorc.shared.generated.resources.device_passwordless
import gorc.shared.generated.resources.devices_controller_only_hint
import gorc.shared.generated.resources.devices_filter_all
import gorc.shared.generated.resources.devices_no_match
import gorc.shared.generated.resources.devices_search
import gorc.shared.generated.resources.home_action_control
import gorc.shared.generated.resources.home_action_files
import gorc.shared.generated.resources.home_action_view
import gorc.shared.generated.resources.ic_folder
import gorc.shared.generated.resources.ic_search
import gorc.shared.generated.resources.ic_trash
import gorc.shared.generated.resources.path_lan
import gorc.shared.generated.resources.trusted_remove
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** 一行里放得下设备码、链路与时间的最小宽度。 */
private val TableWidth = 760.dp

private val DeviceFilter.label: StringResource
    get() =
        when (this) {
            DeviceFilter.ALL -> Res.string.devices_filter_all
            DeviceFilter.NEARBY -> Res.string.path_lan
            DeviceFilter.PASSWORDLESS -> Res.string.device_passwordless
        }

/**
 * 设备页（docs/01-product-design.md §8.3）：信任的设备、局域网里发现的设备与最近连接合成一张表（[mergeDevices]），可以筛选、
 * 按名称或设备码查找。选中一行后可以远程控制、仅查看、传输文件，或移除（取消免密、删掉连接记录；只是在局域网里发现的没有可移除的）。
 * 发起连接后回到首页看进度。[discoversLan] 为 false 的平台（浏览器）没有局域网发现，不提示“正在查找”。
 */
@Composable
internal fun DevicesScreen(
    devices: List<DeviceEntry>,
    discoversLan: Boolean,
    /** 本机能收发文件（浏览器不能）。 */
    canTransfer: Boolean,
    onConnect: (entry: DeviceEntry, purpose: ConnectPurpose) -> Unit,
    onRemove: (DeviceEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    var filter by remember { mutableStateOf(DeviceFilter.ALL) }
    var query by remember { mutableStateOf("") }
    var selectedKey by remember { mutableStateOf<String?>(null) }
    val shown = devices.filter { filter.accepts(it) && it.matches(query) }
    BoxWithConstraints(modifier = modifier.verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        val table = maxWidth >= TableWidth
        Column(
            modifier =
                Modifier
                    .widthIn(max = 1180.dp)
                    .fillMaxWidth()
                    .padding(horizontal = if (table) 24.dp else 14.dp)
                    .padding(top = 6.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val chooser: @Composable () -> Unit = {
                Segmented(
                    DeviceFilter.entries.map { stringResource(it.label) },
                    selected = filter.ordinal,
                    onSelect = { filter = DeviceFilter.entries[it] },
                )
            }
            if (table) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    chooser()
                    Box(modifier = Modifier.weight(1f))
                    SearchField(query, { query = it }, Modifier.width(260.dp))
                }
            } else {
                SearchField(query, { query = it }, Modifier.fillMaxWidth())
                chooser()
            }
            Column(modifier = Modifier.fillMaxWidth().card(RoundedCornerShape(22.dp)).padding(if (table) 8.dp else 0.dp)) {
                val emptyPadding = Modifier.padding(horizontal = 14.dp, vertical = 24.dp)
                when {
                    devices.isEmpty() -> NoDevicesText(discoversLan, emptyPadding)
                    shown.isEmpty() -> HintText(stringResource(Res.string.devices_no_match), emptyPadding)
                }
                shown.forEachIndexed { index, entry ->
                    val selected = entry.controllable && entry.key == selectedKey
                    val toggle = { selectedKey = if (selected) null else entry.key }
                    if (table) {
                        TableRow(entry, selected, toggle, canTransfer, onConnect, onRemove)
                    } else {
                        if (index > 0) {
                            HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        CompactRow(entry, selected, toggle, canTransfer, onConnect, onRemove)
                    }
                }
            }
            if (shown.any { !it.controllable }) {
                HintText(stringResource(Res.string.devices_controller_only_hint), Modifier.padding(horizontal = 14.dp))
            }
        }
    }
}

@Composable
private fun SearchField(
    query: String,
    onChange: (String) -> Unit,
    modifier: Modifier,
) {
    PlainField(
        value = query,
        onValueChange = onChange,
        label = stringResource(Res.string.devices_search),
        placeholder = stringResource(Res.string.devices_search),
        height = 42.dp,
        background = MaterialTheme.colorScheme.surface,
        textStyle = MaterialTheme.typography.bodyMedium,
        modifier = modifier,
        leading = {
            LineIcon(
                Res.drawable.ic_search,
                contentDescription = null,
                size = 18.dp,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

@Composable
private fun TableRow(
    entry: DeviceEntry,
    selected: Boolean,
    onClick: () -> Unit,
    canTransfer: Boolean,
    onConnect: (entry: DeviceEntry, purpose: ConnectPurpose) -> Unit,
    onRemove: (DeviceEntry) -> Unit,
) {
    val shape = RoundedCornerShape(17.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                .clickable(enabled = entry.controllable, onClick = onClick)
                .heightIn(min = 62.dp)
                .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceTile(entry.platform, entry.key, lit = entry.nearby && entry.controllable, size = 40.dp)
        DeviceText(entry, Modifier.weight(1.5f), detail = entry.platform?.let { stringResource(it.label) } ?: "—")
        NumberText(entry.address ?: "—", Modifier.weight(1.1f))
        Box(modifier = Modifier.weight(0.8f)) {
            entry.path?.let { PathLabel(it) }
            if (!entry.controllable) HintText(stringResource(Res.string.device_not_controllable))
        }
        if (selected) {
            EntryActions(entry, canTransfer, onConnect, onRemove, Modifier.weight(1.6f), compact = false)
        } else {
            HintText(entry.presence(), Modifier.weight(1.6f))
        }
    }
}

@Composable
private fun CompactRow(
    entry: DeviceEntry,
    selected: Boolean,
    onClick: () -> Unit,
    canTransfer: Boolean,
    onConnect: (entry: DeviceEntry, purpose: ConnectPurpose) -> Unit,
    onRemove: (DeviceEntry) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .clip(
                    RoundedCornerShape(22.dp),
                ).clickable(enabled = entry.controllable, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            DeviceTile(entry.platform, entry.key, lit = entry.nearby && entry.controllable, size = 40.dp)
            DeviceText(entry, Modifier.weight(1f))
            entry.path?.let { PathLabel(it) }
            if (!entry.controllable) HintText(stringResource(Res.string.device_not_controllable))
        }
        if (selected) EntryActions(entry, canTransfer, onConnect, onRemove, Modifier.fillMaxWidth().padding(top = 10.dp), compact = true)
    }
}

@Composable
private fun EntryActions(
    entry: DeviceEntry,
    canTransfer: Boolean,
    onConnect: (entry: DeviceEntry, purpose: ConnectPurpose) -> Unit,
    onRemove: (DeviceEntry) -> Unit,
    modifier: Modifier,
    compact: Boolean,
) {
    val height = if (compact) 42.dp else 36.dp
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp, if (compact) Alignment.Start else Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 只共享画面的设备（iOS、鸿蒙）没有“远程控制”，把“仅查看”当主按钮。
        if (!entry.viewOnly) {
            AppButton(
                stringResource(Res.string.home_action_control),
                onClick = { onConnect(entry, ConnectPurpose.CONTROL) },
                height = height,
                modifier = if (compact) Modifier.weight(1f) else Modifier,
            )
        }
        AppButton(
            stringResource(Res.string.home_action_view),
            onClick = { onConnect(entry, ConnectPurpose.VIEW) },
            tone =
                when {
                    entry.viewOnly -> ButtonTone.ACCENT
                    compact -> ButtonTone.SOFT
                    else -> ButtonTone.SURFACE
                },
            height = height,
            modifier = if (compact && entry.viewOnly) Modifier.weight(1f) else Modifier,
        )
        if (canTransfer) {
            IconAction(
                Res.drawable.ic_folder,
                stringResource(Res.string.home_action_files),
                { onConnect(entry, ConnectPurpose.FILES) },
                size = height,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (entry.trusted != null || entry.recent != null) {
            IconAction(Res.drawable.ic_trash, stringResource(Res.string.trusted_remove), { onRemove(entry) }, size = height)
        }
    }
}
