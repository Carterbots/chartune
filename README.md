# chartune 径音

> 城市是唱片，你是唱针。

chartune 是一套空间音乐创作和播放工具。空间乐谱把音频分轨和触发器关联到路线节点。Studio 可检查乐谱、模拟行走并导出 `.ctune` 包，Walk 可按地理位置播放。桌面端和移动端共用 libctune 音频引擎。

## 仓库模块

| 模块 | 已有实现 | 源码入口 |
| --- | --- | --- |
| [Studio](apps/studio-desktop/) | Qt 6 桌面原型，支持乐谱导入、路线与触发区预览、虚拟行人模拟、乐谱检查和 `.ctune` 导出。 | [启动代码](apps/studio-desktop/src/main.cpp)、[QML 主界面](apps/studio-desktop/qml/Main.qml) |
| [Walk Android](apps/walk-android/) 与 [Walk iOS](apps/walk-ios/) | 附近作品发现、离线包下载与播放、多人状态同步、Echo 录制和轻量路线创作。 | [Android：`MainActivity.kt`](apps/walk-android/src/main/java/com/chartune/walk/MainActivity.kt)、[iOS：`ChartuneWalkApp.swift`](apps/walk-ios/ChartuneWalkApp.swift) |
| [libctune](core/libctune/) | C++20 音频调度引擎，提供纯 C 接口、分轨解码、节拍量化、空间触发和离线 WAV 渲染。 | [C 接口：`ctune_api.h`](core/libctune/include/ctune_api.h)、[引擎测试](core/libctune/tests/) |
| [Server](server/) | Go API 和 WebSocket 同步服务，使用 PostGIS 进行地理查询、Redis 缓存天气并广播状态、S3 兼容存储和 CDN 分发资源。 | [API：`cmd/api`](server/cmd/api/)、[同步：`cmd/sync`](server/cmd/sync/)、[数据库迁移](server/migrations/) |

## 构建与发布

[**Build and release** 工作流](.github/workflows/build-release.yml)仅手动触发。打开仓库的 **Actions → Build and release → Run workflow** 可构建产物，也可显式选择发布 GitHub 预发行版。详见[构建与发布说明](docs/build-and-release.md)。

Walk iOS 的接入步骤见 [iOS 构建说明](apps/walk-ios/README.md)。

## 文档

- [开发规范](SPEC.md)列出仓库目录结构（第 3 节），并规定技术栈、坐标系、时间与距离单位以及跨语言接口。
- [产品愿景、市场与路线图](docs/product.md)保留原方案第 1、2、8、9 章。
- [空间乐谱格式](docs/ctune-format.md)保留第 3 章的空间锚定模式、包结构和 JSON 示例，并标注当前兼容范围。
- [产品架构与体验设计](docs/architecture.md)保留第 4–7 章的架构、功能矩阵、交互和治理设计。

### GitHub Pages

变更进入 `main` 后，在 GitHub 仓库中打开 **Settings → Pages**，选择 **Deploy from a branch**，将分支和目录分别设为 `main` 和 `/docs`，然后点击 **Save**。部署完成后的预期网址为 <https://carterbots.github.io/chartune/>。

[主页源码](docs/index.html)与项目文档都在 `docs/` 下。GitHub Pages 会发布整个目录，无需运行 **Build and release** 工作流。

## 许可证

本仓库采用 The Shop 发布的 [MIT + No Capture License（MITNC-1.1）](https://github.com/the-shop/mitnc/tree/v1.1)。NC 指 No Capture。未被排除的个人或实体可以依照许可证条款进行商业使用。完整条款见 [LICENSE](LICENSE)。第三方依赖仍遵循各自的许可证。
