# 手动构建与发布

[Build and release 工作流](../.github/workflows/build-release.yml)只接受 `workflow_dispatch`。推送代码、推送标签和提交拉取请求都不会触发 CI 构建。工作流合入默认分支后，GitHub 才会在 Actions 提供手动运行入口。仓库结构和模块入口见[根 README](../README.md)与 [SPEC.md 第 3 节](../SPEC.md#3-仓库目录结构按实际实现维护)。

构建产物中属于本仓库的代码遵循 [MITNC-1.1（MIT + No Capture）](../LICENSE)。再分发时须保留版权声明、完整许可证及相关权利声明。第三方依赖仍遵循各自的许可证。

## 本地开发与验证说明

本地构建和验证命令随各模块说明维护，避免在仓库总文档重复。请从[模块 README](../README.md#模块入口)进入 Studio、Android、libctune 与 Server 的依赖、构建和验证命令；iOS 接入见[iOS README](../apps/walk-ios/README.md)。本页后续列出 CI 工作流与实际发布产物。

本仓库没有已提交 iOS Xcode 工程。构建命令不覆盖端到端设备流程；平台地图、定位/后台音频及真实后端连通性需要在对应运行环境另外核验。触发摘要、权限撤销暂停、天气新鲜定位门控和 Echo 锚点目前均为源码实现状态；本地静态审查不能代替编译、设备权限变化、定位样本新鲜度或 WAV 导出验证。服务端集成还需要数据库、Redis、天气与对象存储配置。

## 构建产物

进入仓库的 **Actions → Build and release → Run workflow**，选择要构建的版本并保留 `publish` 未勾选。构建完成后，可在这次运行的 **Artifacts** 区域下载产物。

| 产物 | 用途 |
| --- | --- |
| `chartune-studio-linux-x86_64.tar.gz` | Linux x86-64 的 Studio，使用默认矢量画布，包含 Qt 运行库和 QML 模块。 |
| `chartune-libctune-linux-x86_64.tar.gz` | Linux x86-64 的 libctune 静态库和 C 头文件。 |
| `chartune-server-linux-x86_64.tar.gz` | Linux x86-64 的 API、Sync 服务及数据库迁移文件。 |
| `chartune-walk-android-debug.apk` | 使用调试签名的 Android APK，供开发和验证使用。 |

如需设置 Android 的后端地址或地图凭据，在仓库 **Settings → Secrets and variables → Actions → Variables** 中配置 `CHARTUNE_API_BASE_URL`、`CHARTUNE_SYNC_WS_URL` 和 `CHARTUNE_AMAP_API_KEY`。未提供时沿用 Gradle 中的默认值。APK 中的地图凭据可被读取，应使用限制了应用包名和证书指纹的客户端密钥。

Android 调试签名未固定。新构建若使用不同证书，Android 将拒绝覆盖安装已安装的版本。正式分发需要配置持久的发布签名。

当前仓库未提交 iOS 的 Xcode 项目。Walk iOS 的本地接入步骤见 [iOS 构建说明](../apps/walk-ios/README.md)。

## 发布 GitHub 预发行版

1. 在 GitHub 仓库中准备一个指向目标提交的 Git 标签。
2. 手动启动工作流，选择与标签指向同一提交的版本，勾选 `publish` 并在 `tag` 中填写现有标签名。
3. 所有构建成功后，工作流会在该标签下创建预发行版，并附带构建产物和 `SHA256SUMS` 校验清单。

发布步骤使用仓库的 GitHub Actions 令牌，需要仓库允许工作流写入 Releases。工作流不会覆盖已存在的 Release。
