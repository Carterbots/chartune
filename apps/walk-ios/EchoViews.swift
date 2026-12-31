import SwiftUI

// MARK: - Echo UI (docs/architecture.md §5.1: 回声紫 #B39DDB on abyss black)

/// Record / review / submit sheet. Recording happens at the
/// walker's current spot; the draft binds lat/lng/heading and the
/// nearest node before upload.
struct EchoRecordView: View {
    @ObservedObject var controller: EchoController
    let onStartRecording: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var visibility: EchoVisibility = .public
    @State private var transcript: String = ""
    @State private var previousPhase: EchoController.RecordPhase?

    var body: some View {
        WalkOverlay(title: "时空回声", subtitle: "在你站的地方，留下一段声音给未来的旅人", onClose: {
            controller.cancelRecording()
            dismiss()
        }) {
            switch controller.recordPhase {
            case .idle:
                idleContent
            case .requestingPermission:
                ProgressView("正在等待麦克风权限…")
                    .foregroundStyle(Color.textPrimary)
                    .tint(Color.echoViolet)
            case .recording:
                recordingContent
            case .reviewing, .uploading:
                reviewContent
            }
            if let status = controller.statusMessage {
                Text(status)
                    .font(.subheadline)
                    .foregroundStyle(Color.echoViolet)
            }
        }
        .onAppear { previousPhase = controller.recordPhase }
        .onChange(of: controller.recordPhase) { phase in
            let didSubmit = previousPhase == .uploading && phase == .idle
            previousPhase = phase
            if didSubmit { dismiss() }
        }
        .onDisappear { controller.cancelRecording() }
        .alert("提示", isPresented: Binding(
            get: { controller.errorMessage != nil },
            set: { if !$0 { controller.errorMessage = nil } }
        )) {
            Button("知道了", role: .cancel) {
                controller.errorMessage = nil
            }
        } message: {
            Text(controller.errorMessage ?? "")
                .foregroundColor(.chartuneErrorRed)
        }
    }

    private var idleContent: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Label("录 3~10 秒：环境音、哼唱，或一句话寄语",
                  systemImage: "waveform")
            Label("公开回声经审核后，会在未来陌生人走近时响起",
                  systemImage: "person.2.wave.2")
            Label("私密回声只有你重走这条路时听得见",
                  systemImage: "lock")
            Button(action: onStartRecording) {
                WalkActionLabel(title: "开始录音", symbol: "mic.fill")
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.echoViolet)
            .foregroundStyle(Color.abyssBlack)
        }
        .font(.subheadline)
        .foregroundStyle(Color.textMuted)
        .modifier(WalkPanel())
    }

    private var recordingContent: some View {
        VStack(spacing: WalkLayout.itemSpacing) {
            LevelMeter(level: controller.recorder.level)
            Text(String(format: "%.1f / 10 秒",
                        Double(controller.recorder.elapsedMs) / 1000))
                .font(.headline.monospacedDigit())
                .foregroundStyle(Color.echoViolet)
            if controller.recorder.elapsedMs
                < EchoProximity.minDurationMs {
                Text("至少录 3 秒")
                    .font(.caption)
                    .foregroundStyle(Color.textMuted)
            }
            Button {
                controller.stopRecording()
            } label: {
                WalkActionLabel(title: "录好了", symbol: "stop.circle.fill")
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.echoViolet)
            .foregroundStyle(Color.abyssBlack)
            Button(role: .destructive) {
                controller.cancelRecording()
                dismiss()
            } label: {
                WalkTextActionLabel(title: "取消")
            }
        }
        .modifier(WalkPanel())
    }

    private var reviewContent: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            if let draft = controller.draft {
                Text(String(format: "已录 %.1f 秒 · %@",
                            Double(draft.durationMs) / 1000, draft.sceneTitle))
                    .foregroundStyle(Color.textPrimary)
                Button {
                    controller.previewDraft()
                } label: {
                    WalkActionLabel(title: "试听", symbol: "play.fill")
                }
                .buttonStyle(.bordered)
                .tint(Color.echoViolet)
                .disabled(controller.playbackPaused || controller.recordPhase == .uploading)
            }
            Picker("可见范围", selection: $visibility) {
                ForEach(EchoVisibility.allCases, id: \.self) { option in
                    Text(option.displayName).tag(option)
                }
            }
            .pickerStyle(.inline)
            .foregroundStyle(.white)
            TextField("一句话说明（可选，帮助审核）", text: $transcript)
                .modifier(WalkOverlayField())
            Button {
                controller.submitDraft(visibility: visibility,
                                       transcript: transcript)
            } label: {
                Group {
                    if controller.recordPhase == .uploading {
                        ProgressView()
                    } else {
                        Text(visibility == .public
                             ? "提交审核" : "保存私密回声")
                            .multilineTextAlignment(.center)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                .modifier(WalkActionTarget(fillsWidth: true))
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.echoViolet)
            .foregroundStyle(Color.abyssBlack)
            .disabled(controller.recordPhase == .uploading)
            Button(role: .destructive) {
                controller.discardDraft()
                dismiss()
            } label: {
                WalkTextActionLabel(title: "放弃这段")
            }
            .disabled(controller.recordPhase == .uploading)
        }
        .modifier(WalkPanel())
    }
}

