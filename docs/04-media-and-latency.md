# 媒体、画质与延迟

文档状态：开发基线 v0.1（B0）
更新日期：2026-12-16
关键决策：ADR-003（原生数据面）、ADR-005（拥塞控制）、ADR-006（硬件 H.265/H.264）
代码：`core/media/.../QualityPolicy.kt`（画质策略）、`core/model/.../VideoCodec.kt`（编码协商）

## 1. 目标指标

“端到端延迟”定义为：被控端采集到一帧 → 该帧在主控端开始显示。物理上的“玻璃到玻璃”延迟还要加上两端显示器各自约半个刷新周期。

| 场景 | 分辨率 / 帧率 | 端到端延迟 P50 / P95 | 帧率稳定性 |
|---|---|---|---|
| 局域网有线 | 1080p60 | ≤ 25 ms / ≤ 40 ms | ≥ 58 fps |
| 局域网 Wi-Fi 5/6 | 1080p60 | ≤ 30 ms / ≤ 55 ms | ≥ 55 fps |
| 公网 P2P | 1080p60（带宽允许时） | 单向网络时延 + ≤ 30 ms / + ≤ 45 ms | ≥ 50 fps |
| 中继 | 自动档 | 单向网络时延 ×2 + ≤ 30 ms | — |
| 高刷局域网 | 1440p120 / 4K60（硬件支持时） | ≤ 25 ms / ≤ 40 ms | ≥ 115 / ≥ 58 fps |

## 2. 延迟预算（局域网 1080p60）

| 阶段 | P50 | P95 | 关键做法 |
|---|---|---|---|
| 采集（合成器出帧 → 引擎拿到 GPU 纹理） | 3 ms | 8 ms | 系统采集 API 零拷贝；变化驱动 |
| 颜色转换 + 编码 | 3 ms | 6 ms | GPU 转 NV12；硬件编码低延迟模式、无 B 帧 |
| 打包 + 节奏发送 + 局域网传输 | 2 ms | 5 ms | Pacer 5 ms 粒度，局域网不限速突发 |
| 组帧 + 解码 | 4 ms | 7 ms | 无抖动缓冲，整帧到齐立即解码 |
| 呈现（等待下一次刷新） | 8 ms | 14 ms | flip/mailbox 呈现，过期帧不排队 |
| **合计** | **20 ms** | **40 ms** | |

任何新功能都不得在上表路径上增加同步等待；需要额外处理（如超分、降噪）只能做成可关闭的选项。

## 3. 画质档位参数

### 3.1 码率模型

一级（分辨率 × 帧率）所需码率按“每像素每帧比特数（bpp）”估算：

```text
所需码率 = 宽 × 高 × 帧率 × bpp_编码 × 档位系数
bpp_编码：H.265 = 0.05，H.264 = 0.08（桌面内容经验值，B6 用实测数据校准）
可用预算 = clamp( min(估计带宽 × 0.9, 档位码率上限, 用户码率上限), 下限 300 kbps )
```

从档位阶梯的第一级开始，取第一个“所需码率 ≤ 可用预算”的级别；都不满足时取最后一级，由编码器在预算内提高量化参数。最终码率 = min(可用预算, 所选级别所需码率 × 饱和倍数)，避免在画质已饱和时堆码率、制造大帧排队。

### 3.2 档位表

| 参数 | 自动（默认） | 流畅 | 原画 |
|---|---|---|---|
| 基准分辨率 | 局域网：原始；公网：长边 ≤ 2560 | 长边 ≤ 1920 | 原始，永不缩放 |
| 码率上限 | 局域网 60 Mbps / 公网 40 Mbps | 20 Mbps | 80 Mbps |
| 档位系数 | 1.0 | 1.0 | 1.5（文字边缘更清晰） |
| 饱和倍数 | 3.0 | 2.0 | 4.0 |
| 目标帧率 F | min(被控端刷新率, 帧率上限, 主控端刷新率)，三档相同 | 同左 | 同左 |

