package com.go.rc.update

import com.go.rc.core.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 发现新版本后能做什么（ADR-037）。 */
enum class UpdateAction {
    /** 应用内下载、校验并安装。 */
    INSTALL,

    /** 只能去下载页自己装：iOS、鸿蒙，以及免安装版、开发版等。 */
    OPEN_PAGE,

    /** 网页版：刷新即可。 */
    RELOAD,
}

/** 可以更新到的版本。 */
data class AvailableUpdate(
    val version: AppVersion,
    val notes: String?,
    val pageUrl: String,
    val action: UpdateAction,
)

sealed interface UpdateState {
    data object Idle : UpdateState

    data object Checking : UpdateState

    data object UpToDate : UpdateState

    /** 没有检查成功（多半是连不上 GitHub）。 */
    data object CheckFailed : UpdateState

    data class Available(
        val update: AvailableUpdate,
    ) : UpdateState

    /** [progress] 为 0–1；大小未知时为 null。 */
    data class Downloading(
        val update: AvailableUpdate,
        val progress: Float?,
    ) : UpdateState

    /** 已经交给系统安装；成功后应用会退出或重启。 */
    data class Installing(
        val update: AvailableUpdate,
    ) : UpdateState

    data class Failed(
        val update: AvailableUpdate,
        val reason: UpdateFailure,
    ) : UpdateState
}

enum class UpdateFailure {
    DOWNLOAD,

    /** 下载的文件与发布的校验值不一致，已经删掉。 */
    CHECKSUM,

    /** 要先在系统设置里允许 GoRC 安装应用（Android）；允许后再点一次即可。 */
    PERMISSION,

    /** 用户在系统的安装窗口里点了取消。 */
    CANCELLED,
    INSTALL,
}

/**
 * 能在应用里安装更新的平台由宿主提供（桌面、Android）；其他平台没有，只提示去下载。
 */
interface UpdateInstaller {
    /** 本机安装包的文件名后缀，如 `-android.apk`；与 release.yml 的命名一致。 */
    val packageSuffix: String

    /** 安装包先下载到这里。 */
    val downloadDirectory: String

    /**
     * 安装已校验过的 [file]。成功时应用随之退出、不再返回；返回值是没有装成的原因。
     */
    suspend fun install(
        file: String,
        version: AppVersion,
    ): UpdateFailure
}

/** 检查、下载与安装更新（docs/01 §7.9、ADR-037）。同一时间只做一件事。 */
class UpdateManager internal constructor(
    private val source: ReleaseSource,
    private val installer: UpdateInstaller?,
    private val downloader: PackageDownloader?,
    private val current: AppVersion?,
    /** 网页版：发现新版本后刷新页面；其他平台为 null。 */
    private val reload: (() -> Unit)?,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = mutableState.asStateFlow()

    private var release: Release? = null
    private var job: Job? = null

    /** 检查一次；正在下载或安装时不打断。[quiet] 为自动检查：失败不改变界面上的状态。 */
    suspend fun check(quiet: Boolean) {
        val before = mutableState.value
        if (current == null || before is UpdateState.Downloading || before is UpdateState.Installing) return
        if (!quiet) mutableState.value = UpdateState.Checking
        mutableState.value =
            try {
                val latest = source.latest()
                release = latest
                when {
                    latest == null -> if (quiet) before else UpdateState.CheckFailed
                    latest.version > current -> UpdateState.Available(describe(latest))
                    else -> UpdateState.UpToDate
                }
            } catch (e: CancellationException) {
                mutableState.value = before
                throw e
            } catch (e: Exception) {
                Log.i(LOG_TAG) { "检查更新失败：${e::class.simpleName}" }
                if (quiet) before else UpdateState.CheckFailed
            }
    }

    /** 弹窗里的主按钮：能装就下载安装，网页版刷新；要去下载页的由界面打开链接。 */
    fun start() {
        val update =
            when (val state = mutableState.value) {
                is UpdateState.Available -> state.update
                is UpdateState.Failed -> state.update
                else -> return
            }
        when (update.action) {
            UpdateAction.RELOAD -> {
                reload?.invoke()
            }

            UpdateAction.OPEN_PAGE -> {}

            UpdateAction.INSTALL -> {
                job = scope.launch { downloadAndInstall(update) }
            }
        }
    }

    /** 取消下载；已经下载的部分留着，下次接着下。 */
    fun cancel() {
        val state = mutableState.value as? UpdateState.Downloading ?: return
        job?.cancel()
        mutableState.value = UpdateState.Available(state.update)
    }

    private fun describe(latest: Release): AvailableUpdate {
        val action =
            when {
                reload != null -> UpdateAction.RELOAD
                installer != null && downloader != null && latest.packageFor(installer) != null -> UpdateAction.INSTALL
                else -> UpdateAction.OPEN_PAGE
            }
        return AvailableUpdate(latest.version, latest.notes, source.pageUrl(latest.version), action)
    }

    /** 本机的安装包文件名与校验值；这个版本没有发布时为 null。 */
    private fun Release.packageFor(installer: UpdateInstaller): Pair<String, String>? {
        val name = "GoRC-$version${installer.packageSuffix}"
        return checksums[name]?.let { name to it }
    }

    private suspend fun downloadAndInstall(update: AvailableUpdate) {
        val latest = release?.takeIf { it.version == update.version } ?: return
        val target = installer ?: return
        val (name, checksum) = latest.packageFor(target) ?: return
        mutableState.value = UpdateState.Downloading(update, progress = null)
        val downloaded =
            checkNotNull(downloader).download(source.downloadUrl(latest.version, name), target.downloadDirectory, name, checksum) {
                if (mutableState.value is UpdateState.Downloading) mutableState.value = UpdateState.Downloading(update, it)
            }
        when (downloaded) {
            is DownloadResult.Failed -> {
                mutableState.value = UpdateState.Failed(update, downloaded.reason)
            }

            is DownloadResult.Done -> {
                mutableState.value = UpdateState.Installing(update)
                Log.i(LOG_TAG) { "更新到 ${update.version}：下载完成，开始安装" }
                val failure =
                    try {
                        target.install(downloaded.path, latest.version)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, e) { "安装更新失败" }
                        UpdateFailure.INSTALL
                    }
                mutableState.value = UpdateState.Failed(update, failure)
            }
        }
    }

    private companion object {
        const val LOG_TAG = "update"
    }
}
