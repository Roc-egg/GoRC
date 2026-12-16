# 原生第三方依赖

原生引擎的第三方依赖在 B3 批次以 git submodule 方式接入，固定到发布标签，升级需走 ADR 并更新根目录 `THIRD_PARTY_NOTICES.md`。

| 依赖 | 用途 | 许可证 | 计划版本 |
|---|---|---|---|
| [libdatachannel](https://github.com/paullouisageneau/libdatachannel) | WebRTC：ICE、DTLS-SRTP、SCTP 数据通道、RTP/RTCP | MPL-2.0 | v0.25.x |
| libjuice（libdatachannel 子模块） | ICE / STUN / TURN 客户端 | MPL-2.0 | 随 libdatachannel |
| usrsctp（libdatachannel 子模块） | SCTP over DTLS | BSD-3-Clause | 随 libdatachannel |
| libsrtp（libdatachannel 子模块） | SRTP | BSD-3-Clause | 随 libdatachannel |
| [OpenSSL](https://www.openssl.org/) | DTLS、密码学原语（Ed25519、P-256、HKDF、AES-GCM、Argon2id） | Apache-2.0 | 3.5 LTS |

以上许可证均与 AGPL-3.0 兼容（ADR-016）。引入新的原生依赖前，先在 `docs/07-decisions.md` 记录用途、许可证与替代方案。
