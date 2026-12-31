# `.ctune` 空间乐谱

> 本文保留原 V1.0 产品蓝图的第 3 章。技术约束见 [SPEC.md](../SPEC.md)，加载接口见 [ctune_api.h](../core/libctune/include/ctune_api.h)。

## 当前兼容范围

- 容器使用 ZIP，根目录包含 `manifest.json`、`score.json`、`checksum.sha256` 和 `audio/` 分轨目录。也接受单层外包目录。
- SHA-256 清单覆盖 manifest、score 和全部音频文件，每条记录采用 `<64 位十六进制摘要>  <包内路径>`。
- 当前分轨解码支持 `.wav` 和 Ogg Vorbis。ZIP 支持存储和 Deflate。引擎会拒绝加密条目和 ZIP64。
- 分轨、变奏池和过渡片段路径相对于 `audio/`，可带 `audio/` 前缀。使用 WGS-84 坐标和显式 `lat`、`lng` 字段，距离单位为米。
- 有变奏池的乐段以进入该乐段的时刻为起点，每 `bars` 小节重选一次。`random_variation` 使用可重放的伪随机序列，同一乐段连续循环时避免重复上一条池条目；普通池按声明顺序轮换。`play_once_then_outro` 播放一个主体周期；若没有待执行的触发切段，主体结束时进入 `outro_segment`。该字段只用于单次乐段，须指向另一个已定义乐段。存在相应的 transition 时沿用其 `bridge_clip` 和 `crossfade_ms`，但不等待 `quantize` 网格；未声明 `outro_segment` 的旧谱仍只在有唯一有效出边时自动切段。 `pickup_beats`、`tail_ms` 和 transition 的 `bridge_clip` 分别控制弱起、尾音释放和过渡填充。
- `route_graph.edges[].polyline` 支持 E5 字符串或显式 `[lat, lng]` / `{lat, lng}` 坐标数组。E5 折线必须按 `from → to` 排列，至少两个点，且首尾距对应节点均在 25 米内；通过校验后首尾贴合节点，否则回退为节点间直线。坐标数组可只提供中间点。
- `conditions` 中的条件同时成立才会触发。`sun_phase` 支持 `night`、`dawn`、`day`、`dusk` 和 `any`；`speed_mps` 是含端点的 `[最小, 最大]` 地面速度范围。
- `zone_enter` 和 `route_progress` 可设 `stationary_ms`（整数毫秒，0 表示关闭）及 `stationary_speed_mps`（默认 0.5）。驻足需要在范围内持续收到满足条件的低速样本；离开范围、速度超限、时间倒退或样本间隔超过 6 秒会重新计时。Studio 可在目标位置把模拟步速设为 0 并继续模拟。
- Walk 按定位与路线的距离、行进方向和前后位置是否连续匹配有向边。若两条边的匹配分数相差不超过 1.5，或同一条边上分数接近的投影沿线相距超过 12 米，引擎暂不匹配路线，不按声明顺序选择。此时中断路线驻足计时和跨越补判，但不把不确定定位当成离开已触发的区间。无路线条件的地理围栏仍按坐标独立判断。Studio 模拟指定当前折线段，不需要猜测分支。
- 未要求驻足的 `route_progress` 可在相邻定位完整跨过 `progress_m` 区间时补触发。两次定位必须匹配同一条边，时间递增且间隔不超过 15 秒，沿线实际距离和直线位移都不能超过 10 米加每秒 6 米的容差。方向取跨越方向，其他条件按后一条样本判定。
- 下文的加密方案、其他编码格式和离线地图等内容属于产品设计。乐谱 JSON 用于展示协议结构，包含示意路线和资源名。

## 3. 核心概念与 .ctune 空间乐谱协议规范

### 3.1 作品的三种空间锚定模式

为了兼顾“在地艺术的稀缺性”与“非核心城市用户的可玩性”（解决 LBS 产品的空地图冷启动问题），chartune 定义三种作品模式：

