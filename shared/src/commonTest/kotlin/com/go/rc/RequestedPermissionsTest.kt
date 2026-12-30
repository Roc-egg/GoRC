package com.go.rc

import com.go.rc.core.model.DevicePlatform
import com.go.rc.core.model.SessionPermission.CONTROL_INPUT
import com.go.rc.core.model.SessionPermission.FILE_TRANSFER
import com.go.rc.core.model.SessionPermission.VIEW_SCREEN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RequestedPermissionsTest {
    /** iPhone 与鸿蒙只能“仅查看”，曾经因此连文件也没有申请，工具栏里没有文件按钮。 */
    @Test
    fun devicesThatOnlyShowTheirScreenStillShareFiles() {
        for (platform in listOf(DevicePlatform.IOS, DevicePlatform.HARMONY_OS)) {
            assertEquals(setOf(VIEW_SCREEN, FILE_TRANSFER), requestedPermissions(viewOnly = true, platform), "$platform")
        }
    }

    @Test
    fun choosingToOnlyWatchAsksForNothingElse() {
        for (platform in listOf(DevicePlatform.WINDOWS, DevicePlatform.MACOS, DevicePlatform.ANDROID, null)) {
            assertEquals(setOf(VIEW_SCREEN), requestedPermissions(viewOnly = true, platform), "$platform")
        }
        val full = requestedPermissions(viewOnly = false, DevicePlatform.WINDOWS)
        assertTrue(CONTROL_INPUT in full && FILE_TRANSFER in full)
    }
}
