#if canImport(ScreenCaptureKit)
import CoreMedia
import ScreenCaptureKit
import Shared

/// 在应用里采集整个屏幕（iOS 27 起，ADR-032）：系统窗口由用户选择共享什么，画面直接送进原生引擎，不经过 Kotlin。
///
/// Info.plist 声明了 `screen-capture` 后台模式，切到别的应用后采集与连接继续；没有它系统会以 -3824 中止。
@available(iOS 27.0, *)
final class ScreenCapturer: NSObject, IosScreenCapturer {
    private let picker = SCContentSharingPicker.shared
    private let queue = DispatchQueue(label: "com.go.rc.screen", qos: .userInteractive)
    /// 以下只在主线程上访问。
    private var listener: IosScreenCaptureListener?
    private var stream: SCStream?
    private var observing = false

    func present(listener: IosScreenCaptureListener) {
        guard stream == nil else { return }
        self.listener = listener
        if !observing {
            picker.add(self)
            observing = true
        }
        var configuration = SCContentSharingPickerConfiguration()
        configuration.showsMicrophoneControl = false
        picker.defaultConfiguration = configuration
        // 没有激活时 present 什么也不显示。
        picker.isActive = true
        picker.present()
    }

    func stop() {
        listener = nil
        picker.isActive = false
        let ending = stream
        stream = nil
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
        ending?.stopCapture { _ in }
    }

    private func start(with filter: SCContentFilter) {
        // 选好之前会话已经结束。
        guard listener != nil else { return }
        // 用户在共享中途换了共享的内容：iOS 不能改正在采集的流，停掉旧的另开一条；引擎那边画面接着来，会话不受影响。
        let previous = stream
        stream = nil
        previous?.stopCapture { _ in }
        // 不设尺寸：缺省就是屏幕的原始分辨率，缩放由引擎按画质做。
        let next = SCStream(filter: filter, configuration: SCStreamConfiguration(), delegate: self)
        do {
            try next.addStreamOutput(self, type: .screen, sampleHandlerQueue: queue)
        } catch {
            finish(cancelled: true)
            return
        }
        stream = next
        // 先放行再开始：第一帧可能早于完成回调，屏幕静止时只有这一帧。
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_ACTIVE)
        next.startCapture { [weak self] error in
            DispatchQueue.main.async {
                guard let self, self.stream === next else { return }
                if error == nil { self.listener?.onStarted() } else { self.finish(cancelled: true) }
            }
        }
    }

    /// 采集没能开始，或已经被停止。
    private func finish(cancelled: Bool) {
        stream = nil
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
        if cancelled { listener?.onCancelled() } else { listener?.onStopped() }
    }
}

@available(iOS 27.0, *)
extension ScreenCapturer: SCContentSharingPickerObserver {
    func contentSharingPicker(_ picker: SCContentSharingPicker, didUpdateWith filter: SCContentFilter, for stream: SCStream?) {
        DispatchQueue.main.async { self.start(with: filter) }
    }

    func contentSharingPicker(_ picker: SCContentSharingPicker, didCancelFor stream: SCStream?) {
        DispatchQueue.main.async {
            // 共享中途打开窗口又关掉，不影响正在进行的共享。
            if self.stream == nil { self.listener?.onCancelled() }
        }
    }

    func contentSharingPickerStartDidFailWithError(_ error: Error) {
        DispatchQueue.main.async {
            if self.stream == nil { self.listener?.onCancelled() }
        }
    }
}

@available(iOS 27.0, *)
extension ScreenCapturer: SCStreamOutput, SCStreamDelegate {
    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard type == .screen, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let info = (CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]])?.first
        // 屏幕没有变化时系统也会回调，状态不是 complete，没有新内容。
        if let raw = info?[.status] as? Int, SCFrameStatus(rawValue: raw) != .complete { return }
        let orientation = (info?[.videoOrientation] as? NSNumber)?.int32Value ?? 1
        _ = gorc_screen_frame_submit(Unmanaged.passUnretained(pixels).toOpaque(), orientation)
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        DispatchQueue.main.async {
            if self.stream === stream { self.finish(cancelled: false) }
        }
    }
}
#endif