### 3.3 降级阶梯（缩放比例相对基准分辨率）

| 级别 | 自动 | 流畅 | 原画 |
|---|---|---|---|
| 1 | 1.0 × F | 1.0 × F | 1.0 × F |
| 2 | 0.75 × F | 0.75 × F | 1.0 × min(F, 45) |
| 3 | 0.75 × min(F, 30) | 0.5 × F | 1.0 × min(F, 30) |
| 4 | 0.5 × min(F, 30) | 0.375 × F | 1.0 × min(F, 20) |
| 5 | 0.5 × min(F, 20) | 0.375 × min(F, 30) | 1.0 × min(F, 15) |
| 6 | 0.375 × min(F, 15) | 0.25 × min(F, 30) | 1.0 × min(F, 10) |

宽高四舍五入后取偶数（硬件编码器要求）；保持宽高比。H.264 还受 SDP 协商的 level 5.2 限制（36864 个宏块，即 4096×2304，长边 ≤ 4096）：引擎按长边上限缩放后若仍超出，再等比缩小到上限以内（`native/engine/src/video/frame_size.hpp`），5K 屏的“原画”实际为 4096×2304。

### 3.4 示例：被控端 1920×1080 @ 60 Hz，H.265，公网 P2P

| 估计带宽 | 自动 | 流畅 | 原画 |
|---|---|---|---|
| 50 Mbps | 1920×1080@60，18.7 Mbps | 1920×1080@60，12.4 Mbps | 1920×1080@60，37.3 Mbps |
| 8 Mbps | 1920×1080@60，7.2 Mbps | 1920×1080@60，7.2 Mbps | 1920×1080@45，7.2 Mbps |
| 4 Mbps | 1440×810@60，3.6 Mbps | 1440×810@60，3.6 Mbps | 1920×1080@20，3.6 Mbps |
| 1.5 Mbps | 960×540@30，1.35 Mbps | 720×404@60，1.35 Mbps | 1920×1080@10，1.35 Mbps（编码器提高 QP） |

### 3.5 画质控制器（防抖）

- 每 200 ms 用最新带宽估计调用 `QualityPolicy.decide`。
- **降级立即生效**；**升级**需要估计带宽连续 3 秒 ≥ 新级别所需码率的 115%。
- 只改码率不改分辨率/帧率时直接下发编码器；改分辨率需要重建编码器并发送 IDR，因此两次分辨率变化间隔至少 5 秒（降级紧急情况除外：估计带宽低于当前所需码率的 50%）。
- 用户切换档位时立即按新档位计算，不受防抖限制。

### 3.6 带宽估计接入前（ADR-023）

主路径阶段还没有拥塞控制（§4，B6），画质档位先按“假定网络”生效，B6 再换成真实的带宽估计与 §3.5 的控制器：

- 流程：主控端在 `gorc-control` 打开时与用户切换档位时发 `quality`（docs/03 §9.2）；被控端用 `QualityPolicy.decide` 按档位、链路类型、推流状态（显示器原始尺寸与刷新率）和主控端 `caps` 里的屏幕刷新率算出目标，经 `gorc_video_sender_set_target` 下发引擎（只改码率时直接改编码器；改尺寸或帧率时重建编码器并出 IDR），再回 `video-state`。被控端每 2 秒复核一次，显示器分辨率变化后按新尺寸重算。
- 假定网络（`core:media` 的 `AssumedNetwork`）：局域网 30 Mbps、P2P 6 Mbps、中继 4 Mbps。局域网取 30 Mbps：5 GHz Wi-Fi 也留有余量，同时让“自动”在局域网保持 2880×1800 这类高分屏的原始分辨率；P2P 与中继与 §4 第 7 条的起始码率相同。
- 编码偏好暂不生效：引擎只实现了 H.264（§9），H.265 随 Spike S2/S5 接入后按 `CodecNegotiation` 选择。

