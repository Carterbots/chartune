import CoreLocation
import SwiftUI
import UniformTypeIdentifiers

struct ContentView: View {
    @StateObject private var viewModel: WalkViewModel

    @MainActor
    init(config: AppConfig = .fromBundle()) {
        _viewModel = StateObject(wrappedValue: WalkViewModel(config: config))
    }

    var body: some View {
        NavigationStack {
            ZStack {
                Color.abyssBlack.ignoresSafeArea()
                switch viewModel.phase {
                case .discovering:
                    DiscoveryView(viewModel: viewModel)
                case .preparing:
                    if let scene = viewModel.selectedScene {
                        PreparationView(viewModel: viewModel, scene: scene)
                    }
                case .walking, .paused:
                    WalkingView(viewModel: viewModel)
                case .finished(let outcome):
                    FinishedView(viewModel: viewModel, outcome: outcome)
                }
            }
            .navigationBarHidden(true)
        }
        .onAppear { viewModel.startDiscovery() }
        .alert("提示", isPresented: Binding(
            get: { viewModel.errorMessage != nil },
            set: { if !$0 { viewModel.errorMessage = nil } }
        )) {
            Button("知道了", role: .cancel) { viewModel.errorMessage = nil }
        } message: {
            Text(viewModel.errorMessage ?? "")
        }
    }
}

// MARK: - Discovery

private struct DiscoveryView: View {
    @ObservedObject var viewModel: WalkViewModel
    @State private var showsUGC = false
    @State private var showsPackagePicker = false

    // Host projects need not declare a custom UTI. Files providers may
    // report an unregistered .ctune as generic data or a ZIP archive.
    private static var packageType: UTType {
        guard let type = UTType(filenameExtension: "ctune"), !type.isDynamic else { return .data }
        return type
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: WalkLayout.sectionSpacing) {
                header
                mapCard
                localImportControl
                ugcCard
                catalogueHeader
                if let message = viewModel.discoveryMessage {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(Color.textMuted)
                }
                ForEach(viewModel.scenes) { scene in
                    Button {
                        viewModel.select(scene: scene)
                    } label: {
                        SceneCard(scene: scene, isDownloaded: viewModel.isDownloaded(scene),
                                  distanceM: scene.distanceMeters(from: viewModel.userCoordinate))
                    }
                    .buttonStyle(.plain)
                    .disabled(viewModel.isImportingPackage)
                }
                if !viewModel.locationManager.isAuthorized {
                    authorizationNotice
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(WalkLayout.pagePadding)
        }
        .fileImporter(isPresented: $showsPackagePicker, allowedContentTypes: [Self.packageType]) { result in
            switch result {
            case .success(let url):
                viewModel.importPackage(at: url)
            case .failure(let error):
                let fileError = error as NSError
                guard fileError.domain != NSCocoaErrorDomain
                        || fileError.code != NSUserCancelledError else { return }
                viewModel.errorMessage = "无法选择文件：\(error.localizedDescription)"
            }
        }
        .fullScreenCover(isPresented: $showsUGC) {
            UGCView(viewModel: viewModel.ugcViewModel,
                    mapAdapter: viewModel.currentMapAdapter(),
                    userCoordinate: viewModel.userCoordinate)
        }
    }

    @ViewBuilder
    private var localImportControl: some View {
        if viewModel.isImportingPackage {
            ProgressView("正在导入并校验离线包…")
                .tint(Color.dawnAmber)
                .foregroundStyle(Color.textPrimary)
        } else {
            Button {
                showsPackagePicker = true
            } label: {
                WalkActionLabel(title: "导入 .ctune 文件", symbol: "doc.badge.plus")
            }
            .buttonStyle(.bordered)
            .tint(Color.auroraTeal)
        }
    }

