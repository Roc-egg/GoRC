package com.go.rc.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.go.rc.AppSettings
import com.go.rc.Autostart
import com.go.rc.BuildInfo
import com.go.rc.EngineStatus
import com.go.rc.RelayAddress
import com.go.rc.SelfTestResult
import com.go.rc.ThemeMode
import com.go.rc.controlled.PrivacyHost
import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.FrameRateLimit
import com.go.rc.core.model.QualityMode
import com.go.rc.data.TrustedController
import com.go.rc.parseRelayAddress
import com.go.rc.ui.components.AppButton
import com.go.rc.ui.components.ButtonTone
import com.go.rc.ui.components.ChoicePill
import com.go.rc.ui.components.GoRcLogo
import com.go.rc.ui.components.GradientSwitch
import com.go.rc.ui.components.HintText
import com.go.rc.ui.components.LabeledField
import com.go.rc.ui.components.SectionCard
import com.go.rc.ui.components.Segmented
import com.go.rc.ui.components.card
import com.go.rc.ui.components.hint
import com.go.rc.ui.components.label
import com.go.rc.ui.theme.AccentGradient
import com.go.rc.ui.theme.GoRcTheme
import com.go.rc.ui.update.UpdateControls
import com.go.rc.ui.update.UpdateOptions
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.app_name
import gorc.shared.generated.resources.settings_about_title
import gorc.shared.generated.resources.settings_autostart
import gorc.shared.generated.resources.settings_autostart_hint
import gorc.shared.generated.resources.settings_engine_unavailable
import gorc.shared.generated.resources.settings_engine_version
import gorc.shared.generated.resources.settings_force_relay
import gorc.shared.generated.resources.settings_force_relay_hint
import gorc.shared.generated.resources.settings_fps_follow
import gorc.shared.generated.resources.settings_general_title
import gorc.shared.generated.resources.settings_keep_running
import gorc.shared.generated.resources.settings_keep_running_hint
import gorc.shared.generated.resources.settings_lan_direct
import gorc.shared.generated.resources.settings_lan_direct_hint
import gorc.shared.generated.resources.settings_lan_direct_hint_controller
import gorc.shared.generated.resources.settings_lan_only
import gorc.shared.generated.resources.settings_lan_only_hint
import gorc.shared.generated.resources.settings_license
import gorc.shared.generated.resources.settings_max_fps
import gorc.shared.generated.resources.settings_network_title
import gorc.shared.generated.resources.settings_quality_title
import gorc.shared.generated.resources.settings_relay_credential
import gorc.shared.generated.resources.settings_relay_server
import gorc.shared.generated.resources.settings_relay_server_hint
import gorc.shared.generated.resources.settings_relay_server_hint_own
import gorc.shared.generated.resources.settings_relay_server_malformed
import gorc.shared.generated.resources.settings_relay_server_unsupported
import gorc.shared.generated.resources.settings_relay_username
import gorc.shared.generated.resources.settings_require_approval
import gorc.shared.generated.resources.settings_require_approval_hint
import gorc.shared.generated.resources.settings_require_approval_hint_screen
import gorc.shared.generated.resources.settings_security_title
import gorc.shared.generated.resources.settings_selftest_action
import gorc.shared.generated.resources.settings_selftest_failed
import gorc.shared.generated.resources.settings_selftest_hint
import gorc.shared.generated.resources.settings_selftest_passed
import gorc.shared.generated.resources.settings_selftest_running
import gorc.shared.generated.resources.settings_signal_server
import gorc.shared.generated.resources.settings_signal_server_hint
import gorc.shared.generated.resources.settings_signal_server_hint_required
import gorc.shared.generated.resources.settings_theme
import gorc.shared.generated.resources.settings_theme_dark
import gorc.shared.generated.resources.settings_theme_light
import gorc.shared.generated.resources.settings_theme_system
import gorc.shared.generated.resources.settings_trusted_title
import gorc.shared.generated.resources.settings_unattended_title
import gorc.shared.generated.resources.settings_version
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * 设置页（docs/01-product-design.md §8.5）：宽屏左侧是分组目录，窄屏从上到下排列。[trustedControllers] 为可以免密连接本机的设备，本机不能被控时为 null，不显示“安全”与“信任的设备”分组。
 * [systemAsksForScreen]：系统每次都会另外弹窗询问是否共享屏幕（Android），在开关下说明，免得以为关掉确认就什么都不用点。
 */