/// Input level as breathing violet bars, matching the walking UI.
private struct LevelMeter: View {
    let level: Float

    var body: some View {
        HStack(alignment: .center, spacing: 4) {
            ForEach(0..<24, id: \.self) { index in
                let threshold = Float(index) / 24
                Capsule()
                    .fill(level >= threshold
                          ? Color.echoViolet
                          : Color.white.opacity(0.15))
                    .frame(width: 4,
                           height: 14 + 34 * abs(
                               sin(Double(index) * 0.55)))
            }
        }
        .frame(height: 56)
        .animation(.easeOut(duration: 0.1), value: level)
    }
}

// MARK: - Nearby + mine

/// Nearby Echoes (map markers live on the route map; this is the
/// list form) and my submissions with moderation status.
struct EchoListView: View {
    @ObservedObject var controller: EchoController
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        WalkOverlay(title: "回声", subtitle: nil, onClose: { dismiss() }) {
            nearbySection
            mineSection
        }
    }

    private var nearbySection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text("附近的回声")
                .font(.headline)
                .foregroundStyle(Color.echoViolet)
                .accessibilityAddTraits(.isHeader)
            if controller.nearbyByDistance.isEmpty {
                Text("这条路上还没有回声。走近回声标记时，它会自动响起。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            }
            ForEach(controller.nearbyByDistance, id: \.echo.id) { item in
                nearbyCard(item.echo, distanceM: item.distanceM)
            }
        }
    }

    private func nearbyCard(_ echo: EchoItem, distanceM: Double) -> some View {
        let playing = controller.playingEchoId == echo.id
        return VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text(echo.transcript.isEmpty ? (echo.featured ? "精选回声" : "一段时空回声") : echo.transcript)
                .foregroundStyle(Color.textPrimary)
            Text("\(formatDistance(distanceM)) 外 · \(echo.durationMs / 1000) 秒 · 被听过 \(echo.playCount) 次")
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            WalkOverlayCardActions {
                Button {
                    if playing {
                        controller.stopPlayback()
                    } else {
                        controller.playManually(echo: echo)
                    }
                } label: {
                    WalkTextActionLabel(title: playing ? "停止" : "播放")
                }
                .tint(Color.echoViolet)
                .disabled(controller.playbackPaused)
                Menu {
                    Button("举报内容不适", role: .destructive) {
                        controller.report(echo: echo, reason: "内容不适")
                    }
                } label: {
                    WalkTextActionLabel(title: "举报")
                }
                .tint(Color.textMuted)
            }
        }
        .modifier(WalkPanel())
    }

    private var mineSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text("我的回声")
                .font(.headline)
                .foregroundStyle(Color.dawnAmber)
                .accessibilityAddTraits(.isHeader)
            if controller.myEchoes.isEmpty {
                Text("你还没有留下回声。")
                    .font(.subheadline)
                    .foregroundStyle(Color.textMuted)
            }
            ForEach(controller.myEchoes) { record in
                myEchoCard(record)
            }
        }
    }

    private func myEchoCard(_ record: LocalEchoRecord) -> some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text(record.transcript.isEmpty ? record.sceneTitle : record.transcript)
                .foregroundStyle(Color.textPrimary)
            Text("\(record.visibility == .public ? "公开" : "私密") · \(record.durationMs / 1000) 秒")
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            ModerationChip(status: record.moderationStatus)
            if record.moderationStatus == .rejected, !record.moderationReason.isEmpty {
                Text(record.moderationReason)
                    .font(.caption)
                    .foregroundStyle(Color.chartuneErrorRed)
            }
            WalkOverlayCardActions {
                Button(role: .destructive) {
                    controller.deleteMyEcho(record)
                } label: {
                    WalkTextActionLabel(title: "删除")
                }
            }
        }
        .modifier(WalkPanel())
    }
}

struct ModerationChip: View {
    let status: EchoModerationStatus

    var body: some View {
        Text(status.displayName)
            .font(.caption.weight(.medium))
            .foregroundStyle(Color.abyssBlack)
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(chipColor)
            .clipShape(Capsule())
    }

    private var chipColor: Color {
        switch status {
        case .pending: return Color.dawnAmber
        case .approved: return Color.auroraTeal
        case .rejected: return Color.chartuneErrorRed
        }
    }
}