    private var catalogueHeader: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                catalogueTitle.fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                refreshControls
            }
            VStack(alignment: .leading, spacing: 4) {
                catalogueTitle
                refreshControls
            }
        }
    }

    private var catalogueTitle: some View {
        Text("附近与离线作品")
            .font(.headline)
            .foregroundStyle(Color.textPrimary)
    }

    private var refreshControls: some View {
        HStack(spacing: 8) {
            if viewModel.isDiscovering { ProgressView().tint(Color.dawnAmber) }
            Button(action: viewModel.refreshCatalogue) {
                Text("刷新").frame(minHeight: WalkLayout.minimumActionHeight)
            }
            .tint(Color.dawnAmber)
            .disabled(viewModel.isDiscovering)
        }
    }

    private var ugcCard: some View {
        Button {
            showsUGC = true
        } label: {
            HStack(spacing: WalkLayout.itemSpacing) {
                Image(systemName: "music.note.house.fill")
                    .font(.title2)
                    .foregroundStyle(Color.echoViolet)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 4) {
                    Text("把这条路写成歌")
                        .font(.headline)
                        .foregroundStyle(Color.textPrimary)
                    Text("选个风格，走一遍，沿途打点，生成只属于这条路的歌")
                        .font(.subheadline)
                        .foregroundStyle(Color.textMuted)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right")
                    .foregroundStyle(Color.textMuted)
                    .accessibilityHidden(true)
            }
            .modifier(WalkPanel(borderColor: Color.echoViolet.opacity(0.45)))
        }
        .buttonStyle(.plain)
        .disabled(viewModel.isImportingPackage)
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("chartune")
                .font(.largeTitle.weight(.semibold))
                .foregroundStyle(Color.textPrimary)
            Text("径音 · 城市是唱片，你是唱针")
                .font(.subheadline)
                .foregroundStyle(Color.dawnAmber)
        }
    }

    private var mapCard: some View {
        let scene = viewModel.scenes.first
        return viewModel.currentMapAdapter().mapView(
            nodes: scene?.nodes ?? [],
            userCoordinate: viewModel.userCoordinate,
            peerCoordinate: nil)
            .modifier(WalkMapFrame(height: WalkLayout.discoveryMapHeight))
    }

    private var authorizationNotice: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("需要定位权限")
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            Text("定位用于发现附近作品、按路线播放音乐和制作路线。行走或录轨时，锁屏后也会继续定位。")
                .font(.subheadline)
                .foregroundStyle(Color.textMuted)
            switch viewModel.locationManager.authorizationStatus {
            case .notDetermined:
                Button {
                    viewModel.locationManager.requestAuthorization()
                } label: {
                    Text("允许定位").frame(minHeight: WalkLayout.minimumActionHeight)
                }
                .buttonStyle(.borderedProminent)
                .tint(Color.dawnAmber)
                .foregroundStyle(Color.abyssBlack)
            case .denied:
                Text("定位权限已关闭。请在系统设置的「隐私与安全性 → 定位服务」中允许径音使用定位。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            case .restricted:
                Text("此设备限制了定位，无法在径音中请求权限。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            case .authorizedAlways, .authorizedWhenInUse:
                EmptyView()
            @unknown default:
                Text("暂时无法获取定位权限状态。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            }
        }
        .modifier(WalkPanel())
    }
}

private struct SceneCard: View {
    let scene: WalkScene
    let isDownloaded: Bool
    let distanceM: Double?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: WalkLayout.itemSpacing) {
                    title.fixedSize(horizontal: true, vertical: false)
                    Spacer(minLength: 0)
                    modeBadge.fixedSize(horizontal: true, vertical: false)
                }
                VStack(alignment: .leading, spacing: 8) {
                    title
                    modeBadge
                }
            }
            Text(scene.subtitle)
                .font(.subheadline)
                .foregroundStyle(Color.textMuted)
            if isDownloaded {
                Label(scene.isLocalImport ? "本地导入" : "已下载",
                      systemImage: scene.isLocalImport ? "doc.fill" : "arrow.down.circle.fill")
                    .font(.caption)
                    .foregroundStyle(Color.auroraTeal)
            }
            metadata
        }
        .modifier(WalkPanel(borderColor: .contourLine))
    }

    private var title: some View {
        Text(scene.title)
            .font(.title3.weight(.semibold))
            .foregroundStyle(Color.textPrimary)
    }

    private var modeBadge: some View {
        Text(scene.mode.displayName)
            .font(.caption.weight(.medium))
            .foregroundStyle(Color.abyssBlack)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Color.dawnAmber, in: Capsule())
    }

    private var metadata: some View {
        WalkMetricLayout(alignment: .leading) {
            Label("全长 \(formatDistance(scene.totalDistanceM))",
                  systemImage: "point.topleft.down.to.point.bottomright.curvepath")
            Label(scene.isDuo ? "双人" : "单人",
                  systemImage: scene.isDuo ? "person.2" : "person")
            Label(scene.recommendedTime, systemImage: "sunset")
            if let distanceM {
                Label("距起点 \(formatDistance(distanceM))", systemImage: "location")
            }
        }
        .font(.caption)
        .foregroundStyle(Color.textMuted)
    }
}

// MARK: - Preparation

private struct PreparationView: View {
    @ObservedObject var viewModel: WalkViewModel
    let scene: WalkScene
    @Environment(\.openURL) private var openURL
    @State private var roomId: String = ""
    @State private var pendingDirections: GeoCoordinate?
    @State private var showsOfflineRoute: Bool

