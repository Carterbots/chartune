import PhotosUI
import SwiftUI

/// 「把这条路写成歌」: template -> route -> marks -> draft ->
/// audition / submit, in one scrolling sheet in the house style.
struct UGCView: View {
    @ObservedObject var viewModel: UGCViewModel
    let mapAdapter: any MapAdapter
    let userCoordinate: GeoCoordinate?
    @Environment(\.dismiss) private var dismiss
    @State private var emotionNote: String = ""
    @State private var photoItem: PhotosPickerItem?
    @ScaledMetric(relativeTo: .caption) private var stepBadgeSize: CGFloat = 20

    private let auditionSpeeds = [1.0, 5.0, 10.0, 20.0]
    private let draftMapHeight: CGFloat = 200

    var body: some View {
        WalkOverlay(title: "把这条路写成歌", subtitle: "选个风格，走一遍，沿途打点，剩下的交给径音", onClose: {
            viewModel.cancelVoiceMark()
            dismiss()
        }) {
            titleField
            templateSection
            routeSection
            marksSection
            generateSection
            if let draft = viewModel.draft {
                draftSection(draft)
            }
            savedDraftsSection
            if let status = viewModel.statusMessage {
                Text(status)
                    .font(.subheadline)
                    .foregroundStyle(Color.auroraTeal)
            }
        }
        .alert("提示", isPresented: Binding(
            get: { viewModel.errorMessage != nil },
            set: { if !$0 { viewModel.errorMessage = nil } }
        )) {
            Button("知道了", role: .cancel) {
                viewModel.errorMessage = nil
            }
        } message: {
            Text(viewModel.errorMessage ?? "")
                .foregroundColor(.chartuneErrorRed)
        }
        .onAppear { viewModel.beginAuthoring() }
        .onDisappear {
            viewModel.cancelVoiceMark()
            viewModel.stopAudition()
            viewModel.endAuthoring()
        }
    }

    private var titleField: some View {
        TextField("给这首歌起个名字（例如：毕业那天的湖边）",
                  text: $viewModel.title)
            .modifier(WalkOverlayField())
    }

    // MARK: Step 1 -- template

