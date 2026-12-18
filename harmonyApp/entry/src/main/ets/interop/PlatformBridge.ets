// 共享 Kotlin 代码要用、却只有 ArkTS 接口的系统能力（docs/02 §3.3）：局域网发现（mDNS 只有 ArkTS 接口）、写剪贴板、
// 设备名与屏幕刷新率。Index.ets 创建一个实例交给 MainArkUIViewController，Kotlin 侧（shared 的 ohosMain）在 ArkTS
// 主线程上调用这些方法；回调也都在主线程上。
//
// 读剪贴板需要受限权限 READ_PASTEBOARD（或用户点系统的“粘贴”安全控件），这里不读：主控端只把对方复制的文本写进本机，
// 本机的文本经软键盘自带的粘贴输入给对方（docs/03 §9.4）。
import { mdns } from '@kit.NetworkKit';
import { BusinessError, deviceInfo, pasteboard } from '@kit.BasicServicesKit';
import { common } from '@kit.AbilityKit';
import { display } from '@kit.ArkUI';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN = 0x0000;
const TAG = 'GoRC';

/** 与 core:signal 的 LanTxt.SERVICE_TYPE 对应；鸿蒙的服务类型不带 “.local.”。 */
const SERVICE_TYPE = '_gorc._tcp';

/** 解析出的一台局域网设备，按 JSON 交给 Kotlin（字段名与 OhosLanNetwork 一致）。 */
class LanServiceRecord {
  name: string = '';
  host: string = '';
  port: number = 0;
  txt: Record<string, string> = {};
}

export class PlatformBridge {
  private context: common.UIAbilityContext;
  private discovery: mdns.DiscoveryService | undefined = undefined;
  private decoder: util.TextDecoder = util.TextDecoder.create('utf-8');

  constructor(context: common.UIAbilityContext) {
    this.context = context;
  }

  /** 设备型号名（如 HUAWEI Mate 60），显示在对方的确认窗口里。 */
  deviceName(): string {
    return deviceInfo.marketName;
  }

  /** 默认屏幕的刷新率（Hz），经 caps 告诉被控端，取不到时为 0。 */
  displayRefreshRate(): number {
    try {
      return Math.round(display.getDefaultDisplaySync().refreshRate);
    } catch (e) {
      return 0;
    }
  }

  /**
   * 开始浏览局域网里的被控端：发现后解析出地址、端口与 TXT，以 JSON 回调 onFound；消失时以服务名回调 onLost。
   * 已在浏览时什么也不做。
   */
  startLanBrowsing(onFound: (json: string) => void, onLost: (name: string) => void): void {
    if (this.discovery !== undefined) {
      return;
    }
    try {
      const discovery = mdns.createDiscoveryService(this.context, SERVICE_TYPE);
      discovery.on('serviceFound', (info: mdns.LocalServiceInfo) => {
        mdns.resolveLocalService(this.context, info).then((resolved: mdns.LocalServiceInfo) => {
          const host = resolved.host?.address;
          if (host === undefined || resolved.port === undefined) {
            return;
          }
          const record = new LanServiceRecord();
          record.name = resolved.serviceName;
          record.host = host;
          record.port = resolved.port;
          for (const attribute of resolved.serviceAttribute ?? []) {
            record.txt[attribute.key] = this.decoder.decodeToString(new Uint8Array(attribute.value));
          }
          onFound(JSON.stringify(record));
        }).catch((e: BusinessError) => {
          // 只记错误码：服务名是对方自报的设备名，地址不进日志（docs/05 §6）。
          hilog.warn(DOMAIN, TAG, 'lan resolve failed: %{public}d', e.code);
        });
      });
      discovery.on('serviceLost', (info: mdns.LocalServiceInfo) => {
        onLost(info.serviceName);
      });
      discovery.startSearchingMDNS();
      this.discovery = discovery;
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'lan browsing failed: %{public}d', (e as BusinessError).code);
    }
  }

  stopLanBrowsing(): void {
    const discovery = this.discovery;
    this.discovery = undefined;
    if (discovery === undefined) {
      return;
    }
    try {
      discovery.stopSearchingMDNS();
      discovery.off('serviceFound');
      discovery.off('serviceLost');
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'lan browsing stop failed: %{public}d', (e as BusinessError).code);
    }
  }

  /** 把对方复制的文本写进本机剪贴板（写不需要权限）。失败只记错误码，内容不进日志。 */
  writeClipboard(text: string): void {
    const data = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
    pasteboard.getSystemPasteboard().setData(data).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'clipboard write failed: %{public}d', e.code);
    });
  }
}