    init(viewModel: WalkViewModel, scene: WalkScene) {
        self.viewModel = viewModel
        self.scene = scene
        _showsOfflineRoute = State(initialValue: scene.offlineRoute != nil || scene.isLocalImport)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: WalkLayout.sectionSpacing) {
                Button {
                    viewModel.backToDiscovery()
                } label: {
                    Label("返回发现", systemImage: "chevron.left")
                        .frame(minHeight: WalkLayout.minimumActionHeight)
                        .foregroundStyle(Color.dawnAmber)
                }
                VStack(alignment: .leading, spacing: 6) {
                    Text(scene.title)
                        .font(.largeTitle.weight(.semibold))
                        .foregroundStyle(Color.textPrimary)
                    Text(scene.subtitle)
                        .foregroundStyle(Color.textMuted)
                }
                preparationMap
                routeSummary
                startDirections
                routeGuidanceControl
                nodeList
                safetyNotice
                offlinePackageControls
                if scene.isDuo && !scene.isLocalImport {
                    duoRoomField
                }
                startButton
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(WalkLayout.pagePadding)
        }
    }

    private var preparationMap: some View {
        VStack(alignment: .leading, spacing: 8) {
            WalkChoiceGroup(title: "地图显示", selection: $showsOfflineRoute,
                            options: [false, true], label: { $0 ? "离线路线图" : "节点地图" })
            if showsOfflineRoute {
                offlineMap
            } else {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    viewModel.currentMapAdapter().mapView(
                        nodes: scene.nodes,
                        echoes: viewModel.echoController.nearbyEchoes,
                        userCoordinate: viewModel.preparationFix?.coordinate,
                        peerCoordinate: nil)
                        .modifier(WalkMapFrame(height: WalkLayout.preparationMapHeight))
                }
                Text(scene.hasPackage && !viewModel.isDownloaded(scene)
                     ? "仅显示目录位置，下载后可查看包内路线。" : "仅显示节点位置，不代表行走顺序。")
                    .font(.caption)
                    .foregroundStyle(Color.textMuted)
            }
        }
    }

    @ViewBuilder
    private var offlineMap: some View {
        switch scene.offlineRoute {
        case .available(let route):
            TimelineView(.periodic(from: .now, by: 1)) { _ in
                let fix = viewModel.preparationFix
                VStack(alignment: .leading, spacing: 8) {
                    viewModel.currentMapAdapter().offlineRouteView(route: route, userCoordinate: fix?.coordinate)
                        .modifier(WalkMapFrame(height: WalkLayout.preparationMapHeight))
                        .accessibilityLabel("离线路线图，共 \(route.lines.count) 条路段")
                    Text("上北下南 · 仅示意乐谱路线，不含街道底图或导航。")
                    if route.lines.contains(where: \.isChord) {
                        Text("虚线表示按两端节点直连的路段，不代表实际道路。")
                    }
                    Label(fix == nil ? "暂无新定位，仅显示路线" : "青色圆点表示图内的当前位置",
                          systemImage: fix == nil ? "location.slash" : "location.fill")
                        .foregroundStyle(fix == nil ? Color.textMuted : Color.auroraTeal)
                }
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            }
        case .unavailable(let reason):
            Label(offlineMapMessage(reason), systemImage: "map")
                .font(.subheadline)
                .foregroundStyle(Color.textMuted)
                .modifier(WalkPanel())
        case nil:
            VStack(alignment: .leading, spacing: 8) {
                if viewModel.isPreparingPackage {
                    ProgressView("正在读取乐谱路线…").tint(Color.dawnAmber)
                } else if viewModel.isDownloaded(scene) {
                    Text("旧版缓存尚未保存路线，可从本机离线包重新读取。")
                    Button(action: viewModel.readSelectedPackagePreview) {
                        WalkActionLabel(title: "读取包内路线", symbol: "map")
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
                } else {
                    Text("下载并校验离线包后，才能查看乐谱路线。")
                    Button(action: viewModel.downloadSelectedScene) {
                        WalkActionLabel(title: "下载离线包", symbol: "arrow.down.circle")
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
                }
            }
            .font(.subheadline)
            .foregroundStyle(Color.textMuted)
            .modifier(WalkPanel())
        }
    }

    private func offlineMapMessage(_ reason: OfflineRoutePreview.Unavailable) -> String {
        switch reason {
        case .noEdges: return "乐谱中没有可绘制的路段。"
        case .invalidGraph: return "乐谱的路段或节点引用无效，无法显示完整路线。"
        case .tooLarge: return "乐谱路线超过离线预览上限，无法显示完整路线。"
        case .needsPlacement: return "自由锚定作品尚未落位，暂无固定路线图。"
        }
    }

    private var startDirections: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("前往起点")
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            if let destination = scene.navigationStart {
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    Text(startDirectionsSummary(to: destination))
                        .font(.subheadline)
                        .foregroundStyle(Color.textMuted)
                }
                Button { pendingDirections = destination } label: {
                    WalkActionLabel(title: "使用 Apple 地图规划步行路线", symbol: "figure.walk")
                }
                .buttonStyle(.bordered)
                .tint(Color.auroraTeal)
                .disabled(viewModel.isPreparingPackage)
            } else {
                let downloaded = viewModel.isDownloaded(scene)
                Text(scene.checkedNavigationStart == true ? "这份乐谱没有可用于导航的固定起点。"
                     : downloaded ? "这份离线包尚未确认起点。" : "下载离线包后，按乐谱确认起点。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
                if downloaded && scene.checkedNavigationStart != true {
                    Button(action: viewModel.readSelectedPackagePreview) {
                        WalkActionLabel(title: "读取包内起点", symbol: "location")
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
                    .disabled(viewModel.isPreparingPackage)
                }
            }
        }
        .modifier(WalkPanel())
        .alert("打开 Apple 地图？", isPresented: Binding(
            get: { pendingDirections != nil },
            set: { if !$0 { pendingDirections = nil } }
        ), presenting: pendingDirections) { destination in
            Button("打开地图") {
                guard viewModel.phase == .preparing, !viewModel.isPreparingPackage,
                      viewModel.selectedScene?.id == scene.id,
                      destination == viewModel.selectedScene?.navigationStart,
                      let url = MapAdapterFactory.walkingDirectionsURL(to: destination) else { return }
                openURL(url) { accepted in
                    if !accepted { viewModel.errorMessage = "无法打开 Apple 地图" }
                }
            }
            Button("取消", role: .cancel) { }
        } message: { _ in
            Text("仅将乐谱起点坐标交给地图，不发送你在径音中的当前位置。")
        }
    }

    private func startDirectionsSummary(to destination: GeoCoordinate) -> String {
        guard let fix = viewModel.preparationFix else {
            return "等待新定位。仍可在地图中查看步行路线。"
        }
        let distance = fix.coordinate.distanceMeters(to: destination)
        let suffix = distance > max(10, fix.horizontalAccuracyM)
            ? " · \(fix.coordinate.cardinalDirection(to: destination))" : ""
        return "直线距起点 \(formatDistance(distance))\(suffix)"
    }

    private var routeSummary: some View {
        WalkMetricLayout(alignment: .leading) {
            summaryItem(title: "全长", value: formatDistance(scene.totalDistanceM))
            summaryItem(title: "最佳时间", value: scene.recommendedTime)
            summaryItem(title: "人数",
                        value: scene.isDuo ? "双人" : "单人")
            summaryItem(title: "天气",
                        value: viewModel.weather.weatherCode.displayName)
        }
    }

    private func summaryItem(title: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title)
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            Text(value)
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
        }
    }

    private var nodeList: some View {
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array(scene.nodes.enumerated()), id: \.element.id) {
                index, node in
                HStack(spacing: 12) {
                    Circle()
                        .fill(index == scene.nodes.count - 1
                              ? Color.auroraTeal : Color.dawnAmber)
                        .frame(width: 10, height: 10)
                    Text(node.name)
                        .foregroundStyle(Color.textPrimary)
                    Spacer()
                    Text(node.role)
                        .font(.caption)
                        .foregroundStyle(Color.textMuted)
                }
            }
        }
        .modifier(WalkPanel())
    }

    private var duoRoomField: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("双人房间口令")
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            Text("和同伴输入同一口令，你们将在终点相遇时听到同一小节的副歌。")
                .font(.subheadline)
                .foregroundStyle(Color.textMuted)
            TextField("例如 sunset-42", text: $roomId)
                .textFieldStyle(.roundedBorder)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
        }
        .modifier(WalkPanel())
    }

    private var routeGuidanceControl: some View {
        VStack(alignment: .leading, spacing: 8) {
            Toggle("偏航听觉提示", isOn: Binding(
                get: { viewModel.routeGuidanceEnabled },
                set: { viewModel.setRouteGuidanceEnabled($0) }
            ))
            .font(.headline)
            .foregroundStyle(Color.textPrimary)
            .tint(Color.auroraTeal)
            .disabled(!viewModel.canEnableRouteGuidance || viewModel.isPreparingPackage)
            if !viewModel.canEnableRouteGuidance {
                Text("需先确认固定起点和可用的离线路线图。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            }
            Text("走上路线后，持续偏离时会响起提示音。左右声道表示乐谱路线的大致方位，方向不明时居中。直连线不一定是道路，请勿按提示音直接转向。")
                .font(.footnote)
                .foregroundStyle(Color.textMuted)
        }
        .modifier(WalkPanel())
    }

    private var safetyNotice: some View {
        Label("建议开启耳机通透模式。出发后请收起手机，把眼睛留给风景。",
              systemImage: "ear.and.waveform")
            .font(.subheadline)
            .foregroundStyle(Color.rainBlue)
    }

    @ViewBuilder
    private var offlinePackageControls: some View {
        if scene.hasPackage {
            let downloaded = viewModel.isDownloaded(scene)
            let hasUpdate = viewModel.packageUpdate(for: scene) != nil
            if viewModel.isPreparingPackage {
                ProgressView("正在准备离线包…")
                    .tint(Color.dawnAmber)
                    .foregroundStyle(Color.textPrimary)
            } else if !downloaded || hasUpdate {
                Button {
                    viewModel.downloadSelectedScene()
                } label: {
                    WalkActionLabel(title: hasUpdate ? "更新离线包" : "下载离线包",
                                    symbol: "arrow.down.circle")
                }
                .buttonStyle(.bordered)
                .tint(Color.auroraTeal)
            } else {
                Label(scene.isLocalImport ? "已导入，可离线单人出发"
                      : "乐谱和音频已下载，可离线播放", systemImage: "checkmark.circle")
                    .font(.subheadline)
                    .foregroundStyle(Color.auroraTeal)
            }
        }
    }

    private var startButton: some View {
        Button {
            viewModel.startWalk(roomId: roomId.isEmpty ? nil : roomId)
        } label: {
            Text(!scene.isLocalImport && scene.hasPackage && !viewModel.isDownloaded(scene)
                 ? "下载并出发" : "开始音乐行走")
                .font(.headline)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity, minHeight: WalkLayout.minimumActionHeight)
        }
        .buttonStyle(.borderedProminent)
        .tint(Color.dawnAmber)
        .foregroundStyle(Color.abyssBlack)
        .disabled(viewModel.isPreparingPackage)
    }
}

