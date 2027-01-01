# chartune 径音

> 城市是唱片，你是唱针。

chartune 是空间音乐创作与播放工具。Studio 编辑和检查空间乐谱并导出 `.ctune` 包；Walk 客户端发现作品、下载离线包并按位置播放；桌面端和移动端通过 libctune 的纯 C 接口共享 C++20 引擎。

## 模块入口

| 模块 | 职责与入口 | 模块说明 |
| --- | --- | --- |
| Studio | Qt 6/QML 桌面创作原型；[`src/main.cpp`](apps/studio-desktop/src/main.cpp) 是启动入口，`qml/Main.qml` 为主界面。 | [Studio README](apps/studio-desktop/README.md) |
| Walk Android | Kotlin/Compose 客户端；[`MainActivity.kt`](apps/walk-android/src/main/java/com/chartune/walk/MainActivity.kt) 是入口，`src/main/cpp/jni_bridge.c` 桥接 libctune。 | [Android README](apps/walk-android/README.md) |
| Walk iOS | SwiftUI 客户端；[`ChartuneWalkApp.swift`](apps/walk-ios/ChartuneWalkApp.swift) 是入口，EngineBridge 通过纯 C API 接入引擎。提供 [`project.yml`](apps/walk-ios/project.yml) 以生成 Xcode 工程；引擎 XCFramework 需在本地准备。 | [iOS README](apps/walk-ios/README.md) |
| libctune | C++20 空间音频核心，公开接口为 [`ctune_api.h`](core/libctune/include/ctune_api.h)。 | [libctune README](core/libctune/README.md) |
| Server | Go HTTP API 与独立 WebSocket Sync 服务；入口位于 `cmd/api/` 和 `cmd/sync/`。 | [Server README](server/README.md) |

真实目录树和模块边界见 [SPEC.md 第 3 节](SPEC.md#3-仓库目录结构按实际实现维护)。实现现状与规范目标不同时，应以源码和实际构建配置为准，不把规范目标误写成已实现功能。双端当前结束页会展示本机最多 64 条实际音乐触发摘要；Walk 还提供可选偏航路线提示，并要求 Echo 行走锚点使用新鲜行走定位。上述均为源码接通状态，不表示设备、音频、权限或端到端流程已验证；路线图也不包含离线街道导航。详细实现边界见 [TODO](TODO.md) 与平台 README。

## 文档导航

- [SPEC.md](SPEC.md)：技术约束、仓库结构（第 3 节）及跨端数据契约。
- [产品愿景、市场与路线图](docs/product.md)
- [产品架构与体验设计](docs/architecture.md)
- [空间乐谱与 `.ctune` 兼容格式](docs/ctune-format.md)
- [在 Studio 创建并导出单人样例《光径》](apps/studio-desktop/README.md#单人样例光径)
- [功能待办与已知缺口](TODO.md)
- [手动构建与发布及本地验证命令](docs/build-and-release.md)
- [Walk iOS 本地 Xcode 接入](apps/walk-ios/README.md)
- [更新日志](CHANGELOG.md)

## 版本与发布

当前版本为 **v0.2.0**（2027-01-01，预发行），是 chartune 的第一个公开预发行版：Studio 创作与导出、Walk 双端离线行走播放、Echo 与轻量 UGC、Server 与 Sync 已在源码层面接通。变化与已知限制见[更新日志](CHANGELOG.md)；预发行版产物（Linux Studio、libctune、Server 与 Android 调试 APK）由手动工作流在全部构建成功后附在 [GitHub Releases](https://github.com/Carterbots/chartune/releases) 的对应标签下，附 `SHA256SUMS` 校验清单。Walk iOS 需按其 README 在本地生成 Xcode 工程与引擎 XCFramework，不在预发行版产物内。

### GitHub Pages

在 GitHub 仓库 **Settings → Pages** 选择 **Deploy from a branch**，分支设为 `main`、目录设为 `/docs` 并保存。`docs/index.html` 是主页源码，Pages 发布整个 `docs/` 目录；无需运行构建发布工作流。

## 许可证

本仓库采用 The Shop 发布的 [MIT + No Capture License（MITNC-1.1）](https://github.com/the-shop/mitnc/tree/v1.1)。完整条款见 [LICENSE](LICENSE)；第三方依赖遵循各自许可证。
