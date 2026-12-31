# chartune Studio（桌面端）

Qt 6 Quick/QML 桌面空间乐谱工具。当前工作区提供乐谱新建、编辑、保存和导入，支持路线与触发器检查、虚拟行人模拟、音频播放及 `.ctune` 本地导出。

## 目录与入口

| 路径 | 职责 |
| --- | --- |
| `CMakeLists.txt` | Qt Quick、共享 `libctune` 和可选地图依赖的构建配置。 |
| `qml/Main.qml` | 主窗口、地图/检查器布局、模拟控制与导入/导出对话框。 |
| `src/main.cpp` | Qt 应用入口、QML 类型注册及默认地图适配器注册。 |
| `src/StudioController.{h,cpp}` | QML 可见的乐谱、模拟、环境、播放与状态控制。 |
| `src/MapAdapter.h`、`src/CanvasMapAdapter.{h,cpp}` | 地图适配接口与默认矢量画布。 |
| `src/ScoreLint.{h,cpp}` | 乐谱结构、节点、触发器与资源检查。 |
| `src/PackageExporter.{h,cpp}` | 收集工程资源并导出 `.ctune` 包。 |

## 当前工作流

1. 打开现有 `score.json`，或选择“新建乐谱”。使用“编辑乐谱”按 JSON 分区修改作品信息、路线节点与边、乐段与分轨、触发器。保存后会重新载入地图与预览并刷新体检结果；未通过体检的草稿也可保存，但无法导出。分轨文件仍需单独放入乐谱所在目录或其 `audio/` 子目录。
2. 在乐谱编辑器的 `triggers` 分区先建立触发器，再点“编辑触发条件”填写有向边、进度、方向、速度、天气、太阳时段或驻足条件。表单只更新当前触发器条件的草稿，不会改其动作或未知字段，也不会直接保存文件。“自动体检”报告错误和警告。
3. 设置参考步速、模拟天气和时刻，驱动虚拟行人观察状态与播放变化。
4. 通过导出对话框生成 `.ctune` 包。

导出前应处理阻止导出的错误，并确保乐谱引用的音频资源确实存在。包格式及当前兼容范围见[空间乐谱格式](../../docs/ctune-format.md)。Studio 的文件布局和检查规则以 `ScoreLint.cpp`、`PackageExporter.cpp` 与 `core/libctune` 解析器为准。

## 单人样例《光径》

点“创建样例…”并选择可写的本地父文件夹。Studio 根据内置的[样例乐谱](demo/score.json)和原创合成代码生成 `score.json`、`audio/walk.wav`、`audio/texture.wav` 和 `audio/outro.wav`，体检后放入新的 `chartune-demo-*` 目录并打开乐谱。不覆盖已有工程，也不需要联网或下载音源。

1. 点“引擎播放”，再点“开始模拟”：沿路线向前时加入第二条分轨。
2. 到转弯处把步速设为 0，保持模拟运行至少 3 秒，试听驻足混响。恢复步速后，离开该处时取消混响；进入终点区域后切到单次收尾乐段。
3. 点“导出 .ctune”，在 [Walk Android](../walk-android/README.md) 或 [Walk iOS](../walk-ios/README.md) 的发现页用系统文件选择器导入。**样例坐标只用于模拟，不是实地导航建议。要用手机实地完走，请先把节点、边距和进度条件改成确认安全的步行路线，再重新导出。**

仓库提供样例乐谱和音频生成源码，不附带生成后的 WAV 或 `.ctune`；尚未运行验证。

## 路线预览与模拟

地图和虚拟行人使用同一条已选分支的折线。每次模拟定位都会将乐谱中的边序号和归一化后的折线段序号一起交给引擎。路线分支重叠或同一条边折返时，进度条件只匹配当前走过的那一段。起点使用第一段，恰好走到交点时使用来向段。未指定路线条件的地理围栏仍按实际距离触发。

切换分支、点击“重置预览”或走完全程后再次开始模拟，都会把行人和模拟时钟退回起点，清除旧的触发与待切段状态。若正在播放，引擎会从开场乐段重新启动。Studio 与 libctune 共用边几何处理：`route_graph.edges[].polyline` 可用 `[lat, lng]` 或 `{lat, lng}` 点数组（允许只给中间点），也可用 E5 编码字符串。E5 折线须按 `from → to` 排列，至少包含两个点，且首尾各距对应节点不超过 25 米；通过检查后，首尾会贴合节点坐标。字符串解码失败或不符合这些条件时，回退为两节点间的直线。

体检按归一化后的折线长度核对 `distance_m`，而不是把弯路与节点间直线长度比较。体检还会提示超出边长的触发起点、没有可匹配折线段的边，以及 Walk 无法验证完走的路线（不是单一有向链，或节点间直线距离之和不足 30 米）。这些警告不阻止导出。当前预览仍使用内置矢量画布，不在线查询底图或规划路线。

## 构建边界

- 需要 CMake 3.22+、C++20 和 Qt 6.5+ 的 `Quick`、`QuickControls2` 组件。
- Studio 通过 CMake 子目录复用 `core/libctune`。
- 默认关闭 `CTUNE_STUDIO_WITH_MAPLIBRE`，使用内置 `CanvasMapAdapter`；`CTUNE_STUDIO_DEPLOY_QT` 用于 Linux Qt 运行时部署，要求 Qt 6.8+。
- CMake 中保留可选 QMapLibre 构建入口；该选项不代表默认构建已启用 MapLibre 地图实现。

## 本地构建

在仓库根目录执行以下命令。需要已安装 CMake 3.22+、C++20 编译器和 Qt 6.5+ 的 `Quick`、`QuickControls2` 组件。

```sh
cmake -S apps/studio-desktop -B /tmp/chartune-studio-build -DCMAKE_BUILD_TYPE=Release
cmake --build /tmp/chartune-studio-build --parallel
```

本地配置与发布产物见[构建与发布说明](../../docs/build-and-release.md)。本项目没有独立的 Studio 自动化 UI/E2E 测试目录；核心库测试与服务端测试入口见各自模块说明。构建不等同于测试通过。