// MARK: - Walking (eyes-free minimal interface)

private struct WalkingView: View {
    @ObservedObject var viewModel: WalkViewModel
    @State private var showsEchoRecord = false
    @State private var showsEchoList = false

    var body: some View {
        VStack(spacing: 0) {
            WalkSessionScroll {
                BreathingWaveform(isPlaying: viewModel.phase == .walking)
                VStack(spacing: 8) {
                    Text(viewModel.selectedScene?.title ?? "chartune")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Color.textPrimary)
                    Text(segmentLabel)
                        .font(.subheadline)
                        .foregroundStyle(Color.dawnAmber)
                    Text(viewModel.phase == .paused
                         ? "行走已暂停，照常计时，不计距离。导出的 WAV 会保留这段静音。"
                         : "请收起手机，把眼睛留给风景")
                        .font(.footnote)
                        .foregroundStyle(Color.textMuted)
                }
                .multilineTextAlignment(.center)
                statsGrid
                if viewModel.phase == .walking && viewModel.isOffRoute && !viewModel.hasArrived {
                    Label("已偏离乐谱路线，请先留意周围路况。", systemImage: "ear.and.waveform")
                        .font(.subheadline)
                        .foregroundStyle(Color.dawnAmber)
                        .multilineTextAlignment(.center)
                }
                if viewModel.hasArrived {
                    Text("已到达终点，可继续聆听，准备好后点「结束」。")
                        .font(.footnote)
                        .foregroundStyle(Color.textMuted)
                        .multilineTextAlignment(.center)
                }
                if let scene = viewModel.selectedScene, scene.isDuo, !scene.isLocalImport {
                    let peerDistance = viewModel.peerCoordinate == nil ? -1 : viewModel.playback.peerDistanceM
                    PeerRadar(peerDistanceM: peerDistance)
                }
                if viewModel.selectedScene?.isLocalImport != true { echoBar }
            }
            controls
                .padding(.horizontal, WalkLayout.activePadding)
                .padding(.vertical, WalkLayout.itemSpacing)
                .background(Color.charcoalPanel)
        }
        .sheet(isPresented: $showsEchoRecord) {
            EchoRecordView(controller: viewModel.echoController, onStartRecording: {
                _ = viewModel.beginEchoRecording()
            })
        }
        .sheet(isPresented: $showsEchoList) {
            EchoListView(controller: viewModel.echoController)
        }
    }

    /// Echo entry points kept to two large targets: eyes-free
    /// walking should not demand reading (docs/architecture.md §5.2).
    private var echoBar: some View {
        VStack(spacing: 8) {
            if viewModel.echoController.playingEchoId != nil {
                Label("正在播放一段时空回声",
                      systemImage: "waveform.circle.fill")
                    .font(.caption)
                    .foregroundStyle(Color.echoViolet)
            } else if let nearest
                        = viewModel.echoController.nearestEchoDistanceM {
                Label("最近的回声在 \(formatDistance(nearest)) 外",
                      systemImage: "waveform.circle")
                    .font(.caption)
                    .foregroundStyle(Color.echoViolet.opacity(0.85))
            }
            WalkEchoActions(recordTitle: "录回声",
                            listTitle: "附近回声 \(viewModel.echoController.nearbyEchoes.count)",
                            onRecord: {
                                showsEchoRecord = viewModel.beginEchoRecording()
                            }, onList: { showsEchoList = true },
                            recordEnabled: viewModel.phase == .walking &&
                                viewModel.userCoordinate != nil)
        }
        .multilineTextAlignment(.center)
    }

    private var segmentLabel: String {
        let playback = viewModel.playback
        if playback.segmentId.isEmpty {
            return "正在进入第一小节…"
        }
        return "乐段 \(playback.segmentId) · 第 \(playback.barIndex + 1) 小节"
    }

    private var statsGrid: some View {
        WalkMetricLayout(alignment: .center) {
            stat(title: "已走", value: formatDistance(viewModel.walkedDistanceM))
            stat(title: "用时", value: formatDuration(viewModel.elapsedSeconds))
            stat(title: "最近节点",
                 value: viewModel.playback.nearestNodeId.isEmpty
                     ? "—"
                     : formatDistance(viewModel.playback.distanceToNearestNodeM))
            stat(title: "天光", value: viewModel.playback.sunPhaseName)
        }
    }

    private func stat(title: String, value: String) -> some View {
        VStack(spacing: 4) {
            Text(value)
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            Text(title)
                .font(.caption)
                .foregroundStyle(Color.textMuted)
        }
    }

    private var controls: some View {
        WalkActionPair {
            Button {
                if viewModel.phase == .walking {
                    viewModel.pauseWalk()
                } else {
                    viewModel.resumeWalk()
                }
            } label: {
                WalkActionLabel(title: viewModel.phase == .walking ? "暂停行走" : "继续行走",
                                symbol: viewModel.phase == .walking ? "pause.fill" : "play.fill")
            }
            .tint(Color.dawnAmber)

            Button(role: .destructive) {
                viewModel.finishWalk()
            } label: {
                WalkActionLabel(title: "结束", symbol: "stop.fill")
            }
            .tint(Color.textMuted)
        }
        .buttonStyle(.bordered)
    }
}

