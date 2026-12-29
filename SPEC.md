# SPEC.md 

> ** 每次生成代码前必读：**
> 1. **禁止自由发挥**：严格使用本文档锁定的唯一技术栈，**严禁**引入未列出的第三方框架。
> 2. **禁止省略代码**：严禁输出 `// TODO`、`// 省略其余实现` 或伪代码，必须输出完整可编译的代码。
> 3. **单次最小变更**：每次只修改明确要求的模块文件，**严禁**跨目录随意重构其他模块。
> 4. **先定义接口，再写实现**：涉及跨模块交互时，必须先修改头文件（`.h`）或协议文件，确认后再写逻辑。

---

## 1. 项目概述
本项目是一个**基于地理位置、天气与天文状态的实时交互音频系统**：
- **Studio（桌面端）**：创作者在地图上编排与地理围栏、天气、时间绑定的音频场景。
- **Walk（移动端）**：用户在真实世界行走，App 根据实时 GPS、天气、太阳高度角驱动音频引擎发声，并支持多人位置与听觉状态实时同步。
- **libctune（核心引擎）**：跨平台共享的 C++20 音频调度与渲染核心。
- **Server（后端与同步）**：提供地理空间查询、天气代理缓存、资源分发与多人实时 WebSocket 同步。

---

## 2. 唯一锁定技术栈（禁止使用备选方案）

| 模块 | 唯一锁定技术栈 | Agent 编码约束 |
| :--- | :--- | :--- |
| **共享核心引擎 (`libctune`)** | **C++20 + CMake + 自研调度器 + miniaudio**（Android 端音频后端链接 **Oboe**） | **严禁**包含任何 UI、网络请求或平台专属代码。对外**只能**暴露纯 C 接口 (`extern "C"`)。 |
| **桌面客户端 (`Studio`)** | **C++20 + Qt 6 (Qt Quick/QML) + MapLibre Native** | 使用 CMake 构建。通过直接包含 `ctune_api.h` 调用核心引擎。 |
| **iOS 客户端 (`Walk-iOS`)** | **Swift 5.10+ / SwiftUI** | 通过 Swift Bridging Header 调用 `libctune` 的纯 C 接口。禁止使用 UIKit（地图封装除外）。 |
| **Android 客户端 (`Walk-Android`)** | **Kotlin / Jetpack Compose** | 通过 **JNI (C)** 桥接调用 `libctune` 的纯 C 接口。禁止使用 XML 布局。 |
| **地图与地理服务** | 海外：**MapLibre + OSM**<br>中国大陆：iOS 用 **Apple MapKit**，Android 用 **高德地图 SDK** | 必须通过统一的 `MapAdapter` 接口封装，业务层**严禁**直接调用具体地图 SDK 类。 |
| **多人实时同步 (`Sync`)** | **Go 1.22+ + WebSocket (`nhooyr.io/websocket`) + Redis Pub/Sub** | 与业务后端合并为同一个 Go Monorepo，独立进程/路由运行，使用 JSON 通信（后期再换二进制）。 |
| **后端与存储 (`Server`)** | **Go 1.22+ (`chi` 路由 + `pgx`) + PostgreSQL 16 + PostGIS + S3 兼容对象存储 + CDN** | **严禁**使用重型 ORM（如 GORM），必须使用显式 SQL 或 `sqlc` 操作 PostGIS 地理函数。 |
| **天气与天文** | 天气：后端代理 **和风天气 (CN) / OpenWeather (Global)**<br>天文：**本地 SunCalc 算法（内置于 `libctune` C++ 层）** | 客户端**严禁**硬编码第三方天气 API Key，必须请求自家 Go 后端获取天气。 |

---

## 3. 仓库目录结构（严格遵循，禁止自创目录）

下图列出模块边界与主要入口，省略部分源文件。在仓库内构建时，建议将 CMake 产物放在根目录或对应模块下的 `build/`，将发布产物放在根目录的 `dist/`。这些目录由 `.gitignore` 排除。