示例（被控端 2880×1800 @ 60 Hz，H.264，帧率上限 60，由测试锁定）：

| 链路 | 自动 | 流畅 | 原画 |
|---|---|---|---|
| 局域网（预算 27 Mbps） | 2880×1800@60，27 Mbps | 1920×1200@60，20 Mbps | 2880×1800@30，27 Mbps |

## 4. 带宽估计与拥塞控制（引擎 `cc/`）

1. **TWCC 反馈**：每个 RTP 包（视频、重传、探测填充）带 transport-wide 序号扩展；接收端每 50 ms（或累计 100 个包）回一次 transport-cc 反馈，含每包到达时间（250 µs 精度）。浏览器主控端原生支持。
2. **延迟估计**：按 5 ms 发送间隔分组，计算组间到达时延变化，用趋势线滤波（窗口 20 组）得到延迟梯度；自适应阈值判断过载 / 正常 / 欠载。
3. **码率控制（AIMD）**：过载 → 目标码率 = 0.85 × 实测接收码率；正常 → 每秒乘性增长 8%（接近上次过载点时改为加性增长）；欠载 → 保持。
4. **丢包估计**：丢包率 < 2% 允许增长；2%–10% 保持；> 10% 时码率 × (1 − 0.5 × 丢包率)。
5. **最终估计** = min(延迟估计, 丢包估计)，限制在 [300 kbps, 档位码率上限]，每 200 ms 回调 Kotlin。
6. **Pacer**：按目标码率的 1.5 倍匀速发送，5 ms 粒度；局域网（RTT < 5 ms 且无过载）放开为 4 倍，减少大帧的发送时长。
7. **起始码率与探测**：局域网 20 Mbps、P2P 6 Mbps、中继 4 Mbps 起步；建链后与大幅降速恢复后，用填充包做指数探测（起始码率的 3 倍、6 倍），快速逼近真实容量。

## 5. 编码器配置

通用原则：

| 项 | 设置 | 原因 |
|---|---|---|
| 码控 | CBR 或低延迟 VBR，最大码率 = 目标码率 | 码率可预测，不因突发大帧排队 |
| VBV 缓冲 | ≈ 1 帧时长的数据量（目标码率 / 帧率） | 单帧大小不超过一帧发送时间 |
| B 帧 | 0 | B 帧必然增加至少一帧延迟 |
| GOP | 无限长，只在开始、分辨率变化和收到 PLI 时出 IDR | 避免周期性 IDR 码率尖峰 |
| 帧内刷新 | 支持时开启，周期约 0.5 秒 | 丢包后渐进恢复，没有 IDR 尖峰 |
| 参考帧 | 1 帧（V1.x 评估长期参考帧 LTR） | 简化丢包恢复 |
| Profile | H.265 Main（8 bit 4:2:0）；H.264 High，回退 Constrained Baseline | 硬件普遍支持 |
| 参数集 | 每个 IDR 前重复 VPS/SPS/PPS | 接收端随时可从 IDR 起播 |

平台关键参数（以各 SDK 实际键名为准）：

