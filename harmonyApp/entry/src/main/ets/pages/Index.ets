import { ArkUIViewController, Compose } from '@cpf-kmp-cmp/compose';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import nativeApi from 'libentry.so';
import { registerRemoteVideo } from '../interop/RemoteVideo';
import { PlatformBridge } from '../interop/PlatformBridge';

// 共享界面里用到的 ArkTS 组件（远程画面的 XComponent）要在 Compose 组件构建前注册。
registerRemoteVideo();

const DOMAIN = 0x0000;
const TAG = 'GoRC';

@Entry
@Component
struct Index {
  private controller: ArkUIViewController | undefined = undefined;

  @State errorMessage: string = '';

  aboutToAppear() {
    try {
      // 目录从应用上下文读取后交给 Kotlin，设置与信任设备都留在应用沙箱内；只有 ArkTS 接口的系统能力经 bridge 提供。
      const context = getContext(this) as common.UIAbilityContext;
      this.controller = nativeApi.MainArkUIViewController(context.filesDir, context.cacheDir, new PlatformBridge(context));
      if (!this.controller) {
        this.errorMessage = '界面初始化失败';
      }
    } catch (e) {
      hilog.error(DOMAIN, TAG, 'Failed to create controller: %{public}s', JSON.stringify(e));
      this.errorMessage = '界面初始化失败';
    }
  }

  build() {
    Column() {
      if (this.controller) {
        Compose({
          controller: this.controller,
          libraryName: 'entry',
          // 共享界面没有可返回的层级时不拦截，交还系统退出应用。
          onBackPressed: () => false
        })
        .width('100%')
        .height('100%')
      } else {
        Text(this.errorMessage)
      }
    }
    .width('100%')
    .height('100%')
  }

  onPageShow() {
    this.controller?.onPageShow();
  }

  onPageHide() {
    this.controller?.onPageHide();
  }

  onBackPress(): boolean {
    return this.controller ? this.controller.onBackPress() : false;
  }
}
