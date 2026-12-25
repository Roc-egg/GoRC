import SwiftUI
import UIKit
import Shared

/// 把共享 Compose 控制器桥接到 SwiftUI。
struct ComposeView: UIViewControllerRepresentable {
    /// 创建共享 Compose 控制器。
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController(screenCapturer: Self.screenCapturer())
    }

    /// iOS 27 起在应用里采集屏幕；更早的系统返回 nil，由广播扩展接手（ADR-032）。模拟器的 SDK 没有 ScreenCaptureKit。
    private static func screenCapturer() -> IosScreenCapturer? {
        #if canImport(ScreenCaptureKit)
        if #available(iOS 27.0, *) { return ScreenCapturer() }
        #endif
        return nil
    }

    /// 共享界面自行持有状态，SwiftUI 无需同步额外属性。
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

/// iOS 宿主的根视图：全屏展示共享 Compose 界面，界面按安全区自行避让。
struct ContentView: View {
    var body: some View {
        ComposeView()
            .ignoresSafeArea()
    }
}
