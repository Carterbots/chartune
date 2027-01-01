# chartune Walk — iOS

SwiftUI iOS client. It drives the shared C++20 engine (`core/libctune`)
through its pure-C interface. The repository includes an XcodeGen
specification (`project.yml`) so the Xcode project can be regenerated
rather than checked in as a machine-local `.xcodeproj`.

## Files

| File | Responsibility |
| --- | --- |
| `ChartuneWalkApp.swift` | `@main` SwiftUI app entry, dark appearance |
| `ContentView.swift` | Discovery, preparation, walking and finish UI |
| `WalkArrival.swift` | Ordered route checkpoints and in-memory finish confirmation |
| `WalkHistory.swift` | Local walk summaries and serialized, atomic history writes |
| `EngineBridge.swift` | Owns `ctune_engine_t`, wraps the C API and coordinates AVAudioSession |
| `ChartuneWalk-Bridging-Header.h` | Imports the canonical `ctune_api.h` into Swift |
| `LocationManager.swift` | CoreLocation WGS-84 updates and background-capable location pipeline |
| `MapAdapter.swift` | MapKit adapter and in-app projected SwiftUI map adapter |
| `SceneClient.swift` | Catalogue, local import, download and offline package handling |
| `WalkAppearance.swift` | Shared colors, typography and layout helpers |
| `Echo*.swift` | Echo models, API, recording, playback, controller and UI |
| `UGC*.swift` | Lightweight route-authoring models, view model and UI |
| `Models.swift`, `SyncClient.swift`, `WeatherClient.swift`, `WalkViewModel.swift` | App configuration, wire models and client state/data flow |
| `Info.plist` | Privacy strings, background modes and non-secret service defaults |
| `project.yml` | Reproducible XcodeGen app target, source membership, settings and frameworks |
| `Assets.xcassets` | Asset catalog and accent color |

## Regenerate the Xcode project

Prerequisites: macOS with Xcode 15.3+ (Swift 5.10+ compiler; the target
uses Swift 5 language mode and deploys to iOS 16.0+), CMake 3.22+,
XcodeGen 2.42.0+ (use the same version across machines), and access to
CMake's pinned miniaudio dependency. Prepare `Frameworks/libctune.xcframework`
as shown below, then run from `apps/walk-ios`:

```sh
xcodegen generate --spec project.yml
```

This writes `ChartuneWalk.xcodeproj` in this directory. The generated
project is intentionally not checked in; `project.yml` is its source of
truth. Open the generated project in Xcode and select a development team
for device signing; set a bundle ID available to that team if needed.
The shared `ChartuneWalk` scheme uses Debug for Run and Release for
Archive. When adding a Swift file, include it in `project.yml` and
regenerate. Keep any local signing or service overrides out of source
control.

## Build libctune for Apple targets

The Xcode target expects an XCFramework at
`Frameworks/libctune.xcframework`. That binary is intentionally not
committed. Build static `ctune` slices from the existing
`core/libctune/CMakeLists.txt`, preserving its `CTUNE_WITH_MINIAUDIO=ON`
option so package stems can be decoded. CMake's Apple branch already
links CoreAudio, AudioToolbox and CoreFoundation; the app spec also links
those system frameworks and libc++ for the C++20 static library.

From `apps/walk-ios`, with the full Xcode toolchain selected, the intended
setup is:

```sh
engine="$(cd ../../core/libctune && pwd)"
work="$(pwd)/../../build/walk-ios"

build_slice() {
  sdk="$1"
  archs="$2"
  cmake -S "$engine" -B "$work/$sdk" -G Xcode \
    -DCMAKE_SYSTEM_NAME=iOS \
    -DCMAKE_OSX_SYSROOT="$sdk" \
    -DCMAKE_OSX_ARCHITECTURES="$archs" \
    -DCMAKE_OSX_DEPLOYMENT_TARGET=16.0 \
    -DCMAKE_ARCHIVE_OUTPUT_DIRECTORY_RELEASE="$work/$sdk/archive" \
    -DCTUNE_WITH_MINIAUDIO=ON \
    -DCTUNE_WITH_OBOE=OFF \
    -DCTUNE_BUILD_TESTS=OFF &&
  cmake --build "$work/$sdk" --config Release --target ctune
}

build_slice iphoneos arm64 &&
build_slice iphonesimulator 'arm64;x86_64' &&
mkdir -p Frameworks &&
xcodebuild -create-xcframework \
  -library "$work/iphoneos/archive/libctune.a" -headers "$engine/include" \
  -library "$work/iphonesimulator/archive/libctune.a" -headers "$engine/include" \
  -output Frameworks/libctune.xcframework
```

