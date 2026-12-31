# 原生第三方依赖

原生引擎的第三方依赖以 git submodule（浅克隆）接入，固定到发布标签（B1），升级需走 ADR 并更新根目录 `THIRD_PARTY_NOTICES.md`。克隆仓库后执行 `git submodule update --init --recursive`。

| 依赖 | 用途 | 许可证 | 当前版本 |
|---|---|---|---|
| [libdatachannel](https://github.com/paullouisageneau/libdatachannel) | WebRTC：ICE、DTLS-SRTP、SCTP 数据通道、RTP/RTCP | MPL-2.0 | v0.25.0 |
| libjuice（libdatachannel 子模块） | ICE / STUN / TURN 客户端 | MPL-2.0 | 随 libdatachannel |
| usrsctp（libdatachannel 子模块） | SCTP over DTLS | BSD-3-Clause | 随 libdatachannel |
| libsrtp（libdatachannel 子模块） | SRTP | BSD-3-Clause | 随 libdatachannel |
| [OpenSSL](https://www.openssl.org/) | DTLS、密码学原语（Ed25519、P-256、HKDF、AES-GCM、Argon2id） | Apache-2.0 | 3.5.10（3.5 LTS） |
| [Opus](https://opus-codec.org/)（libopus） | 被控端声音的编解码（ADR-045） | BSD-3-Clause | v1.6.1 |

plog（MIT，头文件库）随 libdatachannel 编入。以上许可证均与 AGPL-3.0 兼容（ADR-016）。

构建选项（`native/CMakeLists.txt`）：只用 OpenSSL 后端；关闭 libdatachannel 的 WebSocket、示例与测试；第三方代码的告警不当作错误；
OpenSSL 关闭命令行工具、旧算法、动态加载与 QUIC（`tools/native/build.sh`）。引入新的原生依赖前，先在 `docs/07-decisions.md` 记录用途、许可证与替代方案。
