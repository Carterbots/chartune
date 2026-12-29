import SwiftUI

// MARK: - Visual identity (docs/architecture.md §5.1)

extension Color {
    static let abyssBlack = Color(red: 0.043, green: 0.051, blue: 0.071) // #0B0D12
    static let charcoalPanel = Color(red: 0.078, green: 0.094, blue: 0.129) // #141821
    static let dawnAmber = Color(red: 0.961, green: 0.725, blue: 0.443) // #F5B971
    static let auroraTeal = Color(red: 0.392, green: 0.890, blue: 0.831) // #64E3D4
    static let rainBlue = Color(red: 0.357, green: 0.557, blue: 0.929) // #5B8DEF
    static let echoViolet = Color(red: 0.702, green: 0.616, blue: 0.859) // #B39DDB
}

struct ContentView: View {
    @StateObject private var viewModel = WalkViewModel()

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
                case .finished:
                    FinishedView(viewModel: viewModel)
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

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                header
                mapCard
                HStack {
                    Text("附近与已下载作品")
                        .font(.headline)
                        .foregroundStyle(.white)
                    Spacer()
                    if viewModel.isDiscovering { ProgressView().tint(Color.dawnAmber) }
                    Button("刷新", action: viewModel.refreshCatalogue)
                        .tint(Color.dawnAmber)
                        .disabled(viewModel.isDiscovering)
                }
                if let message = viewModel.discoveryMessage {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.7))
                }
                ForEach(viewModel.scenes) { scene in
                    Button {
                        viewModel.select(scene: scene)
                    } label: {
                        SceneCard(scene: scene, isDownloaded: viewModel.isDownloaded(scene),
                                  distanceM: scene.distanceMeters(from: viewModel.userCoordinate))
                    }
                    .buttonStyle(.plain)
                }
                ugcCard
                if !viewModel.locationManager.isAuthorized {
                    authorizationNotice
                }
            }
            .padding(20)
        }
        .fullScreenCover(isPresented: $showsUGC) {
            UGCView(viewModel: viewModel.ugcViewModel,
                    mapAdapter: viewModel.currentMapAdapter(),
                    userCoordinate: viewModel.userCoordinate)
        }
    }

    private var ugcCard: some View {
        Button {
            showsUGC = true
        } label: {
            HStack(spacing: 14) {
                Image(systemName: "music.note.house.fill")
                    .font(.title2)
                    .foregroundStyle(Color.echoViolet)
                VStack(alignment: .leading, spacing: 4) {
                    Text("把这条路写成歌")
                        .font(.headline)
                        .foregroundStyle(.white)
                    Text("选个风格，走一遍你常走的路，生成只属于这条路的歌")
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.65))
                        .multilineTextAlignment(.leading)
                }
                Spacer()
                Image(systemName: "chevron.right")
                    .foregroundStyle(.white.opacity(0.4))
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.charcoalPanel)
            .clipShape(RoundedRectangle(cornerRadius: 16))
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(Color.echoViolet.opacity(0.45),
                            lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("chartune")
                .font(.system(size: 34, weight: .semibold, design: .rounded))
                .foregroundStyle(.white)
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
            .frame(height: 240)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            .overlay(
                RoundedRectangle(cornerRadius: 20)
                    .stroke(Color.white.opacity(0.08), lineWidth: 1))
    }

    private var authorizationNotice: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("需要定位权限")
                .font(.headline)
                .foregroundStyle(.white)
            Text("chartune 按你的实时位置演奏音乐，锁屏后也会继续。位置只在行走时使用。")
                .font(.subheadline)
                .foregroundStyle(.white.opacity(0.7))
            Button("允许定位") {
                viewModel.locationManager.requestAuthorization()
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.dawnAmber)
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }
}

private struct SceneCard: View {
    let scene: WalkScene
    let isDownloaded: Bool
    let distanceM: Double?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text(scene.title)
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.white)
                Spacer()
                Text(scene.mode.displayName)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(Color.abyssBlack)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(Color.dawnAmber)
                    .clipShape(Capsule())
            }
            Text(scene.subtitle)
                .font(.subheadline)
                .foregroundStyle(.white.opacity(0.7))
            if isDownloaded {
                Label("已下载", systemImage: "arrow.down.circle.fill")
                    .font(.caption)
                    .foregroundStyle(Color.auroraTeal)
            }
            HStack(spacing: 16) {
                Label(formatDistance(scene.totalDistanceM),
                      systemImage: "point.topleft.down.to.point.bottomright.curvepath")
                Label(scene.isDuo ? "双人" : "单人",
                      systemImage: scene.isDuo ? "person.2" : "person")
                Label(scene.recommendedTime, systemImage: "sunset")
                if let distanceM {
                    Label("距起点 \(formatDistance(distanceM))",
                          systemImage: "location")
                }
            }
            .font(.caption)
            .foregroundStyle(Color.auroraTeal)
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }
}

// MARK: - Preparation