```text
/
├── README.md                    # 项目概览、模块入口与发布说明
├── SPEC.md                      # 技术栈、目录约定与跨端数据契约
├── LICENSE
├── .gitignore                   # 本地配置、构建产物与缓存的忽略规则
├── .github/workflows/
│   └── build-release.yml         # 手动构建与发布预发行版
├── docs/                        # 项目文档与 GitHub Pages 发布目录
│   ├── index.html               # 中文静态项目主页（原生 HTML / CSS / SVG / JS）
│   ├── .nojekyll                # 禁用 Jekyll 处理
│   ├── architecture.md
│   ├── build-and-release.md
│   ├── ctune-format.md
│   └── product.md
├── core/
│   └── libctune/                # C++20 共享音频与天文计算核心
│       ├── CMakeLists.txt
│       ├── include/
│       │   └── ctune_api.h      # 【唯一对外接口】纯 C99 头文件，供 Qt/Swift/JNI 调用
│       ├── src/
│       │   ├── ctune_api.cpp    # C 接口实现
│       │   ├── scheduler/       # 乐谱解析、作品包读取与音频调度
│       │   ├── audio/           # miniaudio / Oboe 封装层
│       │   └── astro/           # 本地 SunCalc C++ 实现（计算日出日落、太阳高度角）
│       └── tests/               # 核心库单元测试
├── apps/
│   ├── studio-desktop/          # Qt 6 桌面端
│   │   ├── CMakeLists.txt
│   │   ├── qml/                 # Qt Quick 界面，入口 Main.qml
│   │   └── src/                 # C++ 入口、地图适配、乐谱检查与导出
│   ├── walk-ios/                # SwiftUI 客户端，Swift 源文件位于模块根目录
│   │   ├── README.md            # Xcode 接入与文件职责
│   │   ├── ChartuneWalkApp.swift
│   │   └── ChartuneWalk-Bridging-Header.h
│   └── walk-android/            # Kotlin + Compose 客户端
│       ├── build.gradle.kts
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── java/com/chartune/walk/  # Kotlin 源码，入口 MainActivity.kt
│           └── cpp/                     # CMake 与 C 语言 JNI 桥接
└── server/                      # Go 后端服务（API + WebSocket 同步）
    ├── go.mod
    ├── go.sum
    ├── cmd/
    │   ├── api/                 # REST API 入口（业务、PostGIS、天气代理、S3 签名）
    │   └── sync/                # WebSocket 实时同步服务入口（连接 Redis Pub/Sub）
    ├── internal/
    │   ├── geo/                 # PostGIS 查询逻辑
    │   ├── weather/             # 和风天气 / OpenWeather 代理与 Redis 缓存
    │   ├── storage/             # S3 预签名上传/下载与 CDN URL 拼接
    │   └── ws/                  # WebSocket 房间与广播管理
    └── migrations/              # PostgreSQL + PostGIS 建表 SQL
```

---

## 4. 全局铁律与数据契约（防止致命 Bug）

### 铁律 4.1：地理坐标系标准（极度重要！）
1. **存储与传输唯一标准**：数据库（PostGIS）、后端 API、WebSocket 同步、`libctune` 引擎内部，**100% 强制使用 `WGS-84` 坐标系**。
2. **经纬度顺序**：
   - PostGIS SQL 中：`ST_MakePoint(longitude, latitude)`（**先经度，后纬度**）。
   - JSON 接口字段：永远显式命名为 `"lat": float64, "lng": float64`，**严禁**使用含义不明的 `[x, y]` 数组。
3. **中国大陆偏移处理 (`GCJ-02`)**：
   - 仅在中国大陆使用**高德地图 SDK** 或 **Apple MapKit (CN)** 渲染 UI 标记点、或从地图拾取坐标时，在客户端 `MapAdapter` 层内部完成 `WGS-84 <-> GCJ-02` 转换。
   - **严禁**将 `GCJ-02` 坐标上传到服务器或传入 `libctune`。

### 铁律 4.2：`libctune` 跨语言边界规范
1. `include/ctune_api.h` 中**只能出现纯 C 语法**（`struct`、基础类型指针、函数指针）。**严禁**出现 `std::string`、`std::vector`、`class` 或 C++ 异常。
2. 所有实例通过不透明指针 `typedef struct ctune_engine_t ctune_engine_t;` 管理生命周期。
3. **实时音频线程安全**：音频回调函数（Audio Callback）内**严禁**执行 `malloc/new`、`free/delete`、互斥锁（`std::mutex`）、文件 I/O 或日志打印。主线程与音频线程之间必须使用无锁环形缓冲区（Lock-free Ring Buffer）传递参数。
4. 标准 C 接口形态示例：
   ```c
   #ifdef __cplusplus
   extern "C" {
   #endif

   typedef struct ctune_engine_t ctune_engine_t;

   typedef struct {
       double lat_wgs84;
       double lng_wgs84;
       int64_t timestamp_utc_ms;
       int32_t weather_code;   // 统一内部天气枚举值
       float temperature_c;
       float wind_speed_mps;
   } ctune_env_state_t;

   ctune_engine_t* ctune_create(int32_t sample_rate, int32_t channels);
   void ctune_destroy(ctune_engine_t* engine);
   // 加载前必须停止内置音频设备及宿主的 ctune_render 调用。
   int32_t ctune_load_scene_json(ctune_engine_t* engine, const char* json_str, const char* asset_dir);
   // 客户端每 100ms~500ms 调用一次，内部自动运行 SunCalc 并平滑更新音频参数
   void ctune_update_environment(ctune_engine_t* engine, const ctune_env_state_t* state);

   #ifdef __cplusplus
   }
   #endif
   ```