| 模式 | 说明 | 典型案例 |
| --- | --- | --- |
| 在地限定（Site-Specific） | 严格绑定真实地理坐标、地标与地形。必须亲临现场才能完整解锁。 | 《西湖 12.7 公里专辑》、《在中间见》（指定公园版） |
| 自由锚定（Relocatable） | 定义相对距离、节点拓扑（如起点→中点→终点）及环境标签。用户可将其“贴合”到自己家附近的任意公园或街道。 | 《1.6 公里日落漫步》（通用版）、《雨天限定》（任意街道版） |
| 跨城异步/共创（Distributed） | 同一作品拆分为多个地理分片，分布在不同城市，通过云端事件聚合生成最终版本。 | 《城市交响实验》（上海 / 东京 / 巴黎） |

### 3.2 标杆体验场景矩阵（能力映射）

| 构想案例 | 作品模式 | 核心触发机制 | 对应系统能力 |
| --- | --- | --- | --- |
| 《在中间见》 | 在地 / 自由锚定 | 双人分路线行进 + 相对距离 RTPC + 终点汇合 | 多人状态同步、主时钟对齐、双声部距离混音 |
| 《雨天限定》 | 在地 / 自由锚定 | 实时天气（降水/阴晴） + 垂直分轨叠加 | 天气 API 接入、条件图层（Conditional Stem） |
| 《毕业后的第五年》 | 在地限定 | 特定时间戳/年份解锁 + 用户自录声部叠加 | 时间胶囊权限锁、多版本增量录音轨 |
| 《城市交响实验》 | 跨城共创 | 跨时区/同夜完成判定 + 云端离线混音渲染 | 分布式事件收集、服务端自动编排与音频渲染 |

### 3.3 .ctune 文件格式规范（V1.0 草案）

.ctune 本质上是一个基于 ZIP 容器封装（支持可选 AES-256 资源加密以保护付费版权）的自包含“空间乐谱包”，便于离线下载、分发与长期归档。

**目录结构**

```text
MeetMeHalfway.ctune/
├── manifest.json          # 作品元数据、版本、版权、依赖环境
├── score.json             # 核心空间乐谱：路线拓扑、触发器、音乐状态机
├── checksum.sha256        # 完整性校验
├── cover.webp             # 封面图与轨迹缩略图
├── map_snapshot/          # 可选：离线矢量地图切片缓存（保障弱网体验）
├── audio/                 # 音频分轨资源（推荐 Opus / AAC / Ogg Vorbis，支持无缝循环元数据）
│   ├── piano_theme_a.ogg
│   ├── piano_var_a1.ogg
│   ├── cello_theme_a.ogg
│   ├── drums_bridge.ogg
│   └── chorus_full_vocal.ogg
└── presets/               # DSP 效果器参数预设（混响脉冲响应 IR、Echo 滤波模板等）
```

**score.json 核心结构示例**