/// Decorative only: the slow breathing effect is independent of the
/// score and turns off when paused or Reduce Motion is on.
private struct BreathingWaveform: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let isPlaying: Bool
    private let barCount = 24
    private let accentStride = 6
    private let breathDuration = 1.6
    private let frameInterval = 1.0 / 30

    var body: some View {
        TimelineView(.animation(minimumInterval: frameInterval, paused: reduceMotion || !isPlaying)) { timeline in
            let seconds = timeline.date.timeIntervalSinceReferenceDate
            let breath = reduceMotion || !isPlaying
                ? 1.0 : 0.975 + 0.225 * sin(seconds * .pi / breathDuration)
            Canvas { context, size in
                let slot = size.width / CGFloat(barCount)
                let barWidth = min(4, slot / 2)
                for index in 0..<barCount {
                    let height = CGFloat((18 + 34 * abs(sin(Double(index) * 0.55))) * breath)
                    let rect = CGRect(x: slot * (CGFloat(index) + 0.5) - barWidth / 2,
                                      y: (size.height - height) / 2,
                                      width: barWidth, height: height)
                    let color = Color.dawnAmber.opacity(index % accentStride == 0 ? 1 : 0.58)
                    context.fill(Path(roundedRect: rect, cornerRadius: barWidth / 2), with: .color(color))
                }
            }
        }
        .frame(maxWidth: 211)
        .frame(height: 96)
        .opacity(isPlaying ? 1 : 0.45)
        .accessibilityHidden(true)
    }
}