| 平台 | 编码器 | 解码器 |
|---|---|---|
| Android（AMediaCodec） | `priority=0`（实时）、`latency=1`、`max-bframes=0`、`intra-refresh-period`、`prepend-sps-pps-to-idr-frames=1`、`bitrate-mode=CBR`；按厂商附加低延迟键 | `low-latency=1`（API 30+）、`priority=0`、高通 `vendor.qti-ext-dec-low-latency.enable`、输出直达 Surface（主控端已实现） |
| Apple（VideoToolbox） | `RealTime=true`、`AllowFrameReordering=false`、`MaxKeyFrameInterval` 极大、`ExpectedFrameRate`、`AverageBitRate` + `DataRateLimits`；H.264 使用 `EnableLowLatencyRateControl` | `AVSampleBufferDisplayLayer` + `DisplayImmediately` 附件；或 `VTDecompressionSession` 实时模式 |
| Windows（Media Foundation） | `CODECAPI_AVLowLatencyMode=TRUE`、`AVEncCommonRateControlMode=CBR`、`AVEncMPVDefaultBPictureCount=0`、按需 `AVEncVideoForceKeyFrame`；D3D11 纹理输入（ADR-023 P4 先用系统同步 MFT、系统内存 NV12 输入，硬件 MFT 后续接入） | D3D11 视频解码（DXVA），`AVLowLatencyMode=TRUE`（P4 先用系统同步解码 MFT 输出系统内存 NV12） |
| HarmonyOS（OH_AVCodec） | （被控端 V1.0 后，ADR-021）码控模式 CBR、关键帧间隔 −1（仅按需）、低延迟开关、Surface 输入 | Surface 输出到 XComponent、低延迟开关 |

## 6. 抗丢包与恢复

1. **NACK**（已实现，`native/engine/src/rtp/frame_assembler.hpp`）：接收端按序号排好包，一帧到齐才交给解码器；发现缺口立即请求重传，没补上就隔约 1.5 个往返再请求（往返时间由“请求 → 重传到达”测得）。发送端从 2048 个包的缓存里重传（27 Mbps 时约 0.7 秒）。先用原 SSRC 直接重传；独立 SSRC 的 RTX（RFC 4588）只影响丢包统计的准确性，随拥塞控制（§4）一起接入。
2. **丢帧与冻结**（已实现）：缺口在截止时间（2 个帧间隔 + 2.5 个往返 + 20 ms，限制在 60–500 ms）内仍补不齐就放弃，丢掉直到下一个关键帧之前的所有帧，画面停在最后一个完整帧（不显示花屏）。截止时间够重传两次：放弃的代价是一个完整的关键帧加一个往返，多等一次重传通常更快。整帧丢失时解码器不会报错，只会继续解出花屏，所以必须由序号缺口发现。
3. **关键帧请求**：放弃后立即发 PLI，关键帧一直不来就每 300 ms 再请求；发送端优先重新开始帧内刷新周期，不支持时发 IDR；两次 IDR 间隔至少 300 ms。
4. **V1.x**：长期参考帧（接收端确认后作为恢复参考，避免 IDR）、FlexFEC（高 RTT 链路）。

## 7. 采集

- **变化驱动**：画面静止时不编码新帧，只每秒发 1 帧保活；有变化时按目标帧率采集。DXGI 用脏矩形、ScreenCaptureKit 用帧状态（`SCFrameStatus.idle`）判断。
- **静止细化（V1.x）**：画面静止 300 ms 后，以更低 QP 再编码一帧，提升静态文字清晰度。
- **光标分离**：主控端本地绘制被控端的光标，指针移动不必等一个往返加编解码才在画面上看到。
  - 协商：被控端先把光标画进画面（主控端可能是不会画光标的旧版本）；主控端在 `caps.drawsCursor` 声明自己绘制后，被控端用 `gorc_video_sender_show_cursor` 关掉（macOS 经 `updateConfiguration` 改 `showsCursor`，Windows 不再用 GDI 画），并开始约 60 次/秒读取光标（`gorc_cursor_get_state`），位置变化经 `gorc-cursor`、新形状经 `gorc-aux` 发送（docs/03 §9.3、§9.4）。
  - 被控端读取：macOS 位置取 `CGEventCreate(NULL)` 的位置，形状取 `NSCursor.currentSystemCursor`（AppKit，在主线程上读，每秒最多 20 次，按显示器像素密度画成预乘 RGBA）；Windows 用 `GetCursorInfo`，形状在句柄变化时经 `GetIconInfo` 转换，单色光标的“反色”像素画成黑色并描白边。动画光标只取第一帧。
  - 主控端绘制：桌面只在操控时绘制——把画面上本机指针的形状换成远端形状（本机指针就是远端指针，位置零延迟），隐藏时换成透明光标；仅查看时不声明 `drawsCursor`，由被控端画进画面。移动端（B8）总是绘制，在画面上按远端位置叠加。
  - 已知限制：macOS 被控端读不到“打字时系统临时隐藏光标”的状态，光标照常显示。