    private var templateSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            stepTitle(1, "选音乐模板")
            ForEach(SongTemplate.catalogue) { template in
                Button {
                    viewModel.template = template
                } label: {
                    templateCard(template)
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(viewModel.template.id == template.id ? .isSelected : [])
            }
        }
    }

    private func templateCard(_ template: SongTemplate) -> some View {
        let selected = viewModel.template.id == template.id
        return VStack(alignment: .leading, spacing: 4) {
            HStack(alignment: .firstTextBaseline, spacing: WalkLayout.itemSpacing) {
                Text(template.name)
                    .font(.headline)
                    .foregroundStyle(Color.textPrimary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                if selected {
                    Text("已选")
                        .font(.caption)
                        .foregroundStyle(Color.dawnAmber)
                        .fixedSize(horizontal: true, vertical: false)
                }
            }
            Text(template.mood)
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            Text("\(Int(template.bpm)) BPM · \(template.key)")
                .font(.caption2)
                .foregroundStyle(Color.auroraTeal)
        }
        .modifier(WalkPanel(borderColor: selected ? .dawnAmber : .contourLine))
    }

    // MARK: Step 2 -- route

    private var routeSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            stepTitle(2, "选一段路")
            WalkChoiceGroup(title: "路线方式", selection: $viewModel.routeMode,
                            options: UGCViewModel.RouteMode.allCases, label: \.displayName)
                .disabled(viewModel.isRecordingTrack)
            if viewModel.routeMode == .track {
                trackControls
            } else {
                endpointControls
            }
        }
        .modifier(WalkPanel())
    }

    private var trackControls: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            if viewModel.isRecordingTrack {
                Button(role: .destructive) {
                    viewModel.stopTrackRecording()
                } label: {
                    WalkActionLabel(title: "走完了", symbol: "stop.circle.fill")
                }
                .tint(Color.echoViolet)
            } else {
                Button {
                    viewModel.startTrackRecording()
                } label: {
                    WalkActionLabel(title: viewModel.track.isEmpty ? "开始走，录轨迹" : "重新走一遍",
                                    symbol: "figure.walk.circle.fill")
                }
                .tint(Color.dawnAmber)
            }
            Text("已录 \(formatDistance(viewModel.trackDistanceM)) · \(viewModel.track.count) 个轨迹点")
                .font(.caption)
                .foregroundStyle(Color.auroraTeal)
        }
        .buttonStyle(.borderedProminent)
        .foregroundStyle(Color.abyssBlack)
    }

    private var endpointControls: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            WalkActionPair {
                Button {
                    viewModel.setStartPoint()
                } label: {
                    WalkActionLabel(title: viewModel.startPoint == nil ? "把当前位置设为起点" : "起点已定",
                                    symbol: "flag.circle")
                }
                .tint(Color.dawnAmber)
                Button {
                    viewModel.setEndPoint()
                } label: {
                    WalkActionLabel(title: viewModel.endPoint == nil ? "把当前位置设为终点" : "终点已定",
                                    symbol: "flag.checkered.circle")
                }
                .tint(Color.auroraTeal)
            }
            .buttonStyle(.bordered)
            if viewModel.effectiveDistanceM > 0 {
                Text("直线距离 \(formatDistance(viewModel.effectiveDistanceM))")
                    .font(.caption)
                    .foregroundStyle(Color.auroraTeal)
            }
        }
    }

    // MARK: Step 3 -- marks

    private var marksSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            stepTitle(3, "沿途打点（可选）")
            TextField("此刻的心情…", text: $emotionNote)
                .modifier(WalkOverlayField())
            Button {
                viewModel.addEmotionMark(note: emotionNote)
                emotionNote = ""
            } label: {
                WalkTextActionLabel(title: "情绪打点")
            }
            .tint(Color.echoViolet)
            markActions
            ForEach(viewModel.marks) { mark in
                HStack(spacing: WalkLayout.itemSpacing) {
                    Image(systemName: mark.kind.systemImage)
                        .foregroundStyle(Color.echoViolet)
                    Text(mark.note.isEmpty
                         ? mark.kind.displayName : mark.note)
                        .foregroundStyle(Color.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Text(formatDistance(mark.distanceAlongM))
                        .font(.caption)
                        .foregroundStyle(Color.textMuted)
                    Button(role: .destructive) {
                        viewModel.removeMark(mark)
                    } label: {
                        Image(systemName: "trash")
                            .modifier(WalkActionTarget())
                    }
                    .accessibilityLabel("删除标记")
                }
                .font(.subheadline)
            }
        }
        .modifier(WalkPanel())
    }

    private var markActions: some View {
        WalkActionPair {
            if viewModel.isRecordingVoiceMark {
                Button(role: .destructive) {
                    viewModel.stopVoiceMark()
                } label: {
                    WalkActionLabel(title: "录好了", symbol: "stop.circle.fill")
                }
                .tint(Color.echoViolet)
            } else {
                Button {
                    viewModel.startVoiceMark()
                } label: {
                    WalkActionLabel(title: viewModel.isRequestingVoicePermission
                                    ? "等待麦克风权限…" : "语音标记", symbol: "mic.circle")
                }
                .tint(Color.echoViolet)
                .disabled(viewModel.isRequestingVoicePermission)
            }
            PhotosPicker(selection: $photoItem, matching: .images) {
                WalkActionLabel(title: "照片标记", symbol: "photo.circle")
            }
            .tint(Color.rainBlue)
        }
        .buttonStyle(.bordered)
        .onChange(of: photoItem) { item in
            guard let item else { return }
            Task {
                if let data = try? await item.loadTransferable(type: Data.self) {
                    viewModel.addPhotoMark(imageData: data, note: "")
                }
                photoItem = nil
            }
        }
    }

    // MARK: Step 4 -- generate / audition / submit

    private var generateSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            stepTitle(4, "生成你的歌")
            Button {
                viewModel.generateDraft()
            } label: {
                WalkActionLabel(title: "自动编排生成 score 草稿", symbol: "music.note.list")
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.dawnAmber)
            .foregroundStyle(Color.abyssBlack)
            .disabled(!viewModel.canGenerate)
            if !viewModel.canGenerate {
                Text("先走出至少 50 米的路线")
                    .font(.caption)
                    .foregroundStyle(Color.textMuted)
            }
        }
    }

    private func draftSection(_ draft: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text(draft.title)
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
            Text("\(draft.template.name) · "
                 + "\(formatDistance(draft.totalDistanceM)) · "
                 + "\(draft.nodeCount) 个节点 · "
                 + "\(draft.marks.count) 个标记")
                .font(.caption)
                .foregroundStyle(Color.auroraTeal)
            if !viewModel.draftNodes.isEmpty {
                mapAdapter.mapView(
                    nodes: viewModel.draftNodes,
                    echoes: [],
                    userCoordinate: userCoordinate,
                    peerCoordinate: nil,
                    connectsNodes: true)
                    .modifier(WalkMapFrame(height: draftMapHeight, cornerRadius: WalkLayout.cardRadius))
            }
            auditionControls(draft: draft)
            submitControls(draft: draft)
        }
        .modifier(WalkPanel())
    }

    private func auditionControls(draft: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            auditionButton
            WalkChoiceGroup(title: "试听倍速", selection: $viewModel.auditionSpeedMultiplier,
                            options: auditionSpeeds, label: { "\(Int($0))×" })
            if viewModel.isAuditioning {
                ProgressView(
                    value: min(viewModel.auditionDistanceM,
                               draft.totalDistanceM),
                    total: max(draft.totalDistanceM, 1))
                    .tint(Color.dawnAmber)
                Text("虚拟行人已走 "
                     + formatDistance(viewModel.auditionDistanceM))
                    .font(.caption)
                    .foregroundStyle(Color.textMuted)
            }
        }
    }

    private var auditionButton: some View {
        Button {
            if viewModel.isAuditioning {
                viewModel.stopAudition()
            } else {
                viewModel.startAudition()
            }
        } label: {
            WalkActionLabel(title: viewModel.isAuditioning ? "停止试听" : "本地试听（虚拟行人）",
                            symbol: viewModel.isAuditioning ? "stop.fill" : "play.fill")
        }
        .buttonStyle(.bordered)
        .tint(viewModel.isAuditioning ? Color.echoViolet : Color.auroraTeal)
    }

    private func submitControls(draft: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            SecureField("提交访问令牌（JWT）", text: $viewModel.submissionToken)
                .modifier(WalkOverlayField())
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(viewModel.submittingDraftID != nil)
            Button {
                viewModel.submitDraft()
            } label: {
                if viewModel.submittingDraftID == draft.id {
                    ProgressView()
                        .modifier(WalkActionTarget(fillsWidth: true))
                } else {
                    WalkActionLabel(title: draft.submittedObjectKey == nil ? "提交这首歌" : "重新提交",
                                    symbol: "square.and.arrow.up")
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.auroraTeal)
            .foregroundStyle(Color.abyssBlack)
            .disabled(viewModel.submittingDraftID != nil)
            if let message = viewModel.submissionErrors[draft.id] {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(Color.chartuneErrorRed)
            }
            if let shareURL = draft.shareURL,
               let url = URL(string: shareURL) {
                ShareLink(item: url) {
                    Label("把分享链接送给想送的人",
                          systemImage: "gift")
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .modifier(WalkActionTarget(fillsWidth: true))
                }
                .buttonStyle(.bordered)
                .tint(Color.dawnAmber)
            }
        }
    }

    private var savedDraftsSection: some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            if !viewModel.savedDrafts.isEmpty {
                Text("我的草稿")
                    .font(.headline)
                    .foregroundStyle(Color.textPrimary)
                ForEach(viewModel.savedDrafts) { saved in
                    savedDraftCard(saved)
                }
            }
        }
    }

    private func savedDraftCard(_ saved: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: WalkLayout.itemSpacing) {
            Text(saved.title)
                .foregroundStyle(Color.textPrimary)
            Text("\(saved.template.name) · "
                 + formatDistance(saved.totalDistanceM)
                 + (saved.submittedObjectKey == nil ? " · 未提交" : " · 已提交"))
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            WalkOverlayCardActions {
                Button {
                    viewModel.openSavedDraft(saved.id)
                } label: {
                    WalkTextActionLabel(title: "打开")
                }
                .tint(Color.dawnAmber)
                Button(role: .destructive) {
                    viewModel.deleteSavedDraft(saved.id)
                } label: {
                    WalkTextActionLabel(title: "删除")
                }
            }
        }
        .modifier(WalkPanel())
    }

    private func stepTitle(_ step: Int, _ text: String) -> some View {
        HStack(spacing: 8) {
            Text("\(step)")
                .font(.caption.weight(.bold))
                .foregroundStyle(Color.abyssBlack)
                .frame(width: stepBadgeSize, height: stepBadgeSize)
                .background(Color.dawnAmber, in: Circle())
            Text(text)
                .font(.headline)
                .foregroundStyle(Color.textPrimary)
        }
    }
}
