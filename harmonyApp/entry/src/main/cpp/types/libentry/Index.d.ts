import { ArkUIViewController } from "@cpf-kmp-cmp/compose/src/main/cpp/types/libcompose_arkui_utils";

/**
 * 创建承载共享 Compose 界面的控制器。bridge 是 ets/interop/PlatformBridge.ets 的实例，提供只有 ArkTS 接口的系统能力
 * （局域网发现、写剪贴板等）；这里写 object，免得原生模块的声明反过来依赖 entry 的源码。
 */
export const MainArkUIViewController: (filesDir: string, cacheDir: string, bridge: object) => ArkUIViewController;
