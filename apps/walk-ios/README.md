# chartune Walk — iOS

Swift 5.10+ / SwiftUI client. It drives the shared C++20 engine
(`core/libctune`) through its pure-C interface; no UIKit is used
outside the MapKit encapsulation in `MapAdapter.swift`.

## Files

| File | Responsibility |
| --- | --- |
| `ChartuneWalkApp.swift` | `@main` SwiftUI app entry, dark appearance |
| `ContentView.swift` | Discovery list, preparation, eyes-free walking UI, finish page (visual identity from README 5.1: `#0B0D12` / `#F5B971` / `#64E3D4`) |
| `Models.swift` | `WalkScene` / `SceneNode` / `PeerState` / weather + playback snapshots; explicit `lat`/`lng` WGS-84 fields, UTC-ms timestamps, meter distances |
| `EngineBridge.swift` | Owns the opaque `ctune_engine_t`, wraps create/load/update/start/stop/state queries, AVAudioSession + interruption handling |
| `ChartuneWalk-Bridging-Header.h` | Imports `ctune_api.h` into Swift |
| `MapAdapter.swift` | `MapAdapter` protocol; `AppleMapAdapter` (MapKit, WGS-84↔GCJ-02 conversion contained in the adapter) and `MapLibreMapAdapter` (overseas, native WGS-84) |
| `LocationManager.swift` | CoreLocation background updates throttled to 250 ms WGS-84 samples |
| `WeatherClient.swift` | `GET /api/v1/weather` against the chartune backend only; no third-party weather key in the client |
| `SyncClient.swift` | `wss://<host>/ws/sync` peer_state send/receive, 20 s ping heartbeat, reconnect backoff |
| `WalkViewModel.swift` | State machine: discovering → preparing → walking/paused → finished; wires location → engine → weather → sync |

## Xcode project setup

There is no checked-in `.xcodeproj`; create an iOS App project
(SwiftUI lifecycle, Swift 5.10+) and add every `.swift` file in this
directory plus the bridging header, then:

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
   - `UIBackgroundModes`: `location` and `audio`.
   - `CHARTUNE_API_BASE_URL` (e.g. `https://api.chartune.app`),
     `CHARTUNE_SYNC_BASE_URL` (e.g. `wss://api.chartune.app`), and
     `CHARTUNE_USER_ID` — read by `AppConfig.fromBundle()`. The auth
     token for sync is supplied at runtime by the login flow, never
     stored in the plist.

5. **Assets**: downloaded `.ctune` packages unpack into
   `Documents/ctune/<scene id>/`; the score's stem file names
   (`.ogg` / `.wav`) resolve inside that directory, whose absolute
   path is what `EngineBridge.loadScene` hands to libctune.

## Coordinate rules (SPEC iron rule 4.1)

- CoreLocation, the backend API, WebSocket sync and libctune all use
  **WGS-84** exclusively, with explicit `lat` / `lng` JSON fields.
- GCJ-02 conversion happens only inside `AppleMapAdapter` when
  rendering or picking points on MapKit in mainland China. A GCJ-02
  coordinate is never uploaded and never reaches the engine.
- Timestamps are UTC Unix milliseconds (`*_ms`); distances are meters.
