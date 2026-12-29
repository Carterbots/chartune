import SwiftUI

// MARK: - Echo UI (docs/architecture.md §5.1: 回声紫 #B39DDB on abyss black)

/// Record / review / submit sheet. Recording happens at the
/// walker's current spot; the draft binds lat/lng/heading and the
/// nearest node before upload.
struct EchoRecordView: View {
    @ObservedObject var controller: EchoController
    @Environment(\.dismiss) private var dismiss
    @State private var visibility: EchoVisibility = .public
    @State private var transcript: String = ""

    var body: some View {
        ZStack {
            Color.abyssBlack.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    header
                    switch controller.recordPhase {
                    case .idle:
                        idleContent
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
                .padding(20)
            }
        }
        .alert("提示", isPresented: Binding(
            get: { controller.errorMessage != nil },
            set: { if !$0 { controller.errorMessage = nil } }
        )) {
            Button("知道了", role: .cancel) {
                controller.errorMessage = nil
            }
        } message: {
            Text(controller.errorMessage ?? "")
        }
    }

    private var header: some View {
        HStack {
            VStack(alignment: .leading, spacing: 4) {
                Text("时空回声")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                Text("在你站的地方，留下一段声音给未来的旅人")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.65))
            }
            Spacer()
            Button {
                if controller.recordPhase == .recording {
                    controller.cancelRecording()
                }
                dismiss()
            } label: {
                Image(systemName: "xmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(.white.opacity(0.5))
            }
        }
    }

    private var idleContent: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label("录 3~10 秒：环境音、哼唱，或一句话寄语",
                  systemImage: "waveform")
            Label("公开回声经审核后，会在未来陌生人走近时响起",
                  systemImage: "person.2.wave.2")
            Label("私密回声只有你重走这条路时听得见",
                  systemImage: "lock")
        }
        .font(.subheadline)
        .foregroundStyle(.white.opacity(0.75))
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private var recordingContent: some View {
        VStack(spacing: 18) {
            LevelMeter(level: controller.recorder.level)
            Text(String(format: "%.1f / 10 秒",
                        Double(controller.recorder.elapsedMs) / 1000))
                .font(.headline.monospacedDigit())
                .foregroundStyle(Color.echoViolet)
            if controller.recorder.elapsedMs
                < EchoProximity.minDurationMs {
                Text("至少录 3 秒")
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.55))
            }
            Button {
                controller.stopRecording()
            } label: {
                Label("录好了", systemImage: "stop.circle.fill")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.echoViolet)
            .foregroundStyle(Color.abyssBlack)
            Button("取消", role: .destructive) {
                controller.cancelRecording()
                dismiss()
            }
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private var reviewContent: some View {
        VStack(alignment: .leading, spacing: 16) {
            if let draft = controller.draft {
                HStack {
                    Image(systemName: "waveform.circle.fill")
                        .foregroundStyle(Color.echoViolet)
                    Text(String(format: "已录 %.1f 秒 · %@",
                                Double(draft.durationMs) / 1000,
                                draft.sceneTitle))
                        .foregroundStyle(.white)
                    Spacer()
                    Button {
                        controller.previewDraft()
                    } label: {
                        Label("试听", systemImage: "play.fill")
                    }
                    .tint(Color.echoViolet)
                }
            }
            Picker("可见范围", selection: $visibility) {
                ForEach(EchoVisibility.allCases, id: \.self) { option in
                    Text(option.displayName).tag(option)
                }
            }
            .pickerStyle(.inline)
            .foregroundStyle(.white)
            TextField("一句话说明（可选，帮助审核）", text: $transcript)
                .textFieldStyle(.roundedBorder)
            Button {
                controller.submitDraft(visibility: visibility,
                                       transcript: transcript)
            } label: {
                if controller.recordPhase == .uploading {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                } else {
                    Text(visibility == .public
                         ? "提交审核" : "保存私密回声")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.echoViolet)
            .foregroundStyle(Color.abyssBlack)
            .disabled(controller.recordPhase == .uploading)
            Button("放弃这段", role: .destructive) {
                controller.discardDraft()
                dismiss()
            }
            .disabled(controller.recordPhase == .uploading)
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
        .onChange(of: controller.recordPhase) { phase in
            if phase == .idle {
                dismiss()
            }
        }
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
        ZStack {
            Color.abyssBlack.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    HStack {
                        Text("回声")
                            .font(.title2.weight(.semibold))
                            .foregroundStyle(.white)
                        Spacer()
                        Button {
                            dismiss()
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.title3)
                                .foregroundStyle(.white.opacity(0.5))
                        }
                    }
                    nearbySection
                    mineSection
                }
                .padding(20)
            }
        }
    }

    private var nearbySection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("附近的回声")
                .font(.headline)
                .foregroundStyle(Color.echoViolet)
            if controller.nearbyByDistance.isEmpty {
                Text("这条路上还没有回声。走近回声标记时，它会自动响起。")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.6))
            }
            ForEach(controller.nearbyByDistance, id: \.echo.id) { item in
                HStack(spacing: 12) {
                    Image(systemName: item.echo.featured
                          ? "star.circle.fill" : "waveform.circle")
                        .foregroundStyle(Color.echoViolet)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.echo.transcript.isEmpty
                             ? "一段时空回声" : item.echo.transcript)
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        Text("\(formatDistance(item.distanceM)) 外 · "
                             + "\(item.echo.durationMs / 1000) 秒 · "
                             + "被听过 \(item.echo.playCount) 次")
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.55))
                    }
                    Spacer()
                    if controller.playingEchoId == item.echo.id {
                        Button {
                            controller.stopPlayback()
                        } label: {
                            Image(systemName: "stop.circle.fill")
                        }
                        .tint(Color.echoViolet)
                    } else {
                        Button {
                            controller.playManually(echo: item.echo)
                        } label: {
                            Image(systemName: "play.circle.fill")
                        }
                        .tint(Color.echoViolet)
                    }
                    Menu {
                        Button("举报内容不适", role: .destructive) {
                            controller.report(echo: item.echo,
                                              reason: "内容不适")
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .foregroundStyle(.white.opacity(0.5))
                    }
                }
                .padding(12)
                .background(Color.charcoalPanel)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            }
        }
    }

    private var mineSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("我的回声")
                .font(.headline)
                .foregroundStyle(Color.dawnAmber)
            if controller.myEchoes.isEmpty {
                Text("你还没有留下回声。")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.6))
            }
            ForEach(controller.myEchoes) { record in
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(record.transcript.isEmpty
                             ? record.sceneTitle : record.transcript)
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        Text("\(record.visibility == .public ? "公开" : "私密")"
                             + " · \(record.durationMs / 1000) 秒")
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.55))
                        if record.moderationStatus == .rejected,
                           !record.moderationReason.isEmpty {
                            Text(record.moderationReason)
                                .font(.caption)
                                .foregroundStyle(.red.opacity(0.85))
                        }
                    }
                    Spacer()
                    ModerationChip(status: record.moderationStatus)
                    Button(role: .destructive) {
                        controller.deleteMyEcho(record)
                    } label: {
                        Image(systemName: "trash")
                    }
                }
                .padding(12)
                .background(Color.charcoalPanel)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            }
        }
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
        case .rejected: return Color.red.opacity(0.75)
        }
    }
}
