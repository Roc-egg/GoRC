import SwiftUI
import UIKit
import Shared

/// 把共享 Compose 控制器桥接到 SwiftUI。
struct ComposeView: UIViewControllerRepresentable {
    /// 创建共享 Compose 控制器。
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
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
