# chartune Walk（Android）

Kotlin / Jetpack Compose 单模块客户端。定位、天气和多人状态驱动共享的 C++20 `libctune`，并提供作品发现、离线播放、Echo 和轻量 UGC。

## 入口与分层

Kotlin 源码统一位于 [`src/main/java/com/chartune/walk/`](src/main/java/com/chartune/walk/)。

| 源码 | 职责 |
| --- | --- |
| `MainActivity.kt` | 应用入口、权限申请、发现/准备页面、地图组件和弹层切换。 |
| `WalkViewModel.kt` | `DISCOVER` → `PREPARE` → `WALKING` → `FINISHED` 状态与服务协作。 |
| `WalkHistory.kt` | 版本化、限量的私有行走摘要 JSON 存储；不写入定位点或环境样本。 |
| `WalkPresentation.kt`、`WalkOverlay.kt`、`WalkTheme.kt` | 行走与完走页面、弹层容器、共享视觉 token 与控件。 |
| `Models.kt` | WGS-84 坐标、天气、播放、同伴与目录数据模型。 |
| `MapAdapter.kt` | 国内高德、海外 MapLibre 的地图渲染及坐标转换边界。 |
| `LocationTracker.kt`、`WalkForegroundService.kt` | 定位采集、行走前台服务及通知。 |
| `NativeEngine.kt` | Kotlin 侧的原生引擎接口，含停止后有界事件重放 WAV bounce。 |
| `SceneClient.kt`、`WeatherClient.kt`、`SyncClient.kt` | 目录/离线包（含本地 `.ctune` 导入）、天气代理和 WebSocket 同步。 |
| `Echo*.kt` | 回声模型、录制、回放、上传与列表。 |
| `UGC*.kt` | 模板、路线/标记采集、草稿、试听与提交。 |

原生桥接见 [`src/main/cpp/`](src/main/cpp/)：Kotlin `NativeEngine` → C JNI → [`ctune_api.h`](../../core/libctune/include/ctune_api.h) → 共享引擎。Android 使用 Oboe 音频设备后端。

## 工程与配置

- 入口为本目录的 `settings.gradle.kts` 和 `build.gradle.kts`，不是仓库根目录；未提交 Gradle Wrapper。
- 工具链：JDK 17，Android Gradle Plugin 8.7.3，Kotlin 2.0.21，Android SDK 35（最低 API 26），NDK 27.0.12077973，CMake 3.22.1。当前手动工作流使用 Gradle 8.10.2。
- 目标 ABI：`arm64-v8a`、`armeabi-v7a`、`x86_64`。
- `AndroidManifest.xml` 声明网络、定位、麦克风、通知和前台服务能力。实际使用受 Android 版本、应用权限及系统后台限制影响；高德地图还需用户同意隐私政策。

| Gradle 属性 | 用途 |
| --- | --- |
| `chartune.apiBaseUrl` | REST API 的 HTTPS 基础地址。 |
| `chartune.syncWsUrl` | 包含 `/ws/sync` 的完整 WSS 地址。 |
| `chartune.amapApiKey` | 高德地图客户端密钥，按包名与签名证书限制使用范围。 |

默认后端地址为 `.example` 占位值，无法作为现成服务使用。不要把真实令牌或服务端密钥写进源码。构建流程及 Actions 变量见[构建与发布说明](../../docs/build-and-release.md)。运行时的身份信息与服务端权限规则见[服务端说明](../../server/README.md)。

## 本地构建

仓库未提交 Gradle Wrapper。安装 JDK 17、Gradle 8.10.2、Android SDK 35、NDK 27.0.12077973 和 CMake 3.22.1 后，从仓库根目录构建 Debug APK：

```sh
gradle -p apps/walk-android assembleDebug
```

可通过 `-Pchartune.apiBaseUrl=...`、`-Pchartune.syncWsUrl=...` 和 `-Pchartune.amapApiKey=...` 覆盖默认 Gradle 属性。

## 联调边界