- **颜色**：GPU 着色器把 BGRA 转为 NV12，BT.709 limited range；V1 不支持 HDR（HDR 屏幕按 SDR 色调映射）。
- **多显示器**：V1 一次只传一块显示器，切换时重建采集与编码并发 IDR。被控端在 `gorc-control` 打开时与显示器变化（插拔、改分辨率，每 2 秒复查）时发 `displays`；主控端选中后发 `select-display`，被控端改采集的显示器（`gorc_video_sender_select_display`）并把输入坐标映射到它（`gorc_input_set_display`），再按新显示器的原始尺寸重算画质目标（§3.6）。所看的显示器被拔掉时退回主显示器。
  - macOS：`SCStream` 的 `updateContentFilter` 与 `updateConfiguration` 换显示器与输出尺寸，完成后下一帧编为关键帧；显示器 id 为 `CGDirectDisplayID`，名称取 `NSScreen.localizedName`。
  - Windows：采集线程重开桌面复制，选 `\\.\DISPLAYn` 对应的输出，显示器 id 即 n；名称取显示器的友好名（`DisplayConfigGetDeviceInfo`）。输入用 `MOUSEEVENTF_VIRTUALDESK` 把坐标映射到该显示器在虚拟桌面上的区域。
- **帧率控制**：采集按显示器刷新率触发，按目标帧率均匀抽帧。

## 8. 接收与呈现

- **不设抖动缓冲**：一帧的所有包到齐即送解码。
- 解码器积压时：所有帧都必须解码（P 帧依赖链），但只呈现最新一帧。
- 呈现：Windows flip-model 交换链 + 可等待对象；macOS/iOS `CAMetalLayer`（`displaySyncEnabled` 可切换）或 `AVSampleBufferDisplayLayer`；Android/鸿蒙直接解码到 Surface。桌面端提供“极低延迟（可能撕裂）”选项关闭垂直同步。
- 浏览器：`RTCRtpReceiver.jitterBufferTarget = 0`，发送端附加 `playout-delay`（min = max = 0）。

## 9. 编码协商与 SDP

- 编码选择：`CodecNegotiation.select(偏好, 被控端编码能力, 主控端解码能力)`，能力来自 `caps` 控制消息（硬件检测结果）。
- 主控端 offer 只列出可解码的格式，按偏好排序；被控端 answer 只保留选中的一种。
- H.265：`a=rtpmap:<pt> H265/90000`，`a=fmtp:<pt> profile-id=1;tier-flag=0;level-id=<按分辨率>;tx-mode=SRST`
- H.264：`a=fmtp:<pt> level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640034`（回退 `42e034`）
- `a=rtcp-fb`：`nack`、`nack pli`、`ccm fir`、`transport-cc`
- `a=extmap`：`transport-wide-cc-02`、`abs-capture-time`、`playout-delay`。已实现 `abs-capture-time`（主控端 offer 用 id 4，被控端 answer 沿用）：值填被控端引擎单调时钟的采集时刻（NTP 64 位格式的秒与小数，不是墙上时钟），只在 GoRC 两端之间使用，偏差由 clock-ping 求出（docs/03 §9.2）。libdatachannel 只负责写，主控端在接收链上组帧之前自己读出扩展、按 RTP 时间戳对上帧。
- 重传：RTX（`apt=`），`BUNDLE` + `rtcp-mux`

## 10. 音频（V1.x）