### 铁律 4.3：时间与单位标准
- 所有时间戳统一使用 **UTC Unix 毫秒时间戳 (`int64`)**，字段名必须以 `_ms` 结尾（如 `timestamp_ms`）。
- 距离单位统一使用 **米 (`meters`, `float64`)**。
- 音频资源统一使用 **`.ogg` (Vorbis/Opus) 或 `.wav`**，通过后端生成的 CDN URL 下载到本地沙盒目录后，把**本地文件绝对路径**传给 `libctune`。

---

## 5. 各模块具体实现指南

### 5.1 天气与天文模块
1. **天文（离线本地算）**：在 `core/libctune/src/astro/` 中用纯 C++ `<cmath>` 实现 `SunCalc` 算法。输入 `(lat_wgs84, lng_wgs84, timestamp_utc_ms)`，直接算出太阳高度角（Altitude）、方位角（Azimuth）及晨昏蒙影阶段（Dawn/Day/Dusk/Night）。**禁止联网查询日出日落**。
2. **天气（后端缓存代理）**：
   - 客户端请求 `GET /api/v1/weather?lat=xx&lng=xx&region=CN|GLOBAL`。
   - Go 后端将经纬度按小数点后 2 位截断（约 1.1km 网格），并将规范化后的区域纳入 Redis Key：`weather:{region}:{grid_lat}:{grid_lng}`，缓存 **15 分钟**。
   - 缓存未命中时，`region=CN` 调和风天气 API，`region=GLOBAL` 调 OpenWeather API，清洗为统一的内部枚举 `weather_code` 后返回。

### 5.2 多人实时同步 (`server/cmd/sync`)
1. 客户端通过 `wss://<host>/ws/sync?room_id=<id>&token=<jwt>` 建立连接。
2. Go 服务端为每个连接启动独立的 `readPump` 和 `writePump` Goroutine，设置心跳 Ping/Pong（间隔 20 秒，超时 60 秒断开）。
3. 跨节点通信：收到客户端位置状态包后，校验合法性，通过 Redis `PUBLISH room:{room_id}` 广播；所有订阅该频道的 Go 节点将消息推送给房间内其他客户端。
4. 同步消息统一 JSON 格式：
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

### 5.3 数据库与存储 (`PostgreSQL + PostGIS + S3`)
1. 初始化 SQL 必须包含：`CREATE EXTENSION IF NOT EXISTS postgis;`。
2. 地理围栏/声音锚点表必须使用 `GEOGRAPHY(Point, 4326)` 或 `GEOGRAPHY(Polygon, 4326)` 类型（**注意用 `GEOGRAPHY` 而非 `GEOMETRY`**，以确保全球范围内直接以“米”为单位精确计算球面距离，并使用 `GIST` 索引）。
3. 附近音频场景查询标准写法：`ST_DWithin(location, ST_SetSRID(ST_MakePoint($1, $2), 4326)::geography, $3)`（`$1`=经度, `$2`=纬度, `$3`=半径米数）。
4. 音频文件**严禁**存入数据库或流经 Go 业务服务器内存；客户端上传时向 Go 申请 S3 `Presigned PUT URL` 直传，读取时直接走 CDN 域名。
5. UGC 草稿通过 Bearer JWT 调用 `POST /api/v1/storage/presign-put`，只提交 `draft_id` 和 `file_name`（`score.json` 或 `manifest.json`）；对象键由服务端按已验证的身份生成，直传使用 `application/json`。

---

## 6. Agent 开发工作流（SOP）

当你收到开发任务时，必须按以下 4 步输出：
1. **确认文件路径**：列出本次任务将新建或修改的精确文件路径（必须在第 3 节目录树范围内）。
2. **检查边界约束**：自检是否违反第 4 节铁律（如：是否混入了 GCJ-02？C 接口里是否漏出了 C++ 类？音频线程是否加了锁？）。
3. **编写完整代码**：逐文件输出完整、可直接编译的代码，并附带必要的 `CMakeLists.txt` 或 `go.mod` 依赖说明。
4. **验证命令**：给出 1~2 行终端命令（如 `cmake --build`、`go test ./...`），用于立即验证本次代码是否能编译通过。