```json
{
  "schema_version": "1.0.0",
  "meta": {
    "id": "ct_98f2a1b4",
    "title": "在中间见",
    "title_en": "Meet Me Halfway",
    "mode": "site_specific",
    "coord_system": "WGS84",
    "players": { "min": 2, "max": 2, "roles": ["west_piano", "east_cello"] },
    "total_distance_m": 1600,
    "recommended_time": "sunset",
    "bpm": 108,
    "time_signature": [4, 4],
    "key": "D_major"
  },
  "route_graph": {
    "nodes": [
      { "id": "n_west_gate", "name": "公园西门", "lat": 30.2431, "lng": 120.1412, "radius_m": 25, "role": "west_piano" },
      { "id": "n_forest", "name": "水杉林", "lat": 30.2445, "lng": 120.1440, "radius_m": 35, "role": "west_piano" },
      { "id": "n_bridge", "name": "木桥", "lat": 30.2452, "lng": 120.1465, "radius_m": 20, "role": "west_piano" },
      { "id": "n_pavilion", "name": "湖心亭", "lat": 30.2460, "lng": 120.1490, "radius_m": 30, "role": "shared" }
    ],
    "edges": [
      { "from": "n_west_gate", "to": "n_forest", "distance_m": 320,
        "polyline": [[30.2434, 120.1418], [30.2440, 120.1429]] },
      { "from": "n_forest", "to": "n_bridge", "distance_m": 260,
        "polyline": [{ "lat": 30.2448, "lng": 120.1450 }] },
      { "from": "n_bridge", "to": "n_pavilion", "distance_m": 220,
        "polyline": [] }
    ]
  },
  "music_graph": {
    "initial_segment": "seg_intro_piano",
    "segments": {
      "seg_intro_piano": {
        "bars": 8,
        "loop_mode": "random_variation",
        "pool": ["piano_theme_a.ogg", "piano_var_a1.ogg", "piano_var_a2.ogg"],
        "pickup_beats": 0,
        "tail_ms": 2400
      },
      "seg_bridge_build": {
        "bars": 8,
        "loop_mode": "loop",
        "stems": ["harp_bridge.ogg"]
      },
      "seg_chorus_reunion": {
        "bars": 16,
        "loop_mode": "play_once_then_outro",
        "outro_segment": "seg_outro",
        "stems": ["piano_chorus.ogg", "cello_chorus.ogg", "drums_chorus.ogg", "vocal_chorus.ogg"]
      },
      "seg_outro": {
        "bars": 4,
        "loop_mode": "play_once_then_outro",
        "stems": ["piano_outro.ogg"]
      }
    },
    "transitions": [
      {
        "from": "seg_intro_piano",
        "to": "seg_bridge_build",
        "quantize": "next_bar",
        "bridge_clip": "fill_harp_2beat.ogg",
        "crossfade_ms": 150
      }
    ]
  },
  "triggers": [
    {
      "id": "trg_enter_forest",
      "type": "zone_enter",
      "target_node": "n_forest",
      "hysteresis_m": 8,
      "conditions": {
        "weather": ["any"],
        "sun_phase": ["dusk"],
        "speed_mps": [0.4, 3.0],
        "direction": "forward",
        "edge": { "from": "n_west_gate", "to": "n_forest" },
        "progress_m": [280, 320]
      },
      "actions": [
        { "cmd": "set_stem_gain", "stem": "ambient_pad", "value_db": -3, "ramp_ms": 4000 },
        { "cmd": "set_reverb_wet", "bus": "master", "value": 0.45, "ramp_ms": 3000 }
      ]
    },
    {
      "id": "trg_progress_fill",
      "type": "route_progress",
      "conditions": { "edge": { "from": "n_forest", "to": "n_bridge" },
                     "progress_m": [120, 220], "weather": ["clear", "cloudy"],
                     "stationary_ms": 5000, "stationary_speed_mps": 0.5 },
      "actions": [{ "cmd": "goto_segment", "segment": "seg_bridge_build" }]
    },
    {
      "id": "trg_proximity_blend",
      "type": "rtpc_continuous",
      "source": "peer_distance_m",
      "range": [300, 30],
      "mapping": "curve_exp",
      "action": { "cmd": "set_stem_gain", "stem": "peer_cello_ghost", "target_db": [-60, -6] }
    },
    {
      "id": "trg_reunion_chorus",
      "type": "multiplayer_rendezvous",
      "target_node": "n_pavilion",
      "max_peer_distance_m": 25,
      "sync_mode": "global_bar_align",
      "actions": [{ "cmd": "goto_segment", "segment": "seg_chorus_reunion" }]
    }
  ],
  "echo_slots": [
    {
      "node_id": "n_bridge",
      "max_duration_s": 8,
      "dsp_preset": "ethereal_memory_v1",
      "probability": 0.6,
      "max_concurrent": 1,
      "key_lock": "D_major"
    }
  ]
}
```