@Composable
internal fun SettingsScreen(
    settings: AppSettings,
    engine: EngineStatus,
    onRunSelfTest: suspend () -> SelfTestResult,
    onChange: (AppSettings) -> Unit,
    trustedControllers: List<TrustedController>?,
    onRevokeController: (TrustedController) -> Unit,
    recentControllers: List<TrustedController>,
    canTrust: Boolean,
    onTrustController: (TrustedController) -> Unit,
    systemAsksForScreen: Boolean,
    /** 隐私屏（ADR-034）；本机不能提供时为 null，不显示。 */
    privacyHost: PrivacyHost?,
    /** 本机能不能锁屏（断开后锁定电脑）。 */
    canLock: Boolean,
    /** 自动解锁（ADR-035）；本机不支持时为 null，不显示。 */
    autoUnlock: AutoUnlockControls?,
    /** 固定密码与防睡眠（ADR-046）；本机不提供时为 null，不显示“无人值守”分组。 */
    unattended: UnattendedControls?,
    /** 检查更新（ADR-037）；没有配置发布地址时为 null，不显示。 */
    updates: UpdateControls?,
    /** 登录后自动启动；本机不支持时为 null，不显示。 */
    autostart: Autostart?,
    canKeepRunning: Boolean,
    platform: DevicePlatform,
    /** 第三方公共服务器（ADR-040）；本机用不了时为 null，不显示。 */
    publicServers: PublicServerControls?,
    modifier: Modifier = Modifier,
) {
    val groups =
        SettingsGroup.entries.filter {
            if (it == SettingsGroup.UNATTENDED) unattended != null else trustedControllers != null || it !in ControlledGroups
        }
    val startsWithSystem = rememberAutostartState(autostart) { onChange(settings.copy(autostartDecided = true)) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    // 各分组在滚动内容里的纵向位置：点左侧目录滚过去，滚动时目录跟着高亮。
    val tops = remember { mutableStateMapOf<SettingsGroup, Int>() }
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= SideListWidth
        Row(
            modifier = Modifier.widthIn(max = 1040.dp).fillMaxSize().padding(horizontal = if (wide) 24.dp else 14.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            if (wide) {
                val current by remember(groups) {
                    derivedStateOf {
                        // 滚到底时最后一组可能到不了顶部，直接算它是当前分组。
                        if (scroll.value > 0 && scroll.value == scroll.maxValue) {
                            groups.last()
                        } else {
                            groups.lastOrNull { (tops[it] ?: 0) <= scroll.value + GROUP_SNAP_PX } ?: groups.first()
                        }
                    }
                }
                GroupList(groups, current) { group -> scope.launch { scroll.animateScrollTo(tops[group] ?: 0) } }
            }
            Column(
                modifier = Modifier.weight(1f).verticalScroll(scroll).padding(top = 6.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                groups.forEach { group ->
                    Box(modifier = Modifier.onPlaced { tops[group] = it.positionInParent().y.roundToInt() }) {
                        when (group) {
                            SettingsGroup.QUALITY -> {
                                QualitySection(settings, onChange, wide)
                            }

                            SettingsGroup.NETWORK -> {
                                NetworkSection(settings, onChange, canBeControlled = trustedControllers != null, platform, publicServers)
                            }

                            SettingsGroup.SECURITY -> {
                                SecuritySection(settings, onChange, systemAsksForScreen, privacyHost, canLock, autoUnlock)
                            }

                            SettingsGroup.UNATTENDED -> {
                                if (unattended != null) {
                                    UnattendedSection(unattended, settings, onChange, startsWithSystem, canKeepRunning)
                                }
                            }

                            SettingsGroup.TRUSTED -> {
                                TrustedSection(
                                    trustedControllers.orEmpty(),
                                    onRevokeController,
                                    recentControllers,
                                    canTrust,
                                    onTrustController,
                                    settings.requireApproval,
                                )
                            }

                            SettingsGroup.GENERAL -> {
                                GeneralSection(settings, onChange, startsWithSystem, canKeepRunning)
                            }

                            SettingsGroup.ABOUT -> {
                                AboutSection(settings, onChange, engine, onRunSelfTest, updates)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 设置的分组，顺序就是页面上的顺序。 */
private enum class SettingsGroup(
    val title: StringResource,
) {
    QUALITY(Res.string.settings_quality_title),
    NETWORK(Res.string.settings_network_title),
    SECURITY(Res.string.settings_security_title),
    UNATTENDED(Res.string.settings_unattended_title),
    TRUSTED(Res.string.settings_trusted_title),
    GENERAL(Res.string.settings_general_title),
    ABOUT(Res.string.settings_about_title),
}

/** 只与被控有关的分组，本机不能被控时不显示。 */
private val ControlledGroups = setOf(SettingsGroup.SECURITY, SettingsGroup.TRUSTED)

/** 左侧放得下目录的最小宽度。 */
private val SideListWidth = 760.dp

/** 分组标题离顶部还有这么多像素时就算进入该分组。 */
private const val GROUP_SNAP_PX = 48

@Composable
private fun GroupList(
    groups: List<SettingsGroup>,
    current: SettingsGroup,
    onSelect: (SettingsGroup) -> Unit,
) {
    Column(modifier = Modifier.width(148.dp).padding(top = 34.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        groups.forEach { group ->
            val selected = group == current
            val shape = RoundedCornerShape(14.dp)
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(
                            when {
                                !selected -> Modifier

                                // 深色下卡片与页面底色太接近，看不出选中。
                                GoRcTheme.palette.dark -> Modifier.background(MaterialTheme.colorScheme.surfaceVariant, shape)

                                else -> Modifier.card(shape)
                            },
                        ).clip(shape)
                        .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(group) })
                        .heightIn(min = 40.dp)
                        .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    stringResource(group.title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GeneralSection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    autostart: AutostartState?,
    canKeepRunning: Boolean,
) {
    SectionCard(title = stringResource(Res.string.settings_general_title)) {
        if (autostart != null) {
            SwitchRow(
                title = stringResource(Res.string.settings_autostart),
                hint = stringResource(Res.string.settings_autostart_hint),
                checked = autostart.enabled == true,
                enabled = autostart.enabled != null,
                onCheckedChange = autostart::change,
            )
        }
        if (canKeepRunning) {
            SwitchRow(
                title = stringResource(Res.string.settings_keep_running),
                hint = stringResource(Res.string.settings_keep_running_hint),
                checked = settings.keepRunning,
                onCheckedChange = { onChange(settings.copy(keepRunning = it)) },
            )
        }
        OptionRow(stringResource(Res.string.settings_theme)) {
            val names =
                ThemeMode.entries.map {
                    stringResource(
                        when (it) {
                            ThemeMode.SYSTEM -> Res.string.settings_theme_system
                            ThemeMode.LIGHT -> Res.string.settings_theme_light
                            ThemeMode.DARK -> Res.string.settings_theme_dark
                        },
                    )
                }
            Segmented(names, settings.themeMode.ordinal, { onChange(settings.copy(themeMode = ThemeMode.entries[it])) })
        }
    }
}

/**
 * 登录后自动启动的开关：显示系统里的实际状态，打开设置页时查一次，改动之后再查一次。“通用”与“无人值守”两处共用一份。
 */
@Stable
internal class AutostartState(
    private val autostart: Autostart,
    private val scope: CoroutineScope,
    /** 用户自己动过开关，以后不再按默认打开。 */
    private val onDecide: () -> Unit,
) {
    /** null 为还在问系统。 */
    var enabled by mutableStateOf<Boolean?>(null)
        private set

    suspend fun refresh() {
        enabled = autostart.isEnabled()
    }

    fun change(on: Boolean) {
        enabled = null
        onDecide()
        scope.launch { enabled = autostart.setEnabled(on) }
    }
}

@Composable
private fun rememberAutostartState(
    autostart: Autostart?,
    onDecide: () -> Unit,
): AutostartState? {
    if (autostart == null) return null
    val scope = rememberCoroutineScope()
    val decide by rememberUpdatedState(onDecide)
    val state = remember(autostart) { AutostartState(autostart, scope) { decide() } }
    LaunchedEffect(state) { state.refresh() }
    return state
}

@Composable
private fun AboutSection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    engine: EngineStatus,
    onRunSelfTest: suspend () -> SelfTestResult,
    updates: UpdateControls?,
) {
    SectionCard(title = stringResource(Res.string.settings_about_title)) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            GoRcLogo(size = 44.dp)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(Res.string.app_name), style = MaterialTheme.typography.titleSmall)
                HintText(stringResource(Res.string.settings_version, BuildInfo.VERSION_NAME))
                if (engine is EngineStatus.Loaded) HintText(stringResource(Res.string.settings_engine_version, engine.version))
            }
        }
        if (updates != null) UpdateOptions(settings, onChange, updates)
        when (engine) {
            is EngineStatus.Loaded -> {
                SelfTestRow(onRunSelfTest)
            }

            EngineStatus.Unavailable -> {
                Text(
                    stringResource(Res.string.settings_engine_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            EngineStatus.NotApplicable -> {
                // 浏览器没有原生引擎，也就没有自检。
            }
        }
        HintText(stringResource(Res.string.settings_license))
    }
}

/** 一行一个设置：左边名称，右边选项；放不下时选项换到下一行。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OptionRow(
    title: String,
    content: @Composable () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(end = 16.dp))
        content()
    }
}

@Composable
private fun SecuritySection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    systemAsksForScreen: Boolean,
    privacyHost: PrivacyHost?,
    canLock: Boolean,
    autoUnlock: AutoUnlockControls?,
) {
    SectionCard(title = stringResource(Res.string.settings_security_title)) {
        SwitchRow(
            title = stringResource(Res.string.settings_require_approval),
            hint = stringResource(Res.string.settings_require_approval_hint),
            checked = settings.requireApproval,
            onCheckedChange = { onChange(settings.copy(requireApproval = it)) },
        )
        if (systemAsksForScreen) HintText(stringResource(Res.string.settings_require_approval_hint_screen))
        if (privacyHost != null) PrivacyOptions(settings, onChange, privacyHost)
        if (canLock) LockOption(settings, onChange)
        if (autoUnlock != null) AutoUnlockOption(autoUnlock, needsApproval = settings.requireApproval)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QualitySection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    wide: Boolean,
) {
    SectionCard(title = stringResource(Res.string.settings_quality_title)) {
        val options: @Composable (Modifier) -> Unit = { itemModifier ->
            QualityMode.entries.forEach { mode ->
                QualityOption(mode, selected = settings.qualityMode == mode, { onChange(settings.copy(qualityMode = mode)) }, itemModifier)
            }
        }
        if (wide) {
            Row(
                modifier = Modifier.height(IntrinsicSize.Min).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) { options(Modifier.weight(1f).fillMaxHeight()) }
        } else {
            Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                options(Modifier.fillMaxWidth())
            }
        }
        OptionRow(stringResource(Res.string.settings_max_fps)) {
            FlowRow(
                modifier = Modifier.selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FrameRateLimit.OPTIONS.forEach { fps ->
                    ChoicePill(
                        text = if (fps == FrameRateLimit.FOLLOW_DISPLAY) stringResource(Res.string.settings_fps_follow) else "$fps",
                        selected = settings.maxFps == fps,
                        onClick = { onChange(settings.copy(maxFps = fps)) },
                    )
                }
            }
        }
    }
}

/** 一个画质档位：名称与一句话说明，选中的用渐变。 */
@Composable
private fun QualityOption(
    mode: QualityMode,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier =
            modifier
                .clip(RoundedCornerShape(18.dp))
                .then(if (selected) Modifier.background(AccentGradient) else Modifier.background(MaterialTheme.colorScheme.surfaceVariant))
                .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            stringResource(mode.label),
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) Color.White else MaterialTheme.colorScheme.onSurface,
        )
        HintText(stringResource(mode.hint), color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun NetworkSection(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    canBeControlled: Boolean,
    platform: DevicePlatform,
    publicServers: PublicServerControls?,
) {
    // 只有自己打包、内置了地址的版本才有“默认服务器”（ADR-040）。
    val signalServerHint =
        if (BuildInfo.DEFAULT_SIGNAL_SERVER.isEmpty()) {
            Res.string.settings_signal_server_hint_required
        } else {
            Res.string.settings_signal_server_hint
        }
    SectionCard(title = stringResource(Res.string.settings_network_title)) {
        LabeledField(
            value = settings.signalServer,
            onValueChange = { onChange(settings.copy(signalServer = it.trim())) },
            label = stringResource(Res.string.settings_signal_server),
            hint = stringResource(signalServerHint),
            enabled = !settings.lanOnly,
            modifier = Modifier.fillMaxWidth(),
        )
        if (publicServers != null) PublicServersOptions(settings, onChange, publicServers)
        // 填错了地址不会报错，只是连接时没有中继可用，所以当场说明。
        val relayHint =
            when (parseRelayAddress(settings.relayServer, platform)) {
                RelayAddress.Malformed -> Res.string.settings_relay_server_malformed
                RelayAddress.Unsupported -> Res.string.settings_relay_server_unsupported
                RelayAddress.None, is RelayAddress.Valid -> Res.string.settings_relay_server_hint_own
            }
        LabeledField(
            value = settings.relayServer,
            onValueChange = { onChange(settings.copy(relayServer = it.trim())) },
            label = stringResource(Res.string.settings_relay_server),
            placeholder = stringResource(Res.string.settings_relay_server_hint),
            hint = stringResource(relayHint),
            enabled = !settings.lanOnly,
            modifier = Modifier.fillMaxWidth(),
        )
        if (settings.relayServer.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LabeledField(
                    value = settings.relayUsername,
                    onValueChange = { onChange(settings.copy(relayUsername = it.trim())) },
                    label = stringResource(Res.string.settings_relay_username),
                    enabled = !settings.lanOnly,
                    modifier = Modifier.weight(1f),
                )
                LabeledField(
                    value = settings.relayCredential,
                    onValueChange = { onChange(settings.copy(relayCredential = it)) },
                    label = stringResource(Res.string.settings_relay_credential),
                    enabled = !settings.lanOnly,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        SwitchRow(
            title = stringResource(Res.string.settings_lan_only),
            hint = stringResource(Res.string.settings_lan_only_hint),
            checked = settings.lanOnly,
            onCheckedChange = { onChange(settings.copy(lanOnly = it, forceRelay = settings.forceRelay && !it)) },
        )
        SwitchRow(
            title = stringResource(Res.string.settings_lan_direct),
            hint =
                stringResource(
                    if (canBeControlled) Res.string.settings_lan_direct_hint else Res.string.settings_lan_direct_hint_controller,
                ),
            checked = settings.acceptsLan,
            enabled = !settings.relayOnly,
            onCheckedChange = { onChange(settings.copy(lanDirect = it)) },
        )
        SwitchRow(
            title = stringResource(Res.string.settings_force_relay),
            hint = stringResource(Res.string.settings_force_relay_hint),
            checked = settings.forceRelay,
            enabled = !settings.lanOnly,
            onCheckedChange = { onChange(settings.copy(forceRelay = it)) },
        )
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    hint: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            hint?.let { HintText(it) }
        }
        GradientSwitch(checked = checked, onCheckedChange = onCheckedChange, label = title, enabled = enabled)
    }
}

/** 网络诊断：连接自检（docs/01 §8.5）。结果只在本页显示，不持久化。 */
@Composable
private fun SelfTestRow(run: suspend () -> SelfTestResult) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SelfTestResult?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppButton(
            text = stringResource(Res.string.settings_selftest_action),
            tone = ButtonTone.SOFT,
            height = 40.dp,
            enabled = !running,
            onClick = {
                running = true
                scope.launch {
                    result = run()
                    running = false
                }
            },
        )
        val current = result
        when {
            running -> {
                HintText(stringResource(Res.string.settings_selftest_running))
            }

            current is SelfTestResult.Passed -> {
                HintText(stringResource(Res.string.settings_selftest_passed, current.elapsedMillis))
            }

            current is SelfTestResult.Failed -> {
                HintText(stringResource(Res.string.settings_selftest_failed, current.code), color = MaterialTheme.colorScheme.error)
            }

            else -> {
                HintText(stringResource(Res.string.settings_selftest_hint))
            }
        }
    }
}