Opus 48 kHz 立体声，10 ms 帧，带内 FEC，目标 96 kbps。采集：Windows WASAPI 环回、macOS ScreenCaptureKit 音频（13+）、Android AudioPlaybackCapture（10+）。音频与视频不做唇音同步等待，各自尽快播放。

## 11. 统计与诊断

引擎每秒汇总一次（`gorc_peer_get_stats`），主控端统计浮层与诊断日志使用：

| 字段 | 说明 |
|---|---|
| path、localCandidateType、remoteCandidateType | 链路类型与候选类型 |
| rttMs、lossRate、availableKbps | 网络状况与带宽估计 |
| codec、hardware、width、height | 当前编码与是否硬件 |
| captureFps、encodeFps、receiveFps、decodeFps、renderFps | 各环节帧率，定位瓶颈 |
| encodeMs、decodeMs（P50/P95） | 编解码耗时 |
| e2eLatencyMs（P50/P95） | 由 `abs-capture-time` 与时钟对齐（docs/03 §9.2）估算：已实现，见下 |
| bitrateKbps、framesDropped、nackCount、pliCount、keyframes | 码率与恢复事件 |

## 12. 测试方法

### 12.1 延迟测量

- **精确法**（验收用）：两台设备屏幕并排，被控端运行毫秒计时器，240 fps 高速摄像机同时拍摄两块屏幕，逐帧读出差值；每个场景采样 ≥ 200 次。
- **自动法**（CI / 回归用）：引擎内部用 `abs-capture-time` + 时钟对齐计算采集到呈现的延迟，输出 P50/P95；与精确法定期校准。
  - 已实现：主控端在每帧解码并交给显示时（macOS 同步解码后送进显示图层，Windows 交换链 Present 之后）记下“本机时刻 − 采集时刻”，引擎给出最近 2 秒的 P50/P95（`gorc_video_get_latency`），会话层加上时钟偏差得出延迟（`PeerLink.latency()`），工具栏“统计”显示“延迟 P50（P95）· 往返”。
  - 采集时刻：macOS 为 ScreenCaptureKit 交来缓冲的时刻（`CACurrentMediaTime`），Windows 为桌面复制取到新画面后编码的时刻；不含显示器扫描输出与合成器的一帧左右，所以比精确法略小。
  - 引擎测试（peer_test）在同一进程里两端时钟相同，直接检查合成画面的“采集到呈现”在 0–2 秒之间。

### 12.2 网络损伤场景

用 Linux `tc netem` 或 macOS Network Link Conditioner：

| 场景 | 带宽 | RTT | 丢包 | 抖动 | 通过标准 |
|---|---|---|---|---|---|
| 局域网 | 1 Gbps | 1 ms | 0 | 0 | §1 指标 |
| 家庭宽带 | 50 Mbps | 30 ms | 0.1% | 5 ms | 1080p60 稳定 |
| 4G | 20 Mbps | 50 ms | 1% | 15 ms | 无持续冻结 > 500 ms |
| 弱网 | 3 Mbps | 120 ms | 3% | 30 ms | 可操作，流畅档 ≥ 30 fps |
| 带宽骤降 | 50 → 5 Mbps | 30 ms | 0 | 0 | 1 秒内收敛，无累积延迟 |
| 突发丢包 | 20 Mbps | 40 ms | 每 10 秒连续丢 200 ms | — | 恢复时间 < 1 秒 |

引擎测试 `loss_test`（macOS 主机）在两端之间插一个本机 UDP 代理模拟 20 ms 往返，2026-12-22 的结果：乱序 2%、丢包 2%、每 2 秒连续丢 200 ms 三种情况都由重传全部补齐，没有额外的关键帧，最长停顿分别约 45、72、245 ms。接入重传之前，丢包 2% 会少解 2% 的帧且不请求关键帧，花屏一直持续。带宽受限的场景随 §4 验证。

“无累积延迟”指带宽骤降后，端到端延迟在 2 秒内回到骤降前的 1.5 倍以内。