- **作品播放**：附近目录与本地离线作品合并展示。发现页可从系统文件选择器导入 `.ctune`；文件先复制到临时私有目录，再由共享 `ctune_load_package` 校验 checksum、结构并解码全部分轨，成功后将包和离线索引通过一次目录重命名同时发布，再进入现有准备/播放流程。拒绝空文件、超过 1 GiB 的包和无有效路线节点的作品；导入不需要网络，也不上传文件。离线资源位于应用私有目录；不要向引擎传网络 URL。
- **地图与环境**：业务层使用 WGS-84，只有地图适配层处理国内显示偏移；天气由自有后端代理。启动时 15 秒内的实时定位、新定位和异步天气更新都走同一条环境提交路径：同一份状态送入引擎并记录，事件偏移取提交时的 `elapsedRealtime()` 相对行走开始的差值，同一毫秒按提交顺序重放。系统缓存只用于界面，行进方向未知时向引擎传 `-1`。恢复只接受采样时间晚于恢复时刻的新定位。定位的 UTC 时间仍交给引擎供 SunCalc 使用，不参与 Android 事件排序。
- **路线顺序** 本地导入和下载时，可验证的有向单链按从起点到终点的顺序写入预览索引。打开旧缓存时，从刚解包的乐谱修正本次预览。完走判定使用同一顺序，保留起终点并稀疏化中间检查点。
- **多人同步**：WebSocket 传递 `peer_state`，失效或断开时清除同伴状态；连接状态不等同于同伴位置仍有效。
- **行走历史**：主动结束时保存开始/结束 UTC 标签、单调时钟测得的用时（`duration_ms`）、作品标题与 ID、距离、完走/提前结束/未验证结果，以及实际提交给引擎的环境事件总数（`event_count`）。新记录另存实际观察到的重放事件总数（`replay_event_count`，含环境、同伴更新/清除、主增益变化和暂停/继续）；旧记录无此字段，结束页明确标为旧环境事件计数，不误称为完整重放数。应用启动时读取，结束页显示已保留的记录与完走次数；默认列出最近 3 条，可展开查看最多 50 条。不会恢复未结束的行走、原始事件或上次结束页；系统杀进程后不会伪装恢复原有乐谱时钟。
- **逐条删除历史**。结束页可按作品和开始时间核对记录，点击「删除」并确认后，仅移除该条本机摘要。成功后刷新列表与完走次数，失败时在原记录旁提示。删除本次摘要不会清除结束页的重放事件或分享链接，正在生成的 WAV 会继续生成。删除或淘汰摘要均不会删除系统媒体库（MediaStore）中的 WAV。
- **历史存储与隐私**。`noBackupFilesDir/walk-history.json` 继续使用版本 1 JSON。旧版和无版本记录缺失有效 `duration_ms` 时，仅为历史显示回退到起止 UTC 差（最小为 0）。保存、删除和导出回写共用串行锁，在锁内重新读取文件，写入同目录临时文件并同步后原子替换。遇到未知版本、文件损坏或不支持原子移动时保留原文件并报错。读取时可跳过坏行展示其余记录，若有坏行、重复 ID 或记录数超限，则拒绝用部分数据覆盖原文件。
- **WAV 引用**。历史不存定位坐标、路线轨迹、同伴位置或原始环境样本。成功导出后仅按 ID 更新仍在历史中的摘要，且只保存符合本地 MediaStore 音频项格式的 URI。导出晚于删除完成时不会重建记录。历史只标记曾导出，不校验该项是否仍存在，也不提供历史 WAV 重放或分享入口。
- **暂停 / 继续**：行走页和锁屏前台服务通知均可暂停/继续；通知操作会回到应用并调用同一状态机。音频焦点短暂丢失时记为暂停，系统恢复焦点且用户未手动暂停时尝试续播；永久丢失和手动暂停不自动续播。行走页可暂停、继续或在暂停中结束。`ctune_pause` 停止音频设备并冻结乐谱，`ctune_start` 成功后才记录继续。暂停期间不播放 Echo，不向引擎提交环境或同伴位置，不累计距离或完走证据。暂停和结束时停止定位，继续或返回发现页时重新申请定位更新。暂停期间同步连接可保留。继续后用新定位重新建立距离和驻足判断的起点。同伴消息按接收阶段和对方的 UTC 采样时间过滤，设备时钟偏差会影响新旧判断。历史 `duration_ms` 与 WAV 长度沿用单调时钟总时长，包含暂停时段；UTC 开始/结束标签不变。
- **WAV 导出边界**：结束页将环境、同伴更新/清除、主增益及 pause/resume 事件按提交顺序和单调偏移重放，生成 16-bit WAV 保存到系统音乐媒体库，再通过 Android share sheet 分享 URI。暂停片段保持等长静音，不推进乐谱。行走超过 30 分钟、重放事件超过 4096 条、同一音频帧同类环境/同伴事件超过各自原生队列容量，或输出超出 WAV 格式容量时，结束页会显示原因并禁用导出，不生成截短文件。若最后事件与结束同毫秒，WAV 会多渲染 1 毫秒以包含该事件；若因此超过 30 分钟，也会拒绝导出。此调整不改变历史用时。bounce 在停止后重置乐谱时钟、触发状态与分轨位置；导出失败会尝试删除目标媒体项，取消协程不会中断已经进入同步 C API 的 bounce。导出重放 Echo 造成的主增益变化及暂停/继续状态，但不包含 Echo 音频，不是原始录音。
- **Echo 与 UGC**：行走时距上次成功查询的中心约 500 米才刷新附近 Echo 列表，失败后至少等 30 秒再随定位重试，仍按当前位置执行近距离自动播放；暂停时取消待处理查询并清除旧附近列表，恢复后从新定位继续发现。录音/语音标记需要麦克风权限。需鉴权的上传操作使用运行时提供的 JWT；UGC 上传草稿 JSON 不等同于公开发布 `.ctune` 作品。
- **验证范围**：仓库当前没有 Android 专用单元测试或仪器测试源集；不要将 Debug APK 构建结果等同于设备验证。
