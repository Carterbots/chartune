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

    var body: some View {
        ZStack {
            Color.abyssBlack.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    header
                    titleField
                    templateSection
                    routeSection
                    marksSection
                    generateSection
                    if viewModel.draft != nil {
                        draftSection
                    }
                    savedDraftsSection
                    if let status = viewModel.statusMessage {
                        Text(status)
                            .font(.subheadline)
                            .foregroundStyle(Color.auroraTeal)
                    }
                }
                .padding(20)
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
        }
        .onDisappear {
            viewModel.stopAudition()
            viewModel.stopTrackRecording()
        }
    }

    private var header: some View {
        HStack {
            VStack(alignment: .leading, spacing: 4) {
                Text("把这条路写成歌")
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(.white)
                Text("选个风格，走一遍，沿途打点，剩下的交给径音")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.65))
            }
            Spacer()
            Button {
                dismiss()
            } label: {
                Image(systemName: "xmark.circle.fill")
                    .font(.title3)
                    .foregroundStyle(.white.opacity(0.5))
            }
        }
    }

    private var titleField: some View {
        TextField("给这首歌起个名字（例如：毕业那天的湖边）",
                  text: $viewModel.title)
            .textFieldStyle(.roundedBorder)
    }

    // MARK: Step 1 -- template

    private var templateSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepTitle(1, "选音乐模板")
            ForEach(SongTemplate.catalogue) { template in
                Button {
                    viewModel.template = template
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(template.name)
                                .font(.headline)
                                .foregroundStyle(.white)
                            Text(template.mood)
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.6))
                            Text("\(Int(template.bpm)) BPM · \(template.key)")
                                .font(.caption2)
                                .foregroundStyle(Color.auroraTeal)
                        }
                        Spacer()
                        if viewModel.template.id == template.id {
                            Image(systemName: "checkmark.circle.fill")
                                .foregroundStyle(Color.dawnAmber)
                        }
                    }
                    .padding(14)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.charcoalPanel)
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                    .overlay(
                        RoundedRectangle(cornerRadius: 14)
                            .stroke(viewModel.template.id == template.id
                                    ? Color.dawnAmber
                                    : Color.white.opacity(0.06),
                                    lineWidth: 1.5))
                }
                .buttonStyle(.plain)
            }
        }
    }

    // MARK: Step 2 -- route

    private var routeSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepTitle(2, "选一段路")
            Picker("路线方式", selection: $viewModel.routeMode) {
                ForEach(UGCViewModel.RouteMode.allCases, id: \.self) {
                    mode in
                    Text(mode.displayName).tag(mode)
                }
            }
            .pickerStyle(.segmented)

            if viewModel.routeMode == .track {
                HStack(spacing: 12) {
                    if viewModel.isRecordingTrack {
                        Button(role: .destructive) {
                            viewModel.stopTrackRecording()
                        } label: {
                            Label("走完了", systemImage: "stop.circle.fill")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(Color.echoViolet)
                    } else {
                        Button {
                            viewModel.startTrackRecording()
                        } label: {
                            Label(viewModel.track.isEmpty
                                  ? "开始走，录轨迹" : "重新走一遍",
                                  systemImage: "figure.walk.circle.fill")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(Color.dawnAmber)
                        .foregroundStyle(Color.abyssBlack)
                    }
                }
                Text("已录 \(formatDistance(viewModel.trackDistanceM))"
                     + " · \(viewModel.track.count) 个轨迹点")
                    .font(.caption)
                    .foregroundStyle(Color.auroraTeal)
            } else {
                HStack(spacing: 12) {
                    Button {
                        viewModel.setStartPoint()
                    } label: {
                        Label(viewModel.startPoint == nil
                              ? "把当前位置设为起点" : "起点已定",
                              systemImage: "flag.circle")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.dawnAmber)
                    Button {
                        viewModel.setEndPoint()
                    } label: {
                        Label(viewModel.endPoint == nil
                              ? "把当前位置设为终点" : "终点已定",
                              systemImage: "flag.checkered.circle")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
                }
                if viewModel.effectiveDistanceM > 0 {
                    Text("直线距离 "
                         + formatDistance(viewModel.effectiveDistanceM))
                        .font(.caption)
                        .foregroundStyle(Color.auroraTeal)
                }
            }
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    // MARK: Step 3 -- marks

    private var marksSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepTitle(3, "沿途打点（可选）")
            HStack(spacing: 10) {
                TextField("此刻的心情…", text: $emotionNote)
                    .textFieldStyle(.roundedBorder)
                Button {
                    viewModel.addEmotionMark(note: emotionNote)
                    emotionNote = ""
                } label: {
                    Image(systemName: "heart.circle.fill")
                }
                .tint(Color.echoViolet)
            }
            HStack(spacing: 12) {
                if viewModel.isRecordingVoiceMark {
                    Button(role: .destructive) {
                        viewModel.stopVoiceMark()
                    } label: {
                        Label("录好了", systemImage: "stop.circle.fill")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.echoViolet)
                } else {
                    Button {
                        viewModel.startVoiceMark()
                    } label: {
                        Label("语音标记", systemImage: "mic.circle")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.echoViolet)
                }
                PhotosPicker(selection: $photoItem,
                             matching: .images) {
                    Label("照片标记", systemImage: "photo.circle")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                }
                .buttonStyle(.bordered)
                .tint(Color.rainBlue)
                .onChange(of: photoItem) { item in
                    guard let item else { return }
                    Task {
                        if let data = try? await item.loadTransferable(
                            type: Data.self) {
                            viewModel.addPhotoMark(imageData: data,
                                                   note: "")
                        }
                        photoItem = nil
                    }
                }
            }
            ForEach(viewModel.marks) { mark in
                HStack(spacing: 10) {
                    Image(systemName: mark.kind.systemImage)
                        .foregroundStyle(Color.echoViolet)
                    Text(mark.note.isEmpty
                         ? mark.kind.displayName : mark.note)
                        .foregroundStyle(.white)
                        .lineLimit(1)
                    Spacer()
                    Text(formatDistance(mark.distanceAlongM))
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.55))
                    Button(role: .destructive) {
                        viewModel.removeMark(mark)
                    } label: {
                        Image(systemName: "trash")
                    }
                }
                .font(.subheadline)
            }
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    // MARK: Step 4 -- generate / audition / submit

    private var generateSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepTitle(4, "生成你的歌")
            Button {
                viewModel.generateDraft()
            } label: {
                Label("自动编排生成 score 草稿",
                      systemImage: "music.note.list")
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 14)
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.dawnAmber)
            .foregroundStyle(Color.abyssBlack)
            .disabled(!viewModel.canGenerate)
            if !viewModel.canGenerate {
                Text("先走出至少 50 米的路线")
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.55))
            }
        }
    }

    private var draftSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let draft = viewModel.draft {
                Text(draft.title)
                    .font(.headline)
                    .foregroundStyle(.white)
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
                        peerCoordinate: nil)
                        .frame(height: 200)
                        .clipShape(RoundedRectangle(cornerRadius: 16))
                }
                auditionControls(draft: draft)
                submitControls(draft: draft)
            }
        }
        .padding(16)
        .background(Color.charcoalPanel)
        .clipShape(RoundedRectangle(cornerRadius: 16))
    }

    private func auditionControls(draft: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                if viewModel.isAuditioning {
                    Button(role: .destructive) {
                        viewModel.stopAudition()
                    } label: {
                        Label("停止试听", systemImage: "stop.fill")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.echoViolet)
                } else {
                    Button {
                        viewModel.startAudition()
                    } label: {
                        Label("本地试听（虚拟行人）",
                              systemImage: "play.fill")
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                    }
                    .buttonStyle(.bordered)
                    .tint(Color.auroraTeal)
                }
                Picker("倍速", selection: $viewModel.auditionSpeedMultiplier) {
                    Text("1×").tag(1.0)
                    Text("5×").tag(5.0)
                    Text("10×").tag(10.0)
                    Text("20×").tag(20.0)
                }
                .pickerStyle(.segmented)
                .frame(width: 170)
            }
            if viewModel.isAuditioning {
                ProgressView(
                    value: min(viewModel.auditionDistanceM,
                               draft.totalDistanceM),
                    total: max(draft.totalDistanceM, 1))
                    .tint(Color.dawnAmber)
                Text("虚拟行人已走 "
                     + formatDistance(viewModel.auditionDistanceM))
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.6))
            }
        }
    }

    private func submitControls(draft: UGCDraft) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Button {
                viewModel.submitDraft()
            } label: {
                if viewModel.isSubmitting {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                } else {
                    Label(draft.submittedObjectKey == nil
                          ? "提交这首歌" : "重新提交",
                          systemImage: "square.and.arrow.up")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(Color.auroraTeal)
            .foregroundStyle(Color.abyssBlack)
            .disabled(viewModel.isSubmitting)
            if let shareURL = draft.shareURL,
               let url = URL(string: shareURL) {
                ShareLink(item: url) {
                    Label("把分享链接送给想送的人",
                          systemImage: "gift")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 12)
                }
                .buttonStyle(.bordered)
                .tint(Color.dawnAmber)
            }
        }
    }

    private var savedDraftsSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            if !viewModel.savedDrafts.isEmpty {
                Text("我的草稿")
                    .font(.headline)
                    .foregroundStyle(.white)
                ForEach(viewModel.savedDrafts) { saved in
                    HStack(spacing: 10) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(saved.title)
                                .foregroundStyle(.white)
                                .lineLimit(1)
                            Text("\(saved.template.name) · "
                                 + formatDistance(saved.totalDistanceM)
                                 + (saved.submittedObjectKey == nil
                                    ? " · 未提交" : " · 已提交"))
                                .font(.caption)
                                .foregroundStyle(.white.opacity(0.55))
                        }
                        Spacer()
                        Button("打开") {
                            viewModel.openSavedDraft(saved)
                        }
                        .tint(Color.dawnAmber)
                        Button(role: .destructive) {
                            viewModel.deleteSavedDraft(saved)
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

    private func stepTitle(_ step: Int, _ text: String) -> some View {
        HStack(spacing: 8) {
            Text("\(step)")
                .font(.caption.weight(.bold))
                .foregroundStyle(Color.abyssBlack)
                .frame(width: 20, height: 20)
                .background(Color.dawnAmber)
                .clipShape(Circle())
            Text(text)
                .font(.headline)
                .foregroundStyle(.white)
        }
    }
}
