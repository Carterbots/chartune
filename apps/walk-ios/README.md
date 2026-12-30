# chartune Walk — iOS

Swift 5.10+ / SwiftUI client. It drives the shared C++20 engine
(`core/libctune`) through its pure-C interface; no UIKit is used
outside the MapKit encapsulation in `MapAdapter.swift`.

## Files

| File | Responsibility |
| --- | --- |
| `ChartuneWalkApp.swift` | `@main` SwiftUI app entry, dark appearance |
| `ContentView.swift` | Discovery list, preparation, eyes-free walking UI and finish page (see [visual identity §5.1](../../docs/architecture.md#51-品牌与视觉设计系统visual-identity)) |
| `Models.swift` | `WalkScene` / `SceneNode` / `PeerState` / weather + playback snapshots and `AppConfig`; explicit `lat`/`lng` WGS-84 fields, UTC-ms timestamps, meter distances |
| `SceneClient.swift` | Nearby catalogue, downloaded-scene index, package download and verification/preparation through libctune |
| `EngineBridge.swift` | Owns the opaque `ctune_engine_t`, wraps create/load/update/start/stop/state queries, AVAudioSession + interruption handling |
| `WalkAppearance.swift` | Shared SwiftUI colors, typography and layout helpers used across screens |
| `ChartuneWalk-Bridging-Header.h` | Imports `ctune_api.h` into Swift |
| `MapAdapter.swift` | `MapAdapter` protocol; `AppleMapAdapter` uses MapKit with WGS-84↔GCJ-02 conversion contained in the adapter. `MapLibreMapAdapter` currently draws an in-app projected SwiftUI canvas in native WGS-84; it does not link the MapLibre SDK or render OSM tiles. |
| `LocationManager.swift` | CoreLocation WGS-84 updates throttled to a 250 ms minimum interval; background behavior depends on the host app target capabilities and permissions configured below |
| `WeatherClient.swift` | `GET /api/v1/weather` against the chartune backend only; no third-party weather key in the client |
| `SyncClient.swift` | `wss://<host>/ws/sync` peer_state send/receive, 20 s ping heartbeat, reconnect backoff |
| `WalkViewModel.swift` | State machine: discovering → preparing → walking/paused → finished; wires location → engine → weather → sync → Echo |
| `EchoModels.swift` | Echo wire models mirroring `server/cmd/api/echo.go`; proximity gain curve; local submission records |
| `EchoClient.swift` | Authenticated Echo API (upload-url → presigned PUT → create, nearby list, play/report/delete) + generic storage presign for UGC drafts |
| `EchoRecorder.swift` | AVAudioRecorder 3–10 s mono WAV takes; AVAudioSession coordination with libctune (`.playAndRecord` + engine master-gain duck) |
| `EchoPlayer.swift` | CDN download into `Documents/echo-cache/`, AVAudioPlayer proximity playback with distance attenuation |
| `EchoController.swift` | Nearby pull, walk-close triggering (40 m in / 70 m out hysteresis), recording/upload flow, moderation status persistence |
| `EchoViews.swift` | Record/review/submit sheet, nearby + my Echoes list with moderation chips (回声紫 `#B39DDB`) |
| `UGCModels.swift` | 「把这条路写成歌」templates, route marks, score.json draft generator (schema mirrors libctune's parser) |
| `UGCViewModel.swift` | Track/endpoints route capture, emotion/voice/photo marks, virtual-walker audition, presigned submit, draft persistence |
| `UGCViews.swift` | Four-step UGC flow UI |

## Xcode project setup

There is no checked-in `.xcodeproj`; create an iOS App project
(SwiftUI lifecycle, Swift 5.10+) and add every `.swift` file in this
directory plus the bridging header. Include `WalkAppearance.swift` in
the app target's Target Membership; it provides the shared colors and
layout helpers used by `ContentView.swift` and the other views. Then:

1. **Build libctune** for the target architecture, e.g. for a device:

   ```sh
   cmake -S ../../core/libctune -B /tmp/libctune-ios \
     -DCMAKE_SYSTEM_NAME=iOS \
     -DCMAKE_OSX_ARCHITECTURES=arm64 \
     -DCMAKE_OSX_DEPLOYMENT_TARGET=16.0 \
     -DCTUNE_WITH_MINIAUDIO=ON
   cmake --build /tmp/libctune-ios --config Release
   ```

   Use `arm64` + `x86_64` with `iphonesimulator` SDK settings for the
   simulator, or combine slices into an XCFramework for distribution.

2. **Link the static library**: drag `libctune.a` into the target's
   *Frameworks, Libraries, and Embedded Content* (Do Not Embed), and
   add its directory to *Library Search Paths*. libctune also needs
   the system frameworks it already links on Apple platforms
   (CoreAudio, AudioToolbox, CoreFoundation) plus `libc++`
   (*Other Linker Flags*: `-lc++`), because the engine is C++20
   behind the C interface.

3. **Bridging header**: *Build Settings → Swift Compiler - General →
   Objective-C Bridging Header* =
   `$(SRCROOT)/ChartuneWalk-Bridging-Header.h`, and *Search Paths →
   Header Search Paths* += `$(SRCROOT)/../../core/libctune/include`
   so `#import "ctune_api.h"` resolves to the canonical header.
   Adjust the relative path if the Xcode project does not live in
   this directory.

4. **Info.plist entries**:

   - `NSLocationWhenInUseUsageDescription` and
     `NSLocationAlwaysAndWhenInUseUsageDescription` — walking
     playback follows your position, including on the lock screen.
   - `NSMicrophoneUsageDescription` — required for Echo recording
     and UGC voice marks, e.g. "录制时空回声，把你的声音留在这条
     路上，给未来的旅人听。" Without it the app crashes on the
     first record tap.
   - `NSPhotoLibraryUsageDescription` — only if the photo-mark
     picker should also save; reading via PhotosPicker itself
     needs no permission prompt.
   - `UIBackgroundModes`: `location` and `audio`.
   - `CHARTUNE_API_BASE_URL` (e.g. `https://api.chartune.app`),
     `CHARTUNE_SYNC_BASE_URL` (e.g. `wss://api.chartune.app`), and
     `CHARTUNE_USER_ID` — read by `AppConfig.fromBundle()`. The sync
     client appends `/ws/sync` to the base URL. The default token is empty;
     inject a valid token at runtime from the host app or an external
     identity provider. This repository does not include login or token
     issuance flows, and the token must not be stored in the plist.

5. **Assets**. Downloaded `.ctune` archives and their catalogue entries live in
   `Application Support/OfflineScenes/`. The engine verifies and decodes the
   package in a temporary directory. Local demo scores still resolve stems
   from `Documents/ctune/<scene id>/`.

## Coordinate rules (SPEC iron rule 4.1)

- CoreLocation, the backend API, WebSocket sync and libctune all use
  **WGS-84** exclusively, with explicit `lat` / `lng` JSON fields.
- GCJ-02 conversion happens only inside `AppleMapAdapter` when
  rendering or picking points on MapKit in mainland China. A GCJ-02
  coordinate is never uploaded and never reaches the engine.
- Timestamps are UTC Unix milliseconds (`*_ms`); distances are meters.

## Echo 与轻量 UGC

- **Echo 录制**：行走中或完走页点「录回声」，在当前位置录 3–10 秒
  单声道 WAV（AVAudioRecorder 原生格式，服务端接受 wav/ogg）。
  录音时音频会话切到 `.playAndRecord`，libctune 不停机、主增益
  duck 到 0.12；回放时 duck 到 0.35；结束后恢复 `.playback`
  （行走中）或停用会话（完走页）。上传走
  `POST /api/v1/echoes/upload-url` → S3 预签名 PUT 直传 →
  `POST /api/v1/echoes` 登记，音频不经 Go 服务器。公开回声进入
  审核（pending），私密回声仅自己可见；审核状态保存在本地记录
  并在「我的回声」展示，出现在附近列表后自动翻为已通过。
- **Echo 回放**：`GET /api/v1/scenes/{sceneID}/echoes` 拉取附近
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