If only one simulator architecture is needed or available, use `arm64`
(Apple silicon) or `x86_64` (Intel) instead of the universal simulator
archive. For a device-only XCFramework, omit the simulator build call
and its `-library`/`-headers` pair. An `arm64` device archive is not an
`arm64` simulator archive. When replacing an existing XCFramework, remove
the old output first. The spec links the XCFramework without embedding
it and resolves `ctune_api.h` through the repository's canonical include
path.

The CMake file fetches miniaudio 0.11.22 by pinned URL and SHA-256 when
`CTUNE_WITH_MINIAUDIO` is on; an initial build therefore requires that
source to be available. `CTUNE_WITH_MINIAUDIO=OFF` selects the engine's
stub audio backend and is not a substitute for the playback-capable iOS
configuration. No engine binary or dependency source is vendored here.

## Target configuration and capabilities

`Info.plist` already declares:

- `NSLocationWhenInUseUsageDescription` and
  `NSLocationAlwaysAndWhenInUseUsageDescription` for foreground and
  lock-screen/background walking.
- `NSMicrophoneUsageDescription` for Echo/UGC recording.
- `UIBackgroundModes` entries `location` and `audio`.
- Default API and sync URLs and an anonymous user ID. These are
  non-secret configuration values; the auth token is not in the plist.

Photo marks use `PhotosPicker` to read user-selected photos; the app
configuration does not request broad photo library access. The asset catalog
includes the accent color; no App Store icon or bundled audio/`.ctune`
materials are supplied. Offline packages and indexes live in
`Application Support/OfflineScenes/`; built-in demo scores expect stems
under `Documents/ctune/<scene id>/`.

Background location is also gated by the user's authorization and iOS
policy. The app asks for Always authorization after When In Use; users may
deny or later revoke it. Background-mode declarations do not guarantee
continued execution, and lock-screen/background behavior must be checked
on real hardware. There is no login/token issuance flow in this
repository: a host integration must inject a valid token at runtime.

For a deployed service, change the `CHARTUNE_API_BASE_URL`,
`CHARTUNE_SYNC_BASE_URL`, and `CHARTUNE_USER_ID` values in `Info.plist` or
use an appropriate build-time configuration. Sync appends `/ws/sync` to
the sync base URL. Never store JWTs or other credentials in source,
`Info.plist`, or the generated project.

## 本地 `.ctune` 导入

1. 将 Studio 导出的、包含可解码分轨的 `.ctune` 包存到 iOS「文件」。
2. 在发现页点「导入 .ctune 文件」，选择该包。不需要配置服务端或注册自定义 UTI；系统可能也会显示其他文件，客户端只接受 `.ctune` 普通文件（非空，最大 1 GiB）。
3. Walk 复制文件到私有目录，由 libctune 验证包结构、校验和并解码分轨。验证通过后才写入离线目录索引，随后进入现有准备页。授权定位后点「出发」，Walk 从保存的副本加载并开始播放。

导入作品会在下次启动时重新出现在发现页，无需保留源文件。每次导入建立独立的本地条目，不覆盖同名作品或在线目录条目。导入作品按单人离线流程播放，不连接同步房间、天气或 Echo 服务；发现页的在线目录请求仍按原逻辑运行。只有已下载的文件提供方内容才能在无网时从「文件」读取。

## 离线路线示意

准备页可切换节点地图和不访问瓦片的离线路线示意。路线从通过 libctune 校验的本机包中按有向边读取，保留分支、断开路段，不按目录或节点数组顺序补线；E5 仅在两端距节点各不超过 25 米时采用，否则标为端点直连示意。索引最多保留 1,024 条边、8,192 个点；无效或超限路线明确提示，旧缓存可从本机包重新读取并更新索引，不下载或替换作品。仅展示未过期的准备页定位，不持久化 GPS。此图没有街道瓦片或离线步行导航。

## 前往起点

准备页使用在地限定乐谱的明确起点或可验证的有向单链首节点，不使用目录锚点代替。旧离线包可点「读取包内起点」。有新鲜定位时显示直线距离及大致方位；确认打开 Apple 地图后只交接作品起点，由地图规划步行路线，不传递 Walk 的当前位置。此入口不提供离线导航。

## Coordinate rules (SPEC iron rule 4.1)

- CoreLocation, the backend API, WebSocket sync and libctune all use
  **WGS-84** exclusively, with explicit `lat` / `lng` JSON fields.
- GCJ-02 conversion happens only inside `AppleMapAdapter` when
  rendering or picking points on MapKit in mainland China. A GCJ-02
  coordinate is never uploaded and never reaches the engine.
- Timestamps are UTC Unix milliseconds (`*_ms`); distances are meters.

## 定位用途

