package com.go.rc.ui.update

import com.go.rc.core.model.DevicePlatform
import com.go.rc.update.UpdateAction
import gorc.shared.generated.resources.Res
import gorc.shared.generated.resources.update_controlled
import gorc.shared.generated.resources.update_controlled_approval
import gorc.shared.generated.resources.update_controlled_password
import gorc.shared.generated.resources.update_controlled_phone
import gorc.shared.generated.resources.update_controlling
import gorc.shared.generated.resources.update_mac_note
import gorc.shared.generated.resources.update_page_note
import kotlin.test.Test
import kotlin.test.assertEquals

/** 远程更新对方的电脑会断开自己，装之前要写明怎么连回来（docs/01 §7.9）。 */
class UpdateNotesTest {
    private fun notes(
        platform: DevicePlatform,
        controlled: Boolean = true,
        trusted: Boolean = false,
        requireApproval: Boolean = false,
        controlling: Boolean = false,
        action: UpdateAction = UpdateAction.INSTALL,
    ) = updateNotes(platform, action, UpdateInterrupts(controlled, trusted, requireApproval, controlling))

    @Test
    fun aTrustedDeviceCanSimplyReconnect() {
        assertEquals(listOf(Res.string.update_controlled), notes(DevicePlatform.WINDOWS, trusted = true))
    }

    @Test
    fun othersNeedTheNewPasswordAndSomeoneToAccept() {
        assertEquals(
            listOf(Res.string.update_controlled, Res.string.update_controlled_password, Res.string.update_controlled_approval),
            notes(DevicePlatform.WINDOWS, requireApproval = true),
        )
    }

    @Test
    fun phonesDoNotReopenByThemselves() {
        assertEquals(listOf(Res.string.update_controlled_phone), notes(DevicePlatform.ANDROID, trusted = true, requireApproval = true))
    }

    @Test
    fun withoutASessionThereIsNothingToWarnAbout() {
        assertEquals(emptyList(), notes(DevicePlatform.WINDOWS, controlled = false, requireApproval = true))
        assertEquals(
            listOf(Res.string.update_controlling, Res.string.update_mac_note),
            notes(DevicePlatform.MACOS, controlled = false, controlling = true),
        )
        assertEquals(listOf(Res.string.update_page_note), notes(DevicePlatform.IOS, action = UpdateAction.OPEN_PAGE))
    }
}