/// Companion proximity as sound-wave radar, not a surveillance map:
/// the teal dot drifts to the center as the peer approaches.
private struct PeerRadar: View {
    let peerDistanceM: Double

    var body: some View {
        VStack(spacing: 8) {
            ZStack {
                ForEach([0.35, 0.65, 1.0], id: \.self) { scale in
                    Circle()
                        .stroke(Color.auroraTeal.opacity(0.25), lineWidth: 1)
                        .frame(width: 120 * scale, height: 120 * scale)
                }
                Circle()
                    .fill(Color.dawnAmber)
                    .frame(width: 10, height: 10)
                if peerDistanceM >= 0 {
                    Circle()
                        .fill(Color.auroraTeal)
                        .frame(width: 12, height: 12)
                        .offset(x: peerOffset, y: -peerOffset * 0.6)
                }
            }
            .frame(width: 132, height: 132)
            Text(peerDistanceM >= 0
                 ? "同伴在 \(formatDistance(peerDistanceM)) 外，声部正在靠近"
                 : "等待同伴加入…")
                .font(.caption)
                .foregroundStyle(Color.auroraTeal)
        }
    }

    private var peerOffset: CGFloat {
        // 300 m maps to the outer ring, 0 m to the center.
        CGFloat(min(max(peerDistanceM, 0), 300) / 300 * 52)
    }
}

// MARK: - Finished

private struct FinishedView: View {
    @ObservedObject var viewModel: WalkViewModel
    let outcome: WalkViewModel.WalkOutcome
    @State private var showsEchoRecord = false
    @State private var showsEchoList = false
    @State private var historyRecordToDelete: WalkHistoryRecord?

    var body: some View {
        WalkSessionScroll {
            VStack(spacing: 8) {
                Text(outcomeTitle)
                    .font(.largeTitle.weight(.semibold))
                    .foregroundStyle(Color.textPrimary)
                    .accessibilityAddTraits(.isHeader)
                if let scene = viewModel.selectedScene {
                    Text(scene.title)
                        .foregroundStyle(Color.textMuted)
                }
            }
            .multilineTextAlignment(.center)
            summary
            if let history = viewModel.finishedTriggerHistory {
                TriggerHistoryView(title: "本次音乐触发", history: history)
                    .modifier(WalkPanel())
            } else {
                Text("本次音乐触发记录不可用")
                    .font(.footnote)
                    .foregroundStyle(Color.textMuted)
            }
            historySection
            Text(outcomeDescription)
                .font(.footnote)
                .foregroundStyle(Color.textMuted)
                .multilineTextAlignment(.center)
            if viewModel.selectedScene?.isLocalImport != true {
                WalkEchoActions(recordTitle: "在此留一段回声", listTitle: "我的回声",
                                onRecord: {
                                    showsEchoRecord = viewModel.beginEchoRecording()
                                }, onList: { showsEchoList = true },
                                recordEnabled: viewModel.userCoordinate != nil)
            }
            bounceExportControls
            ShareLink(item: shareText) {
                WalkActionLabel(title: "分享行走摘要", symbol: "square.and.arrow.up")
            }
            .buttonStyle(.bordered)
            .tint(Color.auroraTeal)

            Button {
                viewModel.backToDiscovery()
            } label: {
                Text("回到发现")
                    .font(.headline)
                    .frame(maxWidth: .infinity, minHeight: WalkLayout.minimumActionHeight)
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.dawnAmber)
            .foregroundStyle(Color.abyssBlack)
        }
        .sheet(isPresented: $showsEchoRecord) {
            EchoRecordView(controller: viewModel.echoController, onStartRecording: {
                _ = viewModel.beginEchoRecording()
            })
        }
        .sheet(isPresented: $showsEchoList) {
            EchoListView(controller: viewModel.echoController)
        }
        .confirmationDialog("删除这条行走摘要？", isPresented: Binding(
            get: { historyRecordToDelete != nil },
            set: { if !$0 { historyRecordToDelete = nil } }
        ), titleVisibility: .visible, presenting: historyRecordToDelete) { record in
            Button("删除摘要", role: .destructive) {
                viewModel.deleteHistoryRecord(id: record.id)
            }
            Button("取消", role: .cancel) {}
        } message: { record in
            let date = record.endedAt.formatted(.dateTime.year().month().day().hour().minute())
            Text("将从本机历史移除「\(record.sceneTitle)」（\(date)）的摘要。不会删除已保存或分享的副本，也不影响本次结束页的重放与分享。")
        }
    }