private struct PreparationView: View {
    @ObservedObject var viewModel: WalkViewModel
    let scene: WalkScene
    @State private var roomId: String = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Button {
                    viewModel.backToDiscovery()
                } label: {
                    Label("发现", systemImage: "chevron.left")
                        .foregroundStyle(Color.dawnAmber)
                }
                VStack(alignment: .leading, spacing: 6) {
                    Text(scene.title)
                        .font(.largeTitle.weight(.semibold))
                        .foregroundStyle(.white)
                    Text(scene.subtitle)
                        .foregroundStyle(.white.opacity(0.7))
                }
                viewModel.currentMapAdapter().mapView(
                    nodes: scene.nodes,
                    echoes: viewModel.echoController.nearbyEchoes,
                    userCoordinate: viewModel.userCoordinate,
                    peerCoordinate: nil)
                    .frame(height: 280)
                    .clipShape(RoundedRectangle(cornerRadius: 20))
                routeSummary
                nodeList
                if scene.isDuo {
                    duoRoomField
                }
                safetyNotice
                offlinePackageControls
                startButton
            }
            .padding(20)
        }
    }

    private var routeSummary: some View {
        HStack(spacing: 20) {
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
                .foregroundStyle(.white.opacity(0.5))
            Text(value)
                .font(.headline)
                .foregroundStyle(.white)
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
                        .foregroundStyle(.white)
                    Spacer()
                    Text(node.role)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.5))
                }
            }
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private var duoRoomField: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("双人房间口令")
                .font(.headline)
                .foregroundStyle(.white)
            Text("和同伴输入同一口令，你们将在终点相遇时听到同一小节的副歌。")
                .font(.subheadline)
                .foregroundStyle(.white.opacity(0.7))
            TextField("例如 sunset-42", text: $roomId)
                .textFieldStyle(.roundedBorder)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private var safetyNotice: some View {
        Label("建议开启耳机通透模式。出发后请收起手机，把眼睛留给风景。",
              systemImage: "ear.and.waveform")
            .font(.subheadline)
            .foregroundStyle(Color.rainBlue)
    }

    @ViewBuilder
    private var offlinePackageControls: some View {
        if scene.packageRevision != nil {
            let downloaded = viewModel.isDownloaded(scene)
            let hasUpdate = viewModel.packageUpdate(for: scene) != nil
            if viewModel.isPreparingPackage {
                ProgressView("正在准备离线包…")
                    .tint(Color.dawnAmber)
                    .foregroundStyle(.white)
            } else if !downloaded || hasUpdate {
                Button {
                    viewModel.downloadSelectedScene()
                } label: {
                    Label(hasUpdate ? "更新离线包" : "下载离线包",
                          systemImage: "arrow.down.circle")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .tint(Color.auroraTeal)
            } else {
                Label("乐谱和音频已下载，可离线播放", systemImage: "checkmark.circle")
                    .font(.subheadline)
                    .foregroundStyle(Color.auroraTeal)
            }
        }
    }

    private var startButton: some View {
        Button {
            viewModel.startWalk(roomId: roomId.isEmpty ? nil : roomId)
        } label: {
            Text(scene.packageRevision != nil && !viewModel.isDownloaded(scene)
                 ? "下载并出发" : "出发 · 前往第一小节")
                .font(.headline)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 16)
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
        VStack(spacing: 28) {
            Spacer()
            BreathingWaveform(isPlaying: viewModel.phase == .walking,
                              beatInBar: viewModel.playback.beatInBar)
            VStack(spacing: 8) {
                Text(viewModel.selectedScene?.title ?? "chartune")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                Text(segmentLabel)
                    .font(.subheadline)
                    .foregroundStyle(Color.dawnAmber)
                Text("请收起手机，把眼睛留给风景")
                    .font(.footnote)
                    .foregroundStyle(.white.opacity(0.55))
            }
            statsGrid
            if viewModel.selectedScene?.isDuo == true {
                PeerRadar(peerDistanceM: viewModel.playback.peerDistanceM)
            }
            echoBar
            Spacer()
            controls
        }
        .padding(24)
        .sheet(isPresented: $showsEchoRecord) {
            EchoRecordView(controller: viewModel.echoController)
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
            HStack(spacing: 16) {
                Button {
                    viewModel.beginEchoRecording()
                    showsEchoRecord = true
                } label: {
                    Label("录回声", systemImage: "mic.circle.fill")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.bordered)
                .tint(Color.echoViolet)
                Button {
                    showsEchoList = true
                } label: {
                    Label("附近回声 \(viewModel.echoController.nearbyEchoes.count)",
                          systemImage: "waveform.circle")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.bordered)
                .tint(Color.echoViolet)
            }
        }
    }

    private var segmentLabel: String {
        let playback = viewModel.playback
        if playback.segmentId.isEmpty {
            return "正在进入第一小节…"
        }
        return "乐段 \(playback.segmentId) · 第 \(playback.barIndex + 1) 小节"
    }

    private var statsGrid: some View {
        HStack(spacing: 24) {
            stat(title: "已走", value: formatDistance(viewModel.walkedDistanceM))
            stat(title: "用时", value: formatDuration(viewModel.elapsedSeconds))
            stat(title: "下一节点",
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
                .foregroundStyle(.white)
            Text(title)
                .font(.caption)
                .foregroundStyle(.white.opacity(0.5))
        }
    }

    private var controls: some View {
        HStack(spacing: 16) {
            Button {
                if viewModel.phase == .walking {
                    viewModel.pauseWalk()
                } else {
                    viewModel.resumeWalk()
                }
            } label: {
                Label(viewModel.phase == .walking ? "驻足" : "继续",
                      systemImage: viewModel.phase == .walking
                          ? "pause.fill" : "play.fill")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
            }
            .buttonStyle(.bordered)
            .tint(Color.dawnAmber)

            Button(role: .destructive) {
                viewModel.finishWalk()
            } label: {
                Label("结束", systemImage: "stop.fill")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
            }
            .buttonStyle(.bordered)
            .tint(Color.echoViolet)
        }
    }
}

/// Bars breathing with the musical grid; height follows the beat so
/// the screen pulses with the piece instead of demanding attention.
private struct BreathingWaveform: View {
    let isPlaying: Bool
    let beatInBar: Int32
    @State private var phase: Double = 0

    var body: some View {
        HStack(alignment: .center, spacing: 5) {
            ForEach(0..<24, id: \.self) { index in
                Capsule()
                    .fill(index % 6 == Int(beatInBar) % 6
                          ? Color.auroraTeal : Color.dawnAmber)
                    .frame(width: 4, height: barHeight(index: index))
            }
        }
        .frame(height: 96)
        .onAppear {
            withAnimation(.easeInOut(duration: 1.6).repeatForever(
                autoreverses: true)) {
                phase = 1
            }
        }
        .opacity(isPlaying ? 1 : 0.45)
    }

    private func barHeight(index: Int) -> CGFloat {
        let base = 18.0 + 34.0 * abs(sin(Double(index) * 0.55))
        let breathing = isPlaying ? (0.75 + 0.45 * phase) : 0.6
        return CGFloat(base * breathing)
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
    @State private var showsEchoRecord = false
    @State private var showsEchoList = false

    var body: some View {
        VStack(spacing: 24) {
            Spacer()
            Image(systemName: "music.note.list")
                .font(.system(size: 52))
                .foregroundStyle(Color.dawnAmber)
            VStack(spacing: 8) {
                Text("完走")
                    .font(.largeTitle.weight(.semibold))
                    .foregroundStyle(.white)
                Text(viewModel.selectedScene?.title ?? "")
                    .foregroundStyle(.white.opacity(0.7))
            }
            VStack(spacing: 12) {
                summaryRow(title: "行走距离",
                           value: formatDistance(viewModel.walkedDistanceM))
                summaryRow(title: "用时",
                           value: formatDuration(viewModel.elapsedSeconds))
                summaryRow(title: "结束乐段",
                           value: viewModel.playback.segmentId.isEmpty
                               ? "—" : viewModel.playback.segmentId)
                summaryRow(title: "天光",
                           value: viewModel.playback.sunPhaseName)
            }
            .padding(20)
            .background(Color.charcoalPanel)
            .clipShape(RoundedRectangle(cornerRadius: 16))

            HStack(spacing: 16) {
                Button {
                    viewModel.beginEchoRecording()
                    showsEchoRecord = true
                } label: {
                    Label("在此留一段回声",
                          systemImage: "mic.circle.fill")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.bordered)
                .tint(Color.echoViolet)
                Button {
                    showsEchoList = true
                } label: {
                    Label("我的回声", systemImage: "waveform.circle")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
                .buttonStyle(.bordered)
                .tint(Color.echoViolet)
            }

            ShareLink(item: shareText) {
                Label("分享这次演奏", systemImage: "square.and.arrow.up")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
            }
            .buttonStyle(.bordered)
            .tint(Color.auroraTeal)

            Button {
                viewModel.backToDiscovery()
            } label: {
                Text("回到发现")
                    .font(.headline)
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 16)
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.dawnAmber)
            .foregroundStyle(Color.abyssBlack)
            Spacer()
        }
        .padding(24)
        .sheet(isPresented: $showsEchoRecord) {
            EchoRecordView(controller: viewModel.echoController)
        }
        .sheet(isPresented: $showsEchoList) {
            EchoListView(controller: viewModel.echoController)
        }
    }

    private var shareText: String {
        let title = viewModel.selectedScene?.title ?? "chartune"
        return "我在 chartune 径音走完了《\(title)》，"
            + "\(formatDistance(viewModel.walkedDistanceM))，"
            + "用时 \(formatDuration(viewModel.elapsedSeconds))。"
            + "每一条路，都有自己的原声带。"
    }

    private func summaryRow(title: String, value: String) -> some View {
        HStack {
            Text(title)
                .foregroundStyle(.white.opacity(0.6))
            Spacer()
            Text(value)
                .font(.headline)
                .foregroundStyle(.white)
        }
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