发现页请求百米级精度和 50 米位移过滤，不启用后台定位或航向传感器。准备页与创作页使用前台精确定位。开始行走或录轨后才启用后台定位；录轨时不把位置用于刷新附近作品。切换用途时清空旧样本，录轨从点击开始之后采集的定位起算。暂停和结束行走时停止定位；继续时恢复行走模式，返回发现页时恢复低功耗模式。行走中系统撤销定位授权时暂停播放并清理位置连续性；恢复前再次检查授权，之后只接受恢复后采集的新定位。行走天气请求只由新鲜的行走 fix 发起，异步返回后再次检查行走阶段和授权；准备阶段或作品起点坐标不替代用户位置。Echo 录制同样要求新鲜行走锚点，结束页只短暂保留结束时的新鲜样本，不使用旧缓存定位。

## 行走结束与分享

结束页与历史可展开查看每次实际触发摘要：总数始终完整，明细只保留最多 64 条（小节 0 起算）；显式 `any` 不标作特定天气/日照条件。摘要表示离散动作被调度器接受，不承诺切段请求最终切换或已听见。损坏/超限触发摘要会令历史进入部分可读状态，保护原文件不被不完整快照覆盖。摘要不是完整路线或定位轨迹，也不会进入 WAV 重放、普通分享文字或 Echo 数据。

完走验证使用本次加载的乐谱：只有包含起点、终点和有序检查点的单一连通有向路线才可验证；有效节点间直线距离之和不足 30 米的路线也不参与验证。可验证时，从出发后可信的定位开始，依次通过检查点，确认至少 15 米且不少于路线距离一半的移动，并曾明确在终点圈外。只使用水平精度大于 0 且不超过 15 米、采样不超过 10 秒的定位；超过 30 秒的有效定位断档或异常跳点会重置未确认进度。需要连续在终点圈内至少 1.5 秒，并在 10 秒内由另一条合格定位确认。暂停期间不计进度，恢复后重新计终点停留。

确认后提示已到达，但不自动停播。点「结束」时，已确认到达显示「完走」；路线可验证但本次证据不足显示「提前结束」；路线本身不支持验证则显示「路线无法验证」。检查点和完走定位证据仅用于当次内存判定，不写入行走历史。结束页保留距离和用时，可分享文字摘要，或生成本次 WAV 通过系统分享面板保存到「文件」或分享给其他 App。停止设备后会单独抓取 libctune 的实际触发摘要；最多展示前 64 条及总次数，记录类别、小节、动作和条件标记，不含位置、节点/触发器 ID 或同伴身份，不写入 WAV 输入或文字分享。

原地停留时保持播放即可触发乐谱中的驻足条件。点「暂停行走」或发生系统音频中断时，`ctune_pause` 停止设备并冻结乐谱，丢弃未消费的环境和同伴位置，清除同伴及旧定位连续性。暂停期间不播放 Echo，不累计距离、不发送同步位置，也不向引擎投递或记录环境和同伴位置；允许记录实际 master gain 变化和清除同伴。继续后只使用恢复后采集的新定位，首条重新建立距离基准。仅系统中断导致的暂停可在系统允许时自动继续；手动暂停或结束会取消自动继续。

WAV 重放需要支持 `ctune_pause` 和暂停/继续事件的 libctune XCFramework。初始环境不再合成作品起点定位；只有行走阶段新鲜定位到达后才提交环境事件，天气请求也仅以该行走样本为位置来源并在回包时复查行走阶段和授权。环境、同伴更新与清除、实际主增益变化及暂停/继续按提交顺序记录，同毫秒不重排。实际暂停后记 `CTUNE_BOUNCE_EVENT_PAUSE`，`ctune_start` 成功继续后才记 `CTUNE_BOUNCE_EVENT_RESUME`。偏移和总时长按行走开始后的单调时钟计算，定位 UTC 仅用于环境和同伴字段。暂停区间保留等长静音，不推进乐谱；暂停中点「结束」则静音持续到文件末尾。主增益从 1 开始重放 Echo duck 和恢复，但不混入 Echo 音频。

最多记录 65,536 条事件，WAV 最长 4 小时（含暂停）；最后一条事件与结束同毫秒时保留该毫秒，超限或同帧输入超出核心队列容量时拒绝导出。后台 worker 独占停止后的引擎，用事件快照调用 `ctune_bounce_to_wav`，输出带短淡出的 16-bit PCM，而非实时录音。取消通过 C 进度回调检查，核心删除部分 WAV。