    @ViewBuilder
    private var bounceExportControls: some View {
        switch viewModel.bounceExport {
        case .idle:
            Button(action: viewModel.generateBounceExport) {
                WalkActionLabel(title: "生成本次演奏 WAV", symbol: "waveform.badge.plus")
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.auroraTeal)
            .foregroundStyle(Color.abyssBlack)
        case .unavailable(let reason):
            Label(reason, systemImage: "exclamationmark.circle")
                .font(.footnote)
                .foregroundStyle(Color.textMuted)
                .multilineTextAlignment(.center)
        case .rendering:
            HStack(spacing: 12) {
                ProgressView().tint(Color.dawnAmber)
                Text("正在离线重放并渲染 WAV…")
                    .font(.footnote)
                    .foregroundStyle(Color.textMuted)
                Spacer(minLength: 0)
                Button("取消", action: viewModel.cancelBounceExport)
                    .tint(Color.dawnAmber)
            }
            .modifier(WalkPanel())
        case .cancelling:
            Label("正在取消并清理临时文件…", systemImage: "xmark.circle")
                .font(.footnote)
                .foregroundStyle(Color.textMuted)
                .modifier(WalkPanel())
        case .ready(let url):
            VStack(spacing: 8) {
                Label("WAV 演奏已生成", systemImage: "checkmark.circle.fill")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(Color.auroraTeal)
                ShareLink(item: url) {
                    WalkActionLabel(title: "保存或分享 WAV", symbol: "square.and.arrow.up")
                }
                .buttonStyle(.borderedProminent)
                .tint(Color.auroraTeal)
                .foregroundStyle(Color.abyssBlack)
            }
        case .failed(let message):
            VStack(spacing: 8) {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(Color.textMuted)
                    .multilineTextAlignment(.center)
                Button("重试生成 WAV", action: viewModel.generateBounceExport)
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
            }
            .modifier(WalkPanel())
        }
    }

    private var summary: some View {
        VStack(spacing: WalkLayout.itemSpacing) {
            summaryRow(title: "行走距离", value: formatDistance(viewModel.walkedDistanceM))
            summaryRow(title: "用时", value: formatDuration(viewModel.elapsedSeconds))
            summaryRow(title: "结束乐段", value: viewModel.playback.segmentId.isEmpty
                       ? "—" : viewModel.playback.segmentId)
            summaryRow(title: "天光", value: viewModel.playback.sunPhaseName)
        }
        .modifier(WalkPanel())
    }

    private var historySection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("历史行走")
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            switch viewModel.history.status {
            case .loading:
                ProgressView("正在读取本地行走历史…")
                    .tint(Color.dawnAmber)
            case .readFailed:
                Label("无法读取本地行走历史，不能删除摘要；不会覆盖原文件，本次记录仅保留在内存中。",
                      systemImage: "exclamationmark.triangle")
                    .font(.footnote)
                    .foregroundStyle(Color.dawnAmber)
            case .partialRead:
                Label("部分本地行走记录无法读取；为保留原文件，历史暂不可写入或删除。",
                      systemImage: "exclamationmark.triangle")
                    .font(.footnote)
                    .foregroundStyle(Color.dawnAmber)
            case .saveFailed:
                Label("本地行走历史保存失败；未保存的变更仅保留在内存中。",
                      systemImage: "exclamationmark.triangle")
                    .font(.footnote)
                    .foregroundStyle(Color.dawnAmber)
            case .available:
                if viewModel.history.records.isEmpty {
                    Text("暂无本地行走历史")
                        .font(.footnote)
                        .foregroundStyle(Color.textMuted)
                }
            }
            if viewModel.isDeletingHistoryRecord {
                ProgressView("正在删除行走摘要…")
                    .tint(Color.dawnAmber)
            }
            if !viewModel.history.records.isEmpty {
                ForEach(viewModel.history.records) { record in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(record.sceneTitle)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(Color.textPrimary)
                            Spacer()
                            Text(historyOutcomeTitle(record.outcome))
                                .font(.caption)
                                .foregroundStyle(Color.dawnAmber)
                        }
                        Text(record.endedAt, format: .dateTime.year().month().day().hour().minute())
                            .font(.caption)
                            .foregroundStyle(Color.textMuted)
                        Text("\(formatDistance(record.distanceM)) · 已记录 \(record.eventCount) 条输入 · WAV：\(historyExportTitle(record))")
                            .font(.caption)
                            .foregroundStyle(Color.textMuted)
                        if let history = record.triggerHistory {
                            TriggerHistoryView(title: "音乐触发", history: history)
                        }
                        if viewModel.failedHistoryDeletionID == record.id {
                            Label("保存失败，摘要未删除。请重试。", systemImage: "exclamationmark.triangle")
                                .font(.footnote)
                                .foregroundStyle(Color.dawnAmber)
                        }
                        if viewModel.history.status == .available || viewModel.history.status == .saveFailed {
                            Button(role: .destructive) {
                                historyRecordToDelete = record
                            } label: {
                                Label("删除摘要", systemImage: "trash")
                                    .font(.footnote)
                                    .frame(minHeight: WalkLayout.minimumActionHeight)
                            }
                            .buttonStyle(.bordered)
                            .accessibilityLabel("删除「\(record.sceneTitle)」的行走摘要")
                            .disabled(viewModel.isDeletingHistoryRecord)
                        }
                    }
                    if record.id != viewModel.history.records.last?.id {
                        Divider().overlay(Color.contourLine)
                    }
                }
            }
        }
        .modifier(WalkPanel())
    }

    private func historyOutcomeTitle(_ outcome: String) -> String {
        switch outcome {
        case "completed": return "完走"
        case "endedEarly": return "提前结束"
        default: return "未验证"
        }
    }

    private func historyExportTitle(_ record: WalkHistoryRecord) -> String {
        switch record.exportStatus {
        case .notRequested: return "未生成"
        case .rendering: return "生成中"
        case .ready: return "已生成（\(record.exportFileName ?? "WAV")）"
        case .unavailable: return "不可用"
        case .failed: return "失败"
        case .expired: return "文件已清理"
        }
    }

    private var shareText: String {
        let title = viewModel.selectedScene?.title ?? "chartune"
        let stats = "\(formatDistance(viewModel.walkedDistanceM))，用时 \(formatDuration(viewModel.elapsedSeconds))。"
        switch outcome {
        case .completed:
            return "我在 chartune 径音走完了《\(title)》，\(stats)每一条路，都有自己的原声带。"
        case .endedEarly:
            return "我在 chartune 径音听着《\(title)》走了 \(stats)这次提前结束了行走。"
        case .unverified:
            return "我在 chartune 径音听着《\(title)》走了 \(stats)这条路线无法验证是否完走。"
        }
    }

    private var outcomeTitle: String {
        switch outcome {
        case .completed: return "完走"
        case .endedEarly: return "提前结束"
        case .unverified: return "路线无法验证"
        }
    }

    private var outcomeDescription: String {
        switch outcome {
        case .completed:
            return "这条路已经有了自己的原声带。再走一遍，会听见不一样的声部。"
        case .endedEarly:
            return "这次定位未能确认你从起点依次经过沿途节点并抵达终点。"
        case .unverified:
            return "乐谱中的路线不满足完走验证条件，本次行走已结束。"
        }
    }

    private func summaryRow(title: String, value: String) -> some View {
        let label = Text(title).foregroundStyle(Color.textMuted)
        let detail = Text(value).font(.headline).foregroundStyle(Color.textPrimary)
        return ViewThatFits(in: .horizontal) {
            HStack(alignment: .firstTextBaseline, spacing: WalkLayout.itemSpacing) {
                label.fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                detail.fixedSize(horizontal: true, vertical: false)
            }
            VStack(alignment: .leading, spacing: 4) {
                label
                detail
            }
        }
        .accessibilityElement(children: .combine)
    }
}

