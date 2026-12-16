# 参与贡献

感谢你愿意改进 Go远程！提交前请阅读：

1. [docs/05-engineering-standards.md](docs/05-engineering-standards.md)：代码、日志、安全、测试、Git 规范。
2. [docs/07-decisions.md](docs/07-decisions.md)：已经做出的架构决策；想推翻某个决策请先开 Issue 讨论并提交新的 ADR。
3. 涉及协议、密码学、权限的改动，请在 PR 标题加 `[安全]`。

## 本地检查

```bash
./gradlew spotlessApply                 # 格式化
./gradlew jvmTest :server:test          # 共享逻辑与服务端测试
./gradlew :androidApp:assembleDebug     # Android
./gradlew :desktopApp:run               # 桌面
```

## 许可

本项目以 AGPL-3.0-only 发布，不签贡献者许可协议（CLA）：提交 PR 即表示你同意以 AGPL-3.0-only 授权你的贡献（ADR-016）。
