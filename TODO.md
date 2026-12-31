# chartune 功能待办

基于 `2ae72e0` 的源码与配置静态核查整理。未勾选项是尚未实现或尚未接通的功能，不代表已经过运行验证。当前 Studio 能导入乐谱、检查、模拟和打包；Walk 能从已配置的服务下载作品，以离线音频按位置播放。以下优先级按用户能否完成一次完整行走排序，不等同于[产品路线图](docs/product.md#9-产品路线图mvp-验证与团队配置)的交付承诺。

## P0 · 跑通单人行走闭环

- [ ] **提供可播放的样例和本地 `.ctune` 导入。** Android、iOS 均已接通从系统文件选择器导入 Studio 导出的 `.ctune`，复制到应用私有离线目录，并复用 libctune 校验包结构、checksum 与分轨解码；成功后进入现有准备和播放流程。导入条目与在线作品隔离，iOS 仅按单人离线流程播放。Studio 已接入[单人样例《光径》](apps/studio-desktop/README.md#单人样例光径)，可创建包含三条原创合成分轨的工程并使用现有导出流程。仓库只提交样例乐谱和合成源码，未生成 WAV 或 `.ctune`；Studio → Walk 的端到端试听和导入尚未运行验证。参见 [Studio 导出](apps/studio-desktop/src/StudioController.cpp#L310)、[Android 本地导入](apps/walk-android/src/main/java/com/chartune/walk/SceneClient.kt#L51)、[iOS 本地导入](apps/walk-ios/SceneClient.swift#L170)。
- [x] **让 Studio 能新建、编辑和保存乐谱。** 可以从模板新建，在界面内按 JSON 分区编辑路线节点和边、乐段与分轨、基础触发器；保存后重新载入并刷新体检。乐谱编辑器会保留/写入 `music_graph.initial_segment`，避免 JSON 重排后改变开场乐段。源码已接通，尚未运行验证；当前不是可视化编排器。参见 [乐谱编辑器](apps/studio-desktop/qml/Main.qml#L128)。
- [ ] **让 Studio 的地图和模拟遵循真实路线。** Studio 现在按 `route_graph.edges` 的有向拓扑枚举可行分支，可在模拟栏选择分支。Studio 预览、体检和 libctune 共用 E5 编码、`[lat, lng]` 及 `{lat, lng}` 折线的边几何规则；仍使用内置矢量画布，尚未接入真实底图和路线服务。参见 [地图入口](apps/studio-desktop/src/main.cpp#L15)、[路线构建与插值](apps/studio-desktop/src/StudioController.cpp)。
- [x] **导出前验证音频可解码。** 导出会把暂存包加载到独立的停止状态引擎，由 `ctune_load_package` 统一执行结构、校验和与分轨解码检查；解码失败可报告未能加载的包内音频路径，失败前不会覆盖已有导出文件。源码已接通，尚未运行验证。参见 [资源体检](apps/studio-desktop/src/ScoreLint.cpp#L713)、[导出校验](apps/studio-desktop/src/PackageExporter.cpp#L457)。
- [ ] **让路线和环境条件实际驱动引擎。** libctune 已支持按有向路线边、边内 `progress_m`、方向、天气、太阳时段和速度范围匹配条件，`zone_enter` 和 `route_progress` 还可要求连续低速驻足。Studio 体检会校验条件，并可将模拟步速设为 0 来模拟驻足。未要求驻足的进度触发可用同一条边上的连续定位补判完整跨越，并过滤断更及异常跳点。Studio 已接入现有触发器的条件表单；重置预览或切换分支时会清空旧的触发和播放状态。Studio 会提示无法验证完走的路线和超出边长的触发起点；模拟时逐条指定边和折线段，区分重叠分支与同边折返。Walk 会在分支得分接近或同边折返位置难以区分时暂缓路线触发，只有连续可信的定位才享有原路线匹配优先权。完全重叠且缺乏区分依据的路线仍无法自动选边。参见 [乐谱解析](core/libctune/src/scheduler/scene.cpp)、[触发调度](core/libctune/src/scheduler/scheduler.cpp)。
- [x] **补齐切段和变奏语义。** libctune 已实现可重放随机/顺序变奏、`bridge_clip`、`pickup_beats` 和 `tail_ms`。单次乐段可用 `outro_segment` 显式指定主体结束后的乐段；待执行的触发切段优先，旧谱省略该字段时继续沿唯一有效出边退出。Studio 体检校验目标并提示歧义。源码已接通，尚未运行验证。参见 [乐段解析](core/libctune/src/scheduler/scene.cpp)、[切段与变奏](core/libctune/src/scheduler/scheduler.cpp)。
- [ ] **区分提前结束与真正完走，保存本次演奏。** Android、iOS 根据实际加载的单链乐谱按有向边排序预览节点，并检查起点、有序检查点、可信移动和多次终点定位，区分确认完走、提前结束和路线无法验证。结束页可将有界的环境、同伴更新/清除、主增益、暂停和继续事件通过 libctune bounce 重放为 16-bit WAV 后分享。暂停期间照常计时，不累计距离，WAV 保留等长静音且不推进音乐时钟。Android 上限为 4096 条、30 分钟，iOS 上限为 65,536 条、4 小时。两端在本地历史中保存作品、起止时间、距离、结束结果、事件计数及 WAV 导出状态，不保存定位样本或同伴位置。结束页可确认删除单条摘要，不影响当次 WAV 生成、分享或已导出的副本。仍未保存完整路线或触发记录，WAV 不包含 Echo 音频。参见 [Android 结束流程](apps/walk-android/src/main/java/com/chartune/walk/WalkViewModel.kt)、[iOS 结束与导出](apps/walk-ios/WalkViewModel.swift)、[iOS 分享](apps/walk-ios/ContentView.swift#L775)、[WAV 渲染接口](core/libctune/include/ctune_api.h#L292)。
- [ ] **提交可复现的 Walk iOS 工程。** 已新增 XcodeGen `project.yml`、应用 Info.plist 和资源目录，定义 Swift 源码成员、系统框架及 XCFramework 接入方式；实际 XCFramework 仍需在本地按 README 提供的命令生成，未提交二进制，也未运行工程生成、构建或真机验证。

## P1 · 完善线上分发、户外体验和互动

- [ ] **打通普通作品发布和身份入口。** 服务端可以查询和分发已发布作品，但没有作品登记、上传正式作品包、发布或版本管理接口，Studio 也没有发布入口。鉴权只验证外部提供的 JWT，没有用户可用的登录和令牌获取流程；Android 默认 API/WSS 地址是 `.example` 占位值。目标：创作者能用正式身份从 Studio 发布，听众能在配置好的 Walk 中发现和下载作品。参见 [API 路由](server/cmd/api/main.go#L175)、[Android 服务配置](apps/walk-android/README.md#L31)、[iOS 身份配置](apps/walk-ios/README.md#L84)。
- [ ] **补齐导航、离线地图和自由锚定。** 目前离线的是作品音频，不是街道地图；iOS 海外地图也只是路线示意。目标：支持前往起点的导航、偏航听觉提示、自由锚定作品的本地落位，以及断网时可用的路线地图。参见 [iOS 地图实现](apps/walk-ios/MapAdapter.swift#L294)、[地图与导航体验目标](docs/architecture.md#L79)。
- [ ] **完善锁屏行走和中断恢复。** Android 有前台服务，通知提供暂停/继续操作；音频焦点短暂丢失时暂停，恢复后按资格续播；通知动作仅关联当前进程中的行走会话，系统杀进程后不会伪装恢复旧会话。iOS 已在系统音频中断时暂停，并在系统允许且仍具备恢复资格时继续。两端在暂停和结束时停止定位，并为发现、准备、创作、行走和录轨配置不同定位策略。Android 发现页优先网络低频定位；进入创作后不向目录、天气、同伴或行走引擎发送创作坐标，录轨用位置前台服务且需精确权限，从开始后的新采样起算。仍需完善进程重启后的恢复行为、系统权限变更边界，并在真机上验证后台行走和录轨。长作品还需要有界的分轨缓存：当前核心会在加载时把全部引用分轨解码进内存。参见 [Android 前台服务](apps/walk-android/src/main/java/com/chartune/walk/WalkForegroundService.kt#L16)、[iOS 定位](apps/walk-ios/LocationManager.swift#L36)、[iOS 停止行走](apps/walk-ios/WalkViewModel.swift#L448)、[分轨解码](core/libctune/src/audio/stem_source_miniaudio.cpp#L39)。
- [ ] **把双人位置交换升级为同步演奏。** 现在能交换 `peer_state`、显示同伴距离，并各自在本地触发相遇乐段；没有完整的房间生命周期、角色与就绪大厅、共享起始时钟或预约副歌指令。目标：双方就绪后在同一节拍网格开始，不依赖各自收到位置消息的时刻决定副歌。参见 [Sync 消息](server/internal/ws/ws.go#L41)、[本地相遇调度](core/libctune/src/scheduler/scheduler.cpp#L331)。
- [ ] **完善 Echo 沿途发现、音乐融合和审核。** 录制、上传、近距离播放、私密自听和审核接口已存在；行走时会按位移门槛刷新附近回声并保留近距离自动播放，但回放仍不会对齐乐谱 Echo 插槽或小节。举报能提交，但没有处理工作台。目标：长路线也能发现沿途回声；符合条件的回声能在指定乐段混入；审核结果和举报能被跟踪、处理。参见 [iOS 附近回声](apps/walk-ios/EchoController.swift#L102)、[Android 距离触发](apps/walk-android/src/main/java/com/chartune/walk/EchoController.kt#L213)、[Echo 插槽解析](core/libctune/src/scheduler/scene.cpp#L200)、[Echo 路由](server/cmd/api/main.go#L193)。
- [ ] **让 UGC 草稿变成可试听、可交付的作品。** 两端已支持录轨、打点、保存草稿，但模板分轨没有随安装提供，也没有内置下载。提交只上传 `score.json` 和 `manifest.json`，语音、照片不会随分享传递，也不会生成可播放的 `.ctune` 或进入发现目录。目标：提供模板素材，按明确的分享范围包含标记媒体，并让收件人打开可播放作品。参见 [UGC 试听与提交](apps/walk-ios/README.md#L123)、[Android 草稿上传](apps/walk-android/src/main/java/com/chartune/walk/UGCViewModel.kt#L551)、[服务端可上传文件](server/cmd/api/ugc.go#L38)。
- [ ] **把行走统计接入 Walk 和创作者后台。** 服务端已有会话、事件和聚合分析接口，两端尚未接入实际行走的创建、事件上报和结束，仓库也没有创作者 Web 后台。目标：在用户知情选择后上报必要事件，区分完走与提前结束，并提供创作者可查看的统计结果。参见 [会话及统计路由](server/cmd/api/main.go#L202)、[服务端接入边界](server/README.md#L60)。

## 后续规划

付费专辑、Studio Pro 订阅、跨城共创、头部追踪和手表独立播放等保留在[产品路线图](docs/product.md#9-产品路线图mvp-验证与团队配置)，不作为当前单人闭环的阻塞项。`.ctune` 的当前兼容格式以[格式说明](docs/ctune-format.md#当前兼容范围)为准。