行走结束后，应用在私有 Application Support 的 `ChartuneWalk/walk-history.json` 中原子保存最多 100 条 Codable JSON 摘要。记录包括开始/结束 UTC、作品标题与 id、距离、完走/提前/未验证结果、已记录的重放输入数及 WAV 文件名和状态；新记录另可含最多 64 条音乐触发明细与完整总数，不包含坐标、定位样本或同伴信息。旧记录计数只包含环境输入。历史读写和状态更新在同一串行后台队列中按提交顺序处理，不用界面快照写回磁盘。旧记录缺失新增触发摘要字段时仍可读取；新记录只增添可选摘要字段。部分记录或摘要损坏时仍展示可读记录，但不会用不完整的列表覆盖原文件，也不允许删除。结束页分别提示暂无历史、无法读取和保存失败。无法读取时不会改写原文件，新记录只保留在内存；新增摘要和 WAV 状态更新保存失败时仍保留内存变更，后续更新会再尝试保存。

要移除单条本机摘要，在结束页的「历史行走」中点该条的「删除摘要」，核对作品与结束时间后确认。只有原子写入成功才从列表移除该条；读取失败时不可删除，写入失败时保留该条并提示重试，后续保存不会自动重试这次删除。删除只移除本机摘要，不删除已保存或分享的副本，也不影响本次结束页的重放、WAV 生成或分享；晚到的 WAV 状态更新不会重建已删除的摘要。

WAV 是临时分享产物，不随历史持久保存。返回发现页时，已生成的临时 WAV 清理后标为「文件已清理」；生成或取消中的任务会重置为「未生成」，迟到的结果只清理文件，不更新历史。重启后，旧的「已生成」视为已过期，中断的「生成中」视为失败。

## Echo 与轻量 UGC

- **Echo 录制**：行走中点「录回声」或在结束页点「在此留一段回声」，在当前位置录 3–10 秒
  单声道 WAV（AVAudioRecorder 原生格式，服务端接受 wav/ogg）。
  录音时音频会话切到 `.playAndRecord`，libctune 不停机、主增益
  duck 到 0.12；回放时 duck 到 0.35；结束后恢复 `.playback`
  （行走中）或停用会话（结束页）。上传走
  `POST /api/v1/echoes/upload-url` → S3 预签名 PUT 直传 →
  `POST /api/v1/echoes` 登记，音频不经 Go 服务器。公开回声进入
  审核（pending），私密回声仅自己可见；审核状态保存在本地记录
  并在「我的回声」展示，出现在附近列表后自动翻为已通过。
- **Echo 回放**：行走时距上次成功查询的中心约 500 米才刷新 `GET /api/v1/scenes/{sceneID}/echoes` 附近列表，失败后至少等 30 秒再随定位重试；候选仍按当前位置距离、一次行走内去重和 40 米触发范围播放，离开 70 米范围后淡出。暂停会取消未完成请求并清空位置附近列表，恢复后用新定位重新查询。
  1 km 内的回声，地图上以回声紫标记；走近 40 m 自动播放，音量
  随距离指数衰减（15 m 内全音量，70 m 外淡出停止，迟滞防抖），
  每段回声每次行走最多自动播放一次，播放经
  `POST /api/v1/echoes/{echoID}/play` 计数。
- **鉴权与场景 id**：需鉴权的 Echo 和同步操作使用 Bearer JWT；当前仓库不包含登录或令牌签发界面/流程，宿主应用需通过 `AppConfig` 在运行时注入有效令牌。UGC 提交也可在界面中提供 JWT。`scene_id` 必须是服务器已登记的 UUID；内置目录的 `ct_...` id 会被客户端提前拦下并提示。
- **轻量 UGC**：发现页「把这条路写成歌」→ 选模板 → 走一遍录
  轨迹（或选起终点直线）→ 沿途打情绪/语音/照片标记 → 自动编排
  生成 `score.json` 草稿（节点间距约 150 m，标记成为命名节点，
  中点设 Echo 槽）。草稿存 `Documents/ugc/<draft id>/`，可本地
  试听（虚拟行人沿路线驱动 libctune，模板分轨需放在
  `Documents/ctune/templates/<template id>/`，缺失会明确报错）。
  提交时填写有效的访问令牌（JWT），或通过 `ContentView(config:)` 注入；令牌仅保存在内存中。
  客户端向 `POST /api/v1/storage/presign-put` 发送 `draft_id` 和 `file_name`，
  服务端从已验证的身份生成对象键。`score.json` 和 `manifest.json`
  直传到 `ugc/<user_id>/<draft id>/`。服务端尚无场景登记接口；
  配置 CDN 后才会返回分享链接。

## Verification boundary

This configuration and integration guide are source-level only. No Xcode
project was generated here, and no CMake configure, engine build, app
build, test, simulator or device run was performed. Actual dependency
availability, XcodeGen schema compatibility, link behavior, signing,
permissions and background playback remain to be verified on a suitable
macOS/Xcode setup.
