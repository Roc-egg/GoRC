package com.go.rc.ui.session

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.go.rc.ConnectPurpose
import com.go.rc.ConnectRequest
import com.go.rc.core.model.DevicePlatform
import com.go.rc.encodePublicKey

/**
 * 控制窗口里的一个标签，或一个只传文件的窗口（ADR-042）。正在连接、连着、断开以后都是同一个，可以在原处重连。
 */
@Stable
internal class SessionTab(
    context: ConnectContext,
    request: ConnectRequest,
    name: String,
    platform: DevicePlatform?,
    /** 图标用哪一段颜色；连上以后按公钥，与设备列表里的一致。 */
    private val initialTile: String = name,
) {
    /** 重连时用：粘贴来的临时密码在上次会话结束后就换掉了，不能再用。 */
    var request = request
        private set
    var name by mutableStateOf(name)
        private set
    var platform by mutableStateOf(platform)
        private set
    var session by mutableStateOf<RemoteSession?>(null)
        private set

    /** 连接途中标签被关掉了，连上也不要。 */
    private var closed = false
    val connector =
        Connector(context) { established ->
            if (closed) established.close() else attach(established)
        }

    val tile: String get() = session?.let { encodePublicKey(it.secure.peer.publicKey) } ?: initialTile

    /** 连着、还没有结束的会话。 */
    val live: RemoteSession? get() = session?.takeIf { it.ended == null }

    fun attach(established: RemoteSession) {
        request = established.request
        name = established.name
        platform = established.secure.peer.platform
        session = established
    }

    fun connect() {
        if (live != null) return
        session?.closeFiles()
        session = null
        connector.connect(request)
        request = request.copy(password = null)
    }

    fun close() {
        closed = true
        connector.cancel()
        session?.close()
    }
}

/** 一个控制窗口。 */
@Stable
internal class SessionWindow {
    val tabs = mutableStateListOf<SessionTab>()
    var active by mutableStateOf<SessionTab?>(null)

    /** 每次变化都把窗口叫到最前面。 */
    var requests by mutableIntStateOf(0)
        private set

    fun show(tab: SessionTab) {
        active = tab
        requests += 1
    }
}

/**
 * 桌面上同时打开着的会话（ADR-042）：[windows] 为控制窗口，一台设备一个标签；[files] 为只传文件的，一台一个窗口。
 * 状态只在界面线程上读写。
 */
@Stable
internal class OpenSessions(
    private val context: ConnectContext,
) {
    val windows = mutableStateListOf<SessionWindow>()
    val files = mutableStateListOf<SessionTab>()

    /** 用户最后在用的控制窗口：新的标签开在这里，剪贴板也只跟它当前的标签同步。 */
    var focused by mutableStateOf<SessionWindow?>(null)

    val isEmpty: Boolean get() = windows.isEmpty() && files.isEmpty()

    /** 连着的全部会话。 */
    val live: List<RemoteSession> get() = (windows.flatMap { it.tabs } + files).mapNotNull { it.live }

    /** 画面正显示着的：不在前台的标签没人看，帧率降下来。 */
    fun isShown(session: RemoteSession): Boolean = windows.any { it.active?.session === session }

    /** 用户正在用的那一个。 */
    fun isCurrent(session: RemoteSession): Boolean = (focused ?: windows.lastOrNull())?.active?.session === session

    /** 从首页连上的。这台设备断开后留着的标签还在时，就接在原来的标签上。 */
    fun open(session: RemoteSession) {
        val forFiles = session.request.purpose == ConnectPurpose.FILES
        val peer = encodePublicKey(session.secure.peer.publicKey)
        val ended = (if (forFiles) files else windows.flatMap { it.tabs }).firstOrNull { it.session?.ended != null && it.tile == peer }
        if (ended != null) {
            ended.attach(session)
            show(ended)
            return
        }
        val tab = SessionTab(context, session.request, session.name, session.secure.peer.platform).also { it.attach(session) }
        if (forFiles) {
            files += tab
            session.openFiles()
        } else {
            add(tab, target())
        }
    }

    /** 在控制窗口里点加号选了一台：先开标签，在标签里连。 */
    fun connect(
        window: SessionWindow,
        request: ConnectRequest,
        name: String,
        platform: DevicePlatform?,
        tile: String = name,
    ) {
        val tab = SessionTab(context, request, name, platform, tile)
        add(tab, window)
        tab.connect()
    }

    private fun target(): SessionWindow = focused ?: windows.lastOrNull() ?: SessionWindow().also { windows += it }

    private fun add(
        tab: SessionTab,
        window: SessionWindow,
    ) {
        window.tabs += tab
        window.show(tab)
        focused = window
    }

    fun close(tab: SessionTab) {
        tab.close()
        if (files.remove(tab)) return
        detach(tab)
    }

    fun closeWindow(window: SessionWindow) = window.tabs.toList().forEach(::close)

    fun closeOthers(tab: SessionTab) {
        val window = windowOf(tab) ?: return
        window.tabs.filter { it !== tab }.forEach(::close)
    }

    /** 只剩一个标签时本来就是单独的窗口。 */
    fun canMove(tab: SessionTab): Boolean = (windowOf(tab)?.tabs?.size ?: 0) > 1

    fun moveToNewWindow(tab: SessionTab) {
        if (!canMove(tab)) return
        detach(tab)
        add(tab, SessionWindow().also { windows += it })
    }

    private fun windowOf(tab: SessionTab) = windows.firstOrNull { tab in it.tabs }

    /** 关掉正在看的标签后换到右边那个，没有就换到左边。 */
    private fun detach(tab: SessionTab) {
        val window = windowOf(tab) ?: return
        val index = window.tabs.indexOf(tab)
        window.tabs.removeAt(index)
        if (window.active === tab) window.active = window.tabs.getOrNull(index) ?: window.tabs.lastOrNull()
        if (window.tabs.isEmpty()) {
            windows.remove(window)
            if (focused === window) focused = windows.lastOrNull()
        }
    }

    /** 已经连着这台设备的；同一台只允许一个会话，被控端会拒绝第二个。 */
    fun find(matches: (RemoteSession) -> Boolean): SessionTab? =
        (windows.flatMap { it.tabs } + files).firstOrNull { tab -> tab.live?.let(matches) == true }

    /** 把已经开着的叫到前面。 */
    fun show(tab: SessionTab) {
        val window = windowOf(tab)
        if (window != null) window.show(tab) else tab.session?.openFiles()
    }

    fun closeAll() = (windows.flatMap { it.tabs } + files).forEach(::close)
}
