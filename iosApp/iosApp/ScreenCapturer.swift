#if canImport(ScreenCaptureKit)
import CoreMedia
import ScreenCaptureKit
import Shared
import UIKit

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
    private var turnTimer: Timer?
    private let turns = ScreenTurns()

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
        turnTimer?.invalidate()
        turnTimer = nil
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
        turns.update()
        turnTimer?.invalidate()
        // 旋转动画有半秒左右，动画期间一直有新的帧，五分之一秒看一次足够让最后一帧是对的。
        turnTimer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [turns] _ in turns.update() }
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
        turnTimer?.invalidate()
        turnTimer = nil
        _ = gorc_screen_feed_set_state(GORC_SCREEN_FEED_IDLE)
        if cancelled { listener?.onCancelled() } else { listener?.onStopped() }
    }
}

/// 每一帧要顺时针转多少度才是正的。
///
/// 采集到的画面总是按屏幕出厂时的方向给，横着拿时内容就是横躺的。只照系统在帧上标的方向转不行：iPhone Duo 展开后屏幕已经转了
/// 90 度，照它转出来的画面仍是横躺的。所以 GoRC 在前台时直接问界面现在朝哪边，并记住这时系统标的是什么；切到别的应用后问不到了，
/// 再按记住的对应关系换算。
private final class ScreenTurns {
    private struct Mark: Hashable {
        let marked: Int?
        let width: Int
        let height: Int
    }

    private let lock = NSLock()
    /// GoRC 在屏幕上时界面的方向；在后台时为 nil。
    private var current: Int?
    /// 最近一次知道的方向；只在主线程上改，采集的线程加锁后读。
    private var last: Int?
    private var learned: [Mark: Int] = [:]
    private var mark: Mark?
    private var turn = 0
    private var screen = ""
    private var described = ""

    /// 在主线程上调用。
    func update() {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        // 系统的窗口（刚开始共享时就有一个）盖在上面时，GoRC 算“不活跃”，但仍在屏幕上，方向照样作数。
        let visible = scenes.first { $0.activationState == .foregroundActive || $0.activationState == .foregroundInactive }
        let next = visible.map { Self.turn(of: $0.screen) }
        // 一次都没有在前台问到过时，先用界面最后的方向，总比不转强。
        let scene = visible ?? (last == nil ? scenes.first : nil)
        let text = scene.map { "\($0.screen.bounds.size) / \($0.screen.nativeBounds.size)" }
        lock.lock()
        defer { lock.unlock() }
        current = next
        if let known = next ?? scene.map({ Self.turn(of: $0.screen) }) { last = known }
        if let text { screen = text }
    }

    /// 界面的“下”在屏幕出厂的坐标里朝哪边：朝右，说明内容的顶在左边，要顺时针转 90 度。
    private static func turn(of screen: UIScreen) -> Int {
        let from = screen.coordinateSpace.convert(CGPoint.zero, to: screen.fixedCoordinateSpace)
        let to = screen.coordinateSpace.convert(CGPoint(x: 0, y: 1), to: screen.fixedCoordinateSpace)
        let (x, y) = (to.x - from.x, to.y - from.y)
        if abs(x) > abs(y) { return x > 0 ? 90 : 270 }
        return y >= 0 ? 0 : 180
    }

    /// 在采集的线程上调用。[marked] 为系统标的方向，没有时为 nil。
    func turn(marked: Int?, width: Int, height: Int) -> Int {
        lock.lock()
        defer { lock.unlock() }
        let mark = Mark(marked: marked, width: width, height: height)
        self.mark = mark
        if let current {
            learned[mark] = current
            turn = current
        } else if let known = learned[mark] {
            turn = known
        } else {
            switch marked {
            case 6: turn = 90
            case 8: turn = 270
            case 3: turn = 180
            default: turn = last ?? 0
            }
        }
        return turn
    }

    /// 与上次不同时给出一句说明，没有变化时为 nil。
    func describe(rects: [String], scale: Any?) -> String? {
        lock.lock()
        defer { lock.unlock() }
        guard let mark else { return nil }
        let text = "画面方向：转 \(turn)°，采集 \(mark.width)×\(mark.height)，系统标注 \(mark.marked.map(String.init) ?? "无")，"
            + "界面 \(current.map { "\($0)°" } ?? "在后台")，屏幕 \(screen)，内容 \(rects[0])，位置 \(rects[1])，比例 \(scale ?? "无")"
        if text == described { return nil }
        described = text
        return text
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
        let marked = (info?[.videoOrientation] as? NSNumber)?.intValue
        let turn = turns.turn(marked: marked, width: CVPixelBufferGetWidth(pixels), height: CVPixelBufferGetHeight(pixels))
        _ = gorc_screen_frame_submit(Unmanaged.passUnretained(pixels).toOpaque(), Self.engineOrientation(turn))
        let rects = [info?[.contentRect], info?[.screenRect]].map { "\($0.map { String(describing: $0) } ?? "无")" }
        if let description = turns.describe(rects: rects, scale: info?[.scaleFactor]) {
            DispatchQueue.main.async { self.listener?.onLayout(description: description) }
        }
    }

    /// 引擎沿用 ReplayKit 的标注：8 要顺时针转 90 度，6 要转 270 度（与图片文件里的约定相反）。
    private static func engineOrientation(_ turn: Int) -> Int32 {
        switch turn {
        case 90: return 8
        case 180: return 3
        case 270: return 6
        default: return 1
        }
    }

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        DispatchQueue.main.async {
            if self.stream === stream { self.finish(cancelled: false) }
        }
    }
}
#endif
