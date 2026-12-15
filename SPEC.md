# chartune（径音）工程规范

每次开发前先读本文。只改任务明确授权的文件；涉及跨模块变更时，先确认接口，再改实现。不得自行引入技术栈以外的框架或新目录。

[定位代码](#3-仓库边界与契约入口) · [共用约束](#4-全局数据与线程契约) · [模块验收](#5-模块契约与验收) · [已知差异](#56-已知契约差异待修复) · [验证命令](#6-开发与验证流程)

## 1. 系统职责与规范范围

Studio 把路线、天气和时间条件编排为乐谱。Walk 采集环境快照，由 `libctune` 在本地调度、混音。Server 提供场景检索、天气、资源访问和行走统计；Sync 只转发房间状态，不传输音频流。

| 要回答的问题 | 依据 |
| --- | --- |
| 产品打算做什么？ | [README.md](README.md) 是产品方案和格式草案。备选技术和规划功能不代表已获准使用或已经实现。 |
| 改完必须满足什么？ | 第 2、4、5 节规定技术栈、跨端约束和验收条件。示例只演示数据形态，不在本文另维护一份公共头文件或完整路由表。 |
| 现在能做什么？ | 沿第 3 节同时核对生产方、消费方及测试。若与规范不符，按第 5.6 节记录影响，不把现状改写成要求，也不在无关任务中顺带修复。 |

## 2. 锁定技术栈

| 模块 | 技术栈 | 边界 |
| --- | --- | --- |
| `libctune` | C++20、CMake 3.22+、自研调度器、miniaudio；Android 输出用 Oboe | 只公开 C99 API。不含 UI、网络或地图逻辑；平台音频设备代码仅放在 `src/audio/`，调度和天文计算保持平台无关。 |
| Studio | C++20、CMake、Qt 6.5+（Qt Quick/QML）、MapLibre Native | 直接包含 `ctune_api.h`。默认使用内置画布；`CTUNE_STUDIO_WITH_MAPLIBRE` 是构建选项，不代表已切换运行时渲染器。 |
| Walk iOS | Swift 5.10+、SwiftUI、Swift Bridging Header | 由 `EngineBridge` 管理引擎。仅地图封装可使用 UIKit。 |
| Walk Android | Kotlin、Jetpack Compose、JNI（C99） | 由 `NativeEngine` 经 JNI 调用 C API，禁止 XML 布局。现有 OkHttp 限用于同步及 Echo/UGC 网络请求。 |
| 地图 | 海外目标为 MapLibre + OSM；中国大陆移动端 iOS 用 Apple MapKit，Android 用高德地图 SDK | 业务层只依赖 `MapAdapter`。当前 [iOS 海外适配器](apps/walk-ios/MapAdapter.swift) 用 SwiftUI 画布绘制路线，[Android 适配器](apps/walk-android/src/main/java/com/chartune/walk/MapAdapter.kt) 接入两个 SDK。坐标转换见 4.1。 |
| Server | Go 1.22+、chi、pgx、PostgreSQL 16 + PostGIS、Redis、S3 兼容存储、CDN | 使用参数化显式 SQL 或 `sqlc`，禁止重型 ORM。存储与缓存沿用 AWS SDK for Go v2 和 `go-redis/v9`。 |
| Sync | Go 1.22+、`nhooyr.io/websocket`、Redis Pub/Sub、JSON | 与 API 共用一个 Go 模块，分别启动 `cmd/api` 和 `cmd/sync`。 |
| 天气与天文 | 和风天气（CN）、OpenWeather（GLOBAL）、本地 SunCalc | 仅 Go 后端访问天气供应商；太阳状态由核心引擎离线计算。 |

具体依赖以各模块已有构建清单为准。变更依赖、平台后端或协议版本前，须单独确认范围与兼容方案；已有依赖不构成向其他模块推广的许可。

## 3. 仓库边界与契约入口

路径相对仓库根目录。新增文件放入所属模块的现有目录。下表是核对范围，不是要求同时修改的文件清单。

| 模块与构建入口 | 契约或实现入口 | 改动时一起核对 |
| --- | --- | --- |
| [core/libctune](core/libctune/CMakeLists.txt) | [唯一公共头文件](core/libctune/include/ctune_api.h) 与 [C 接口实现](core/libctune/src/ctune_api.cpp) | [调度器](core/libctune/src/scheduler/scheduler.cpp)、[音频后端](core/libctune/src/audio/)、[核心测试](core/libctune/tests/)及以下三个宿主。 |
| [apps/studio-desktop](apps/studio-desktop/CMakeLists.txt) | [控制器](apps/studio-desktop/src/StudioController.cpp)、[地图接口](apps/studio-desktop/src/MapAdapter.h)、[QML](apps/studio-desktop/qml/Main.qml) | [乐谱校验](apps/studio-desktop/src/ScoreLint.cpp)和[打包器](apps/studio-desktop/src/PackageExporter.cpp)的输出须由核心读取，见 5.4。 |
| [apps/walk-ios](apps/walk-ios/README.md) | [桥接头](apps/walk-ios/ChartuneWalk-Bridging-Header.h) → [EngineBridge](apps/walk-ios/EngineBridge.swift) | [Swift 模型](apps/walk-ios/Models.swift)与[行走状态管理](apps/walk-ios/WalkViewModel.swift)。 |
| [apps/walk-android](apps/walk-android/build.gradle.kts) | [原生构建](apps/walk-android/src/main/cpp/CMakeLists.txt)、[JNI 桥](apps/walk-android/src/main/cpp/jni_bridge.c)与 [NativeEngine](apps/walk-android/src/main/java/com/chartune/walk/NativeEngine.kt) | [Kotlin 模型](apps/walk-android/src/main/java/com/chartune/walk/Models.kt)与[行走状态管理](apps/walk-android/src/main/java/com/chartune/walk/WalkViewModel.kt)。 |
| [server](server/go.mod) | [REST 路由](server/cmd/api/main.go)与[鉴权中间件](server/cmd/api/auth.go)；[Sync 入口](server/cmd/sync/main.go)与[消息处理](server/internal/ws/ws.go) | 核对 Walk 两端的请求和解码逻辑。涉及持久化时对照 [SQL 查询](server/internal/geo/)与[按编号执行的迁移](server/migrations/)。 |

## 4. 全局数据与线程契约

### 4.1 坐标系与经纬度顺序

- 乐谱、定位业务模型、REST、WebSocket、PostGIS 和 `libctune` 一律使用 **WGS-84**。纬度 `lat` 在 `[-90, 90]`，经度 `lng` 在 `[-180, 180]`，均为有限双精度数。可选位置应同时提供或同时省略两个字段。`(0, 0)` 是合法位置，不是缺失值。
- JSON 用显式的 `lat`、`lng` 字段，禁止用 `[x, y]` 表示坐标。C 环境快照对应 `lat_wgs84`、`lng_wgs84`。PostGIS 构造点时顺序相反：`ST_MakePoint(longitude, latitude)`，**经度在前**。
- 中国大陆地图需要 GCJ-02 时，仅在 `MapAdapter` 内完成显示和拾取的双向转换。不得重复偏移，不得将 GCJ-02 写入乐谱、上传或传给引擎。

### 4.2 C ABI、生命周期与实时线程

[ctune_api.h](core/libctune/include/ctune_api.h) 必须可被 C99 直接包含，C++ 端使用 `extern "C"`。禁止跨边界传递 C++ 类型、容器或异常。不得擅自改变结构体布局、枚举数值、错误码或所有权。

| 阶段 | 调用约束 |
| --- | --- |
| 创建与加载 | 宿主持有 `ctune_create` 返回的不透明 `ctune_engine_t*`，检查空指针。采样率为正，声道数为 1 或 2。主线程在停播时加载乐谱、解包和预解码。 |
| 输入更新 | 每 100–500 ms 通过 `ctune_update_environment` 推送环境快照，含速度与航向；同伴位置走 `ctune_update_peer`。这是本地更新频率，不是天气请求频率。 |
| 跨线程传递 | 环境和同伴各用一个[无锁单生产者、单消费者环形队列](core/libctune/src/scheduler/ring_buffer.h)。同一队列的多个来源须先串行化；队满丢弃本次新快照，不阻塞音频线程。 |
| 实时渲染 | `ctune_start` 启动设备回调，或由宿主单独驱动 `ctune_render`，不得并用。输出为交错 `float32` PCM，缓冲区至少容纳 `frame_count × channels` 个样本。回调及其调用链禁止分配或释放内存、加锁、阻塞等待、文件或网络 I/O、打印日志。 |
| 停播与销毁 | 设备模式调用 `ctune_stop`；宿主模式须自行停止并等待渲染回调退出。停播后才能换谱、加载包、重置或离线导出。结束所有对句柄的访问后，调用 `ctune_destroy` 恰好一次。 |

加载、启动、包检查、重置和导出返回 `int32_t`，按 `ctune_result_t` 判断，只有 `CTUNE_OK` 表示成功。包检查、加载包、重置或导出失败时，在同一线程用 `ctune_get_last_error` 读取详情；它返回文本长度，不是结果码。不得在音频回调内处理错误文本。

### 4.3 时间、单位与资源

| 数据 | 约定 |
| --- | --- |
| 业务时间戳 | UTC Unix 毫秒，`int64`，字段以 `_ms` 结尾。区分观测时间 `observed_at_ms`、同步时间 `timestamp_ms` 和引擎采样时间 `timestamp_utc_ms`。数据库可存 `TIMESTAMPTZ`，在接口边界转换。 |
| 时长与偏移 | `duration_ms`、`offset_ms` 是相对毫秒，不是时间戳。现有 `max_duration_s`、`expires_in_seconds` 表示秒；JWT 的 `iat`、`nbf`、`exp` 使用 Unix 秒。 |
| 物理量 | 距离、半径用米（`float64`，`_m`），速度和风速用米/秒（`_mps`），温度用摄氏度（`_c`）。航向正北为 0°，顺时针，范围 `[0, 360)`；同步字段为 `heading`，引擎字段为 `heading_deg`。 |
| 音频 | 资源格式限定 `.ogg`（Vorbis/Opus）或 `.wav`。客户端先下载到本地沙盒；`ctune_load_scene_json` 接收 JSON 文本和本地绝对资源目录，已使用本地绝对路径时才可传空目录。不得向引擎传入远程 URL。 |

### 4.4 身份、隐私与兼容性

- 受保护的 REST 路由使用 `Authorization: Bearer <jwt>`；Sync 握手见 5.2。两者复用 [HS256 校验](server/internal/ws/jwt.go)：验证签名，要求有效的 `exp`，提供 `nbf` 时检查生效时间。身份先取 `user_id`，为空时取 `sub`，均为空则拒绝。
- **认证不等于授权**。服务端须核实资源归属，不信任客户端自报身份。`JWT_SECRET` 未配置时，受保护的 REST 路由返回 503，Sync 拒绝启动。通用存储和锚点写入的现状见 5.6。
- 天气密钥、S3 凭据和 `JWT_SECRET` 只由服务端配置。不得提交或记录密钥、完整令牌、带签名的 URL 或原始位置轨迹。多人位置只在共享会话中转发，不自动写进行走统计。
- Go 的 `decodeJSON` 和 Sync 的 `readPump` 会拒绝未知字段。新增请求或消息字段时，先让接收端兼容旧、新载荷，再启用发送端。响应字段须另查两端解码器；重命名、删字段、改单位或调整 ABI 前必须确认迁移方案。

## 5. 模块契约与验收

### 5.1 天气与天文

`GET /api/v1/weather?lat=31.2304&lng=121.4737&region=CN`。`CN` 使用和风天气，`GLOBAL` 使用 OpenWeather，省略 `region` 时默认 `GLOBAL`。客户端只请求自有后端。

[天气服务](server/internal/weather/weather.go) 将经纬度分别向零截断至两位小数，负零归一为 `0.00`。Redis 缓存 15 分钟，未命中或缓存不可用时请求对应供应商。不同区域的结果不得混用（当前差异见 5.6）。成功响应示例：

```json
{
  "weather_code": 4,
  "temperature_c": 18.5,
  "wind_speed_mps": 3.2,
  "humidity_percent": 78,
  "region": "CN",
  "lat": 31.23,
  "lng": 121.47,
  "observed_at_ms": 1710000000000
}
```

- **位置与时间**：响应中的 `lat`、`lng` 是网格坐标，不能替换用户定位。`observed_at_ms` 优先取供应商观测时间，不可用时由服务端取当前时间。缓存命中不刷新该值；客户端拉取时间与引擎采样时间另计。
- **归一化**：`weather_code` 必须与 `ctune_weather_code_t` 一致，无法映射时使用 `CTUNE_WEATHER_UNKNOWN`。和风风速从 km/h 除以 3.6 转为 m/s；OpenWeather 的 `dt` 从 Unix 秒乘以 1000 转为毫秒。
- **错误**：坐标或区域无效返回 400。需请求上游时，供应商密钥未配置返回 503，上游失败返回 502。
- [SunCalc](core/libctune/src/astro/suncalc.cpp) 仅用本地 C++ 数学计算。输入 WGS-84 与 UTC 毫秒，输出太阳高度角、方位角、昼夜阶段及日出日落时间。当日无对应事件时相应时间值为 `0`，不联网补查。

### 5.2 多人实时同步

连接 `wss://<host>/ws/sync?room_id=<id>&token=<jwt>`。升级前检查 `room_id`（匹配 `^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$`）与 JWT。房间名非法返回 400，令牌无效返回 401，令牌限定的房间不匹配返回 403。当前唯一客户端消息是 `peer_state`，不含音频或额外播放状态：

```json
{
  "type": "peer_state",
  "user_id": "u_12345",
  "lat": 31.2304,
  "lng": 121.4737,
  "heading": 180.5,
  "timestamp_ms": 1710000000000
}
```

- [iOS](apps/walk-ios/SyncClient.swift) 和 [Android](apps/walk-android/src/main/java/com/chartune/walk/SyncClient.kt) 发送 JSON 文本帧，单条上限 4096 字节。联调时将示例中的 `timestamp_ms` 换成当前时间，与服务器时钟偏差不得超过 10 分钟。
- [同步服务](server/internal/ws/ws.go) 以认证身份覆盖 `user_id` 后校验坐标、航向和时间。二进制帧、含未知字段的对象和校验失败的状态均不广播。
- 每连接分离 `readPump`、`writePump` 和 `pingPump`。每 20 秒发 Ping，等待 Pong 最多 40 秒，静默预算为 60 秒。慢客户端发送队列满时断开，不阻塞其他成员。
- 校验通过后发布到 Redis `room:{room_id}`。各节点只向同房间的其他连接转发，排除原发送连接；本节点最后一个成员离开时取消订阅。

### 5.3 地理查询与对象存储

- [初始化迁移](server/migrations/0001_init.sql) 必须包含 `CREATE EXTENSION IF NOT EXISTS postgis;`。点和围栏分别使用 `GEOGRAPHY(Point, 4326)`、`GEOGRAPHY(Polygon, 4326)`，建立 GiST 索引。不要用 `GEOMETRY` 列代替按米计算的地理列。
- `GET /api/v1/scenes/nearby` 按距离升序返回已发布场景。查询参数为 `lat`、`lng`、`radius_m`（默认 2000，范围 `(0, 50000]`）和 `limit`（默认 50，上限 200）。[查询](server/internal/geo/geo.go) 使用 `ST_DWithin(location, ST_SetSRID(ST_MakePoint($1, $2), 4326)::geography, $3)`，依次绑定经度、纬度、半径米数。
- 响应顶层为 `scenes` 和 `timestamp_ms`。每项 `lat`、`lng` 是场景位置，`distance_m` 是查询点到场景的距离，`total_distance_m` 是路线总长。`package_object_key` 指向作品包，不是 `score.json` 的下载地址；空键不能用于下载。
- **写入**：客户端向 `POST /api/v1/storage/presign-put` 申请 `upload_url`，再直接 PUT 到 S3。签名成功不代表已上传、登记或发布。数据库不存音频字节，Go 服务不代理音频流。
- **读取**：公开资源通过 `GET /api/v1/storage/download-url?object_key=scenes/demo/package.ctune` 换取 `download_url`。当前[存储服务](server/internal/storage/storage.go)只校验键格式并拼接 CDN 地址，不能证明对象存在、公开或归请求者所有。私有 Echo 走 5.5 的专用流程。

### 5.4 乐谱、作品包与离线导出

Studio 与 Walk 草稿共用[乐谱解析器](core/libctune/src/scheduler/scene.cpp)。`music_graph.segments` 是按乐段 ID 索引的非空对象，`meta.bpm` 和 `meta.time_signature[0]` 为正。`route_graph` 定义节点和边，`triggers` 描述触发条件和动作，`echo_slots` 描述录音点。解析通过不代替 Studio 的引用和资源校验。

| 阶段 | 通过条件 |
| --- | --- |
| Studio 导出 | `ScoreLint` 无错误。`.ctune` 是 ZIP，包含 `manifest.json`、`score.json`、`checksum.sha256` 及引用的 `audio/` 文件。`manifest.id` 非空且与 `score.meta.id` 一致。导出器原样存储资源，不转码；成功前用 `ctune_inspect_package` 复验。 |
| 核心检查 | [包读取器](core/libctune/src/scheduler/package.cpp) 应接受存储和 DEFLATE 条目（已知失败见 5.6），拒绝加密、ZIP64、越界路径及符号链接。若声明 `schema_version`，主版本必须为 1；若声明坐标系，必须是 WGS-84。逐项核对 CRC-32，SHA-256 清单至少覆盖两个 JSON 和所有 `audio/` 文件。 |
| 核心加载 | 停播后用 `ctune_load_package` 解包、加载乐谱并预解码。`stems`、`pool` 和 `bridge_clip` 共用一个资源目录。包内引用统一用裸文件名（相对 `audio/`）或统一带 `audio/` 前缀（相对解包根目录），不要混用。检查包成功不代表分轨存在或可解码。 |
| [离线导出](core/libctune/src/audio/bounce.cpp) | `ctune_bounce_to_wav` 要求已加载场景且已停播。事件 `offset_ms` 在 `[0, duration_ms]` 内非递减。导出前重置乐钟；取消时返回 `CTUNE_ERR_CANCELLED` 并清理本次生成的残缺 WAV。成功后若要从头播放，调用 `ctune_reset_playback`。 |

### 5.5 Echo、UGC 与行走统计

Echo、审核、行走会话和创作者统计均需 Bearer JWT。通用预签名路由不在该鉴权组内。数据库约束需同时核对[初始化迁移](server/migrations/0001_init.sql)和 [Echo 与统计迁移](server/migrations/0002_echo_analytics.sql)。

| 业务 | 约束与验收 |
| --- | --- |
| [Echo 上传](server/cmd/api/echo.go) | `POST /api/v1/echoes/upload-url` 申请上传，直传后 `POST /api/v1/echoes` 登记。`scene_id` 为服务端场景 UUID，不能用本地乐谱 ID 代替。对象键须在 `echoes/{scene_id}/{user_id}/` 下。登记时 `duration_ms` 为 3000–10000，重复登记同一对象键返回 409。 |
| [Echo 可见性](server/internal/geo/echo.go) | 公开录音初始为 `pending`，私有录音初始为 `approved`。普通列表只返回已通过、未过期且公开或属于本人的录音。私有录音仅本人可见，使用短期预签名 GET。 |
| Walk UGC | 草稿在本地生成和试听。通过通用预签名接口上传 `score.json` 和 `manifest.json`，路径为 `ugc/{user_id}/{draft_id}/`。上传成功不代表已生成完整 `.ctune` 包或已发布场景。 |
| [行走会话](server/internal/geo/analytics.go) | 本人创建的 `started` 会话可分批追加事件，每批 1–100 条。结束状态只能为 `completed` 或 `abandoned`；结束后不得再追加事件或重复结束。 |
| [创作者统计](server/cmd/api/analytics.go) | 仅场景所有者或具备审核权限的用户可读。时间窗为 `[from_ms, to_ms)`，默认最近 30 天，最长 366 天。 |

### 5.6 已知契约差异（待修复）

以下是已复现的失败或从代码核对出的差异，**不是已完成的功能，也不授权批量修改**。每项独立确认范围和兼容方案，修复并通过对应检查后移除。验收命令见第 6 节。

**构建与测试阻塞**

| 范围 | 可复现现象 | 验收条件 |
| --- | --- | --- |
| Server / Sync | 仓库缺少 `server/go.sum`，只读测试无法启动。允许解析依赖后，[go.mod](server/go.mod) 要求的 `nhooyr.io/websocket@v1.8.12` 实际声明为 `github.com/coder/websocket`，仍无法编译。 | 先确认依赖路径和版本，使模块声明、导入和校验文件一致。干净检出后在 `server/` 下执行 `go test -mod=readonly ./...` 通过且不改动模块文件。 |
| ZIP → 核心 | [作品包测试](core/libctune/tests/test_package.cpp)中，同一份 `score.json` 存储时检查通过，使用固定 Huffman 的 DEFLATE 时返回 `CTUNE_ERR_INVALID_PACKAGE`。 | 两种样本均通过检查且元数据一致；错误摘要、越界路径仍被拒绝。另测动态 Huffman，不能用仅存储的 Studio 导出包替代。 |

**运行时契约差异**

| 边界 | 当前差异与影响 | 验收条件 |
| --- | --- | --- |
| REST → 资源授权 | `/api/v1` 下的 `POST /anchors` 与通用 `/storage/*` 路由未经过 `requireAuth`，键格式校验不能证明场景或对象归属。 | 先确认公开读取与写入的权限矩阵，再验证未授权写入、跨用户访问私有资源被拒绝，公开读取不受影响。 |
| Studio → 核心 | [打开乐谱](apps/studio-desktop/src/StudioController.cpp)时未先停播，`ctune_load_scene_json` 也不检查设备运行状态。播放中换谱可能与渲染并发。 | 播放中打开第二份乐谱时，阻止并发替换；加载失败时界面不能把旧场景当作新乐谱播放。 |
| 天气 → iOS | 服务端返回 `observed_at_ms`，[iOS 天气模型](apps/walk-ios/WeatherClient.swift) 必须读到 `timestamp_ms`，因此解码失败。 | 用 5.1 的响应解码，保留服务端观测时间，不以本机接收时间代替。 |
| 天气 → Redis | 当前键 `weather:{grid_lat}:{grid_lng}` 不含区域，同一网格可能复用另一供应商的结果。 | 同一点交替请求 `CN` 和 `GLOBAL`，分别命中正确区域，仍按 15 分钟过期；旧键不能污染新结果。 |
| 附近场景 → Android | [场景客户端](apps/walk-android/src/main/java/com/chartune/walk/WeatherClient.kt) 读取 `start_lat`、`start_lng`、`length_m`、`score_url`，与 5.3 不符。非空列表会在读取坐标时失败，下载流程也依赖独立乐谱 URL。 | 用真实响应完成列表解析、资源定位和场景加载；分别验证空列表、空对象键，不能把作品包当成乐谱 JSON。 |
| Echo → 数据库 | [服务端校验](server/internal/geo/echo.go)最短 3000 ms，初始化迁移的下限为 1000 ms，后续迁移未收紧。 | 先确认存量短录音处理策略。验证 2999、3000、10000、10001 ms 的写入边界与既有数据可读性。 |

## 6. 开发与验证流程

1. **确认范围**：列出本次新增或修改的确切路径、目标及不改的模块。不得顺带重构、格式化无关文件或生成额外工程目录。
2. **检查契约**：对照第 4 节检查坐标、单位、ABI、线程与权限。跨模块变更先给出头文件或协议变更、受影响的调用方与兼容方案，确认后再写逻辑。
3. **完成变更**：提交到工作区的实现必须完整可编译，不用占位符、伪代码或省略号代替实现。只在必要时同步构建清单、迁移、文档及相关测试。
4. **报告验证**：按变更范围选择下列检查，交付时列出修改文件、关键结果和 1–2 条可复现命令。区分已通过、失败与未运行；缺少工具链、依赖或设备时写明限制。

### 6.1 最小检查

从仓库根目录按变更范围选用，CMake 构建产物放在源码树外。只改文档时运行 `git diff --check`，并核对相对链接、章节引用和示例字段。修改接口时同时验证生产方与消费方。第 5.6 节的已知失败仍应报告，不能记作通过。

**C ABI 与核心逻辑**：第一条检查公共头文件能否按 C99 解析，不检查二进制布局或跨语言链接。后续命令构建无设备测试，运行天文、乐谱、作品包与离线导出用例。

```sh
cc -std=c99 -pedantic-errors -fsyntax-only -x c core/libctune/include/ctune_api.h
cmake -S core/libctune -B /tmp/chartune-core -DCTUNE_BUILD_TESTS=ON -DCTUNE_WITH_MINIAUDIO=OFF &&
  cmake --build /tmp/chartune-core &&
  ctest --test-dir /tmp/chartune-core --no-tests=error --output-on-failure
```

| 目标 | 构建或测试 | 前置条件与覆盖范围 |
| --- | --- | --- |
| Studio | `cmake -S apps/studio-desktop -B /tmp/chartune-studio && cmake --build /tmp/chartune-studio` | Qt 6.5+、音频依赖。默认构建不验证 MapLibre。 |
| Walk Android | `gradle -p apps/walk-android assembleDebug` | JDK 17、Gradle、Android SDK/NDK 和 CMake，版本见第 3 节构建入口。仓库未附 Gradle Wrapper。 |
| Walk iOS | 按[接入说明](apps/walk-ios/README.md)构建并链接 `libctune`，再用 Xcode 构建 App。 | 仓库未附 `.xcodeproj`。确认桥接头引用唯一公共头文件。 |
| Server / Sync | `(cd server && go test -mod=readonly ./...)` | 同一 Go 模块。现有[单元测试](server/internal/geo/echo_analytics_test.go)侧重输入校验，不覆盖实际 SQL、对象存储或房间广播。 |

### 6.2 按风险补验

- **音频与打包**：`CTUNE_WITH_MINIAUDIO=OFF` 使用[无设备、无解码器后端](core/libctune/src/audio/audio_stub.cpp)。改动分轨或设备时，用真实资源验证导出、检查、加载和播放；Android 另验 Oboe 输出与 miniaudio 解码均已链接。
- **数据库与权限**：在隔离的 PostGIS 实例按序执行迁移，用所有者、其他用户和未认证请求验证读写边界。涉及私有对象时，分别检查接口可见性和实际下载权限。
- **缓存与同步**：使用隔离的 Redis。天气验证跨区域、过期和缓存不可用时的结果；同步至少用两个节点检查同房间转发、发送连接排除、跨房间隔离和断开清理。