private struct TriggerHistoryView: View {
    let title: String
    let history: WalkTriggerHistory

    var body: some View {
        DisclosureGroup {
            VStack(alignment: .leading, spacing: 8) {
                Text("只记录音乐调度器接受的离散动作，不含连续参数调节。触发不代表已切换乐段或听感发生变化。小节数不计暂停时间。")
                    .font(.caption)
                    .foregroundStyle(Color.textMuted)
                // A single bar can have multiple identical triggers.
                ForEach(history.events.indices, id: \.self) { index in
                    Text(description(of: history.events[index]))
                        .font(.footnote)
                        .foregroundStyle(Color.textPrimary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        } label: {
            VStack(alignment: .leading, spacing: 4) {
                Text("\(title) · 共 \(history.total) 次")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(Color.textPrimary)
                if history.total > Int64(history.events.count) {
                    Text("仅保留前 \(WalkTriggerHistory.capacity) 条明细")
                        .font(.caption)
                        .foregroundStyle(Color.textMuted)
                }
            }
            .frame(minHeight: WalkLayout.minimumActionHeight)
        }
        .tint(Color.auroraTeal)
    }

    private func description(of event: WalkTriggerHistory.Event) -> String {
        let kind: String
        switch event.kind {
        case .enter: kind = "进区"
        case .exit: kind = "离区"
        case .routeProgress: kind = "路线进度"
        case .rendezvous: kind = "相遇"
        }
        var actions: [String] = []
        if event.flags & 1 != 0 { actions.append("调整分轨音量") }
        if event.flags & 2 != 0 { actions.append("调整混响") }
        if event.flags & 4 != 0 { actions.append("请求切段") }
        var conditions: [String] = []
        if event.flags & 8 != 0 { conditions.append("驻足") }
        if event.flags & 16 != 0 { conditions.append("天气") }
        if event.flags & 32 != 0 { conditions.append("日照") }
        let qualifier = conditions.isEmpty ? "" : "（条件：\(conditions.joined(separator: "、"))）"
        let bar = UInt64(event.barIndex) + 1
        return "第 \(bar) 小节 · \(kind)\(qualifier)：\(actions.joined(separator: "、"))"
    }
}

// MARK: - Formatting

func formatDistance(_ meters: Double) -> String {
    if meters >= 1000 {
        return String(format: "%.2f km", meters / 1000)
    }
    return String(format: "%.0f m", meters)
}

func formatDuration(_ seconds: TimeInterval) -> String {
    let total = Int(seconds)
    let minutes = total / 60
    let remainder = total % 60
    if minutes >= 60 {
        return String(format: "%d:%02d:%02d", minutes / 60, minutes % 60,
                      remainder)
    }
    return String(format: "%d:%02d", minutes, remainder)
}
