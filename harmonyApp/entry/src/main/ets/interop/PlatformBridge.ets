// 共享 Kotlin 代码要用、却只有 ArkTS 接口的系统能力（docs/02 §3.3）：局域网发现（mDNS 只有 ArkTS 接口）、写剪贴板、
// 设备名、屏幕刷新率、状态栏颜色与共享屏幕时的长时任务。Index.ets 创建一个实例交给 MainArkUIViewController，Kotlin 侧（shared 的 ohosMain）在 ArkTS
// 主线程上调用这些方法；回调也都在主线程上。
//
// 读剪贴板需要受限权限 READ_PASTEBOARD（或用户点系统的“粘贴”安全控件），这里不读：主控端只把对方复制的内容写进本机，
// 本机的文本经软键盘自带的粘贴输入给对方（docs/03 §9.4）。
import { connection, mdns } from '@kit.NetworkKit';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { BusinessError, deviceInfo, pasteboard } from '@kit.BasicServicesKit';
import { common, wantAgent } from '@kit.AbilityKit';
import { display, window } from '@kit.ArkUI';
import { util } from '@kit.ArkTS';
import { fileIo, fileUri, picker } from '@kit.CoreFileKit';
import { image } from '@kit.ImageKit';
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
  private advertised: mdns.LocalServiceInfo | undefined = undefined;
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
   * 状态栏与导航条上时间、图标的颜色：界面可以不跟随系统的深浅色（docs/01 §8.5），由共享界面告诉这里用黑还是白。
   */
  setSystemBarContent(color: string): void {
    window.getLastWindow(this.context).then((win: window.Window) =>
      win.setWindowSystemBarProperties({ statusBarContentColor: color, navigationBarContentColor: color })
    ).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'system bar color failed: %{public}d', e.code);
    });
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

  /**
   * 在局域网里发布本机，让别的设备看得到它在（txt 为 TXT 记录的 JSON，注明本机不能被控）；没有监听端口。
   * 内容变化时再次调用即更新。
   */
  startLanAdvertising(name: string, port: string, txt: string): void {
    this.stopLanAdvertising();
    const attributes: Array<mdns.ServiceAttribute> = [];
    const encoder = new util.TextEncoder();
    for (const entry of Object.entries(JSON.parse(txt) as Record<string, string>)) {
      // 空值不发布（对方按缺省处理）：encodeInto 对空字符串返回 undefined，不能当成数组用。
      if (entry[1].length === 0) {
        continue;
      }
      attributes.push({ key: entry[0], value: Array.from(encoder.encodeInto(entry[1])) });
    }
    const info: mdns.LocalServiceInfo = {
      serviceType: SERVICE_TYPE,
      serviceName: name,
      port: Number(port),
      serviceAttribute: attributes
    };
    this.advertised = info;
    // 参数不合要求时是同步抛出：发布失败只是别人看不到本机，不能让应用退出。
    try {
      mdns.addLocalService(this.context, info).catch((e: BusinessError) => {
        hilog.warn(DOMAIN, TAG, 'lan advertising failed: %{public}d', e.code);
      });
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'lan advertising failed: %{public}d', (e as BusinessError).code);
    }
  }

  stopLanAdvertising(): void {
    const info = this.advertised;
    this.advertised = undefined;
    if (info === undefined) {
      return;
    }
    mdns.removeLocalService(this.context, info).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'lan advertising stop failed: %{public}d', e.code);
    });
  }

  /**
   * 本机在局域网里的 IPv4 地址；不在 Wi-Fi 或有线网络上时为空字符串（蜂窝网络的地址别人连不上）。
   */
  lanAddress(): string {
    try {
      const net = connection.getDefaultNetSync();
      const bearers = connection.getNetCapabilitiesSync(net).bearerTypes;
      if (!bearers.includes(connection.NetBearType.BEARER_WIFI) && !bearers.includes(connection.NetBearType.BEARER_ETHERNET)) {
        return '';
      }
      for (const link of connection.getConnectionPropertiesSync(net).linkAddresses) {
        const address = link.address.address;
        if (address.length > 0 && !address.includes(':')) {
          return address;
        }
      }
    } catch (e) {
      hilog.warn(DOMAIN, TAG, 'lan address unavailable: %{public}d', (e as BusinessError).code);
    }
    return '';
  }

  /**
   * 开始共享屏幕后申请长时任务（录制类型，系统规定录屏退后台用它）：用户切到别的应用时画面与连接才不会被挂起。
   * 系统要求此时已经在采集，所以在用户允许共享之后调用。
   */
  startScreenShareTask(): void {
    const info: wantAgent.WantAgentInfo = {
      wants: [{ bundleName: this.context.abilityInfo.bundleName, abilityName: this.context.abilityInfo.name }],
      actionType: wantAgent.OperationType.START_ABILITY,
      requestCode: 0,
      actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
    };
    wantAgent.getWantAgent(info)
      .then((agent) => backgroundTaskManager.startBackgroundRunning(this.context, ['audioRecording'], agent))
      .then(() => {
        hilog.info(DOMAIN, TAG, 'screen share task started');
      })
      .catch((e: BusinessError) => {
        hilog.warn(DOMAIN, TAG, 'screen share task failed: %{public}d', e.code);
      });
  }

  stopScreenShareTask(): void {
    backgroundTaskManager.stopBackgroundRunning(this.context).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'screen share task stop failed: %{public}d', e.code);
    });
  }

  /**
   * “下载”里属于本应用的文件夹（文件传输，ADR-041）：用户在系统窗口里允许一次后一直能读写，系统的“文件管理”里也看得到。
   * 还没有允许过时为空字符串。
   */
  downloadFolder(): string {
    const path = `/storage/Users/currentUser/Download/${this.context.abilityInfo.bundleName}`;
    try {
      // 只看存不存在不够：重装之后文件夹还在，权限已经没有了。
      return fileIo.accessSync(path) && fileIo.listFileSync(path) !== undefined ? path : '';
    } catch (e) {
      return '';
    }
  }

  /** 请用户允许使用“下载”文件夹；完成后（不管允不允许）回调。 */
  requestDownloadFolder(onDone: () => void): void {
    const options = new picker.DocumentSaveOptions();
    options.pickerMode = picker.DocumentPickerMode.DOWNLOAD;
    new picker.DocumentViewPicker(this.context).save(options).then(() => onDone()).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'download folder refused: %{public}d', e.code);
      onDone();
    });
  }

  /** 用系统的文件选择器选文件，复制进应用的临时目录 [folder]；回调选中的数量，取消为 0。文件名不进日志。 */
  pickFiles(folder: string, onDone: (count: string) => void): void {
    new picker.DocumentViewPicker(this.context).select(new picker.DocumentSelectOptions()).then(async (uris: Array<string>) => {
      let copied = 0;
      for (const uri of uris) {
        const name = new fileUri.FileUri(uri).name;
        try {
          const source = fileIo.openSync(uri, fileIo.OpenMode.READ_ONLY);
          await fileIo.copyFile(source.fd, `${folder}/${name}`);
          fileIo.closeSync(source);
          copied += 1;
        } catch (e) {
          hilog.warn(DOMAIN, TAG, 'picked file copy failed: %{public}d', (e as BusinessError).code);
        }
      }
      onDone(copied.toString());
    }).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'file picker failed: %{public}d', e.code);
      onDone('0');
    });
  }

  /** 把对方复制的文本写进本机剪贴板（写不需要权限）。失败只记错误码，内容不进日志。 */
  writeClipboard(text: string): void {
    const data = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
    pasteboard.getSystemPasteboard().setData(data).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'clipboard write failed: %{public}d', e.code);
    });
  }

  /** 把对方复制的图片（PNG 或 JPEG 文件）写进本机剪贴板，随后删掉文件。 */
  writeClipboardImage(path: string): void {
    const source = image.createImageSource(path);
    source.createPixelMap().then((picture: image.PixelMap) => {
      const data = pasteboard.createData(pasteboard.MIMETYPE_PIXELMAP, picture);
      return pasteboard.getSystemPasteboard().setData(data).finally(() => picture.release());
    }).catch((e: BusinessError) => {
      hilog.warn(DOMAIN, TAG, 'clipboard image write failed: %{public}d', e.code);
    }).finally(() => {
      source.release();
      fileIo.unlink(path).catch((e: BusinessError) => {
        hilog.warn(DOMAIN, TAG, 'clipboard image cleanup failed: %{public}d', e.code);
      });
    });
  }
}
