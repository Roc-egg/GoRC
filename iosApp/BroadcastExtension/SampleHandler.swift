import CoreMedia
import ReplayKit
import Shared
import UserNotifications

/// 屏幕广播扩展（iOS 27 以下，ADR-032）：系统把屏幕画面交给它，它接手主应用里已经接受的会话并推流。
///
/// 主应用退到后台就会被挂起，所以整个被控会话都在这个进程里。画面直接送进原生引擎，不经过 Kotlin。
/// 扩展的内存上限约 50 MB，这里只处理画面，不处理声音。
final class SampleHandler: RPBroadcastSampleHandler {
    private var controller: BroadcastController?

    /// 用户在系统窗口里点了“开始直播”。
    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        // 必须先告诉引擎正在广播：共享代码据此判断这个进程可以被控。
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_ACTIVE)
        let controller = BroadcastController(
            onApprovalNeeded: { [weak self] name in self?.notifyApproval(from: name) },
            onStopRequested: { [weak self] in self?.finish(with: "share.stopped") }
        )
        self.controller = controller
        controller.start(onUnavailable: { [weak self] in self?.finish(with: "share.unavailable") })
    }

    /// 用户从控制中心或状态栏停止了共享。
    override func broadcastFinished() {
        controller?.finish()
        controller = nil
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let key = RPVideoSampleOrientationKey as CFString
        let orientation = CMGetAttachment(sampleBuffer, key: key, attachmentModeOut: nil) as? NSNumber
        _ = gorc_screen_frame_submit(Unmanaged.passUnretained(pixels).toOpaque(), orientation?.int32Value ?? 1)
    }

    /// 系统没有提供“正常结束”的接口，只能带一段说明结束，用户会看到这段文字。
    private func finish(with key: String) {
        let message = NSLocalizedString(key, comment: "")
        finishBroadcastWithError(NSError(domain: "GoRC", code: 0, userInfo: [NSLocalizedDescriptionKey: message]))
    }

    /// 对方连进来时主应用多半在后台，用通知叫用户回来确认；主应用在前台时系统不显示这条通知，直接看到确认窗口。
    private func notifyApproval(from name: String) {
        let content = UNMutableNotificationContent()
        content.title = String(format: NSLocalizedString("approval.title", comment: ""), name)
        content.body = NSLocalizedString("approval.body", comment: "")
        content.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "approval", content: content, trigger: nil))
    }
}
