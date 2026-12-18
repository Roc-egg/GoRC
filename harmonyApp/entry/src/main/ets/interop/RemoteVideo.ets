// 远程画面的 ArkTS 构建器（docs/02 §3.3，B8 主控端）：共享 Compose 界面经 ArkUIView("gorc_remote_video") 放置它。
// SURFACE 类型的 XComponent 加载后把 surfaceId 交给 Kotlin（shared 的 RemoteVideoSurface.ohos.kt），Kotlin 换成
// OHNativeWindow 交给引擎，OH_VideoDecoder 解码直接输出进去；画面帧不经过 ArkTS 与 Kotlin。
// 组件不响应触摸：手势由上层的 Compose 手势层处理。
import { registerComposeInteropBuilder } from '@cpf-kmp-cmp/compose/src/main/ets/compose/ArkUIView';

/** Kotlin 侧经 parameter 传来的回调。 */
interface RemoteVideoArgs {
  onSurface: (surfaceId: string) => void;
  onSurfaceGone: () => void;
}

@Component
struct RemoteVideoView {
  @Consume('compose_args') args: object;
  private controller: XComponentController = new XComponentController();

  build() {
    XComponent({ type: XComponentType.SURFACE, controller: this.controller })
      .onLoad(() => {
        (this.args as RemoteVideoArgs).onSurface(this.controller.getXComponentSurfaceId());
      })
      .onDestroy(() => {
        (this.args as RemoteVideoArgs).onSurfaceGone();
      })
      .hitTestBehavior(HitTestMode.None)
      .width('100%')
      .height('100%')
  }
}

@Builder
function remoteVideoBuilder(args: object) {
  RemoteVideoView()
}

/** 在 Compose 组件构建前调用一次（Index.ets）。名字与 Kotlin 侧的 REMOTE_VIDEO_BUILDER 一致。 */
export function registerRemoteVideo(): void {
  registerComposeInteropBuilder('gorc_remote_video', remoteVideoBuilder);
}
