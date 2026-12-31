import SwiftUI

// MARK: - Visual identity (docs/architecture.md §5.1)

extension Color {
    static let abyssBlack = Color(red: 0.043, green: 0.051, blue: 0.071) // #0B0D12
    static let charcoalPanel = Color(red: 0.078, green: 0.094, blue: 0.129) // #141821
    static let contourLine = Color(red: 0.137, green: 0.165, blue: 0.220) // #232A38
    static let dawnAmber = Color(red: 0.961, green: 0.725, blue: 0.443) // #F5B971
    static let auroraTeal = Color(red: 0.392, green: 0.890, blue: 0.831) // #64E3D4
    static let rainBlue = Color(.sRGB, red: 91.0 / 255, green: 141.0 / 255, blue: 239.0 / 255) // #5B8DEF
    static let echoViolet = Color(red: 0.702, green: 0.616, blue: 0.859) // #B39DDB
    static let chartuneErrorRed = Color(.sRGB, red: 229.0 / 255, green: 115.0 / 255, blue: 115.0 / 255) // #E57373
    static let textPrimary = Color(red: 0.949, green: 0.937, blue: 0.914) // #F2EFE9
    static let textMuted = Color(red: 0.604, green: 0.639, blue: 0.698) // #9AA3B2
}

enum WalkLayout {
    static let pagePadding: CGFloat = 20
    static let activePadding: CGFloat = 24
    static let sectionSpacing: CGFloat = 20
    static let itemSpacing: CGFloat = 12
    static let cardPadding: CGFloat = 16
    static let cardRadius: CGFloat = 16
    static let mapRadius: CGFloat = 20
    static let minimumActionHeight: CGFloat = 44
    static let discoveryMapHeight: CGFloat = 240
    static let preparationMapHeight: CGFloat = 280
}

struct WalkOverlayField: ViewModifier {
    @Environment(\.isEnabled) private var isEnabled
    @FocusState private var isFocused: Bool

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: WalkLayout.cardRadius)
        content
            .focused($isFocused)
            .textFieldStyle(.plain)
            .tint(Color.echoViolet)
            .padding(WalkLayout.itemSpacing)
            .frame(maxWidth: .infinity, minHeight: WalkLayout.minimumActionHeight, alignment: .leading)
            .background {
                shape.fill(Color.charcoalPanel)
                    .contentShape(shape)
                    .onTapGesture { if isEnabled { isFocused = true } }
                    .accessibilityHidden(true)
            }
            .overlay {
                shape.strokeBorder(isFocused && isEnabled ? Color.echoViolet : Color.contourLine)
                    .allowsHitTesting(false)
            }
    }
}

struct WalkMapFrame: ViewModifier {
    let height: CGFloat
    var cornerRadius = WalkLayout.mapRadius

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: cornerRadius)
        content
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .clipShape(shape)
            .overlay { shape.strokeBorder(Color.contourLine).allowsHitTesting(false) }
    }
}

struct WalkPanel: ViewModifier {
    var borderColor: Color = .contourLine

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: WalkLayout.cardRadius)
        content
            .padding(WalkLayout.cardPadding)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.charcoalPanel, in: shape)
            .overlay { shape.strokeBorder(borderColor).allowsHitTesting(false) }
            .contentShape(shape)
    }
}

struct WalkMetricLayout<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var textSize
    let alignment: HorizontalAlignment
    @ViewBuilder let content: () -> Content

    var body: some View {
        Group {
            if textSize.isAccessibilitySize {
                VStack(alignment: alignment, spacing: WalkLayout.itemSpacing, content: content)
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .top, spacing: WalkLayout.itemSpacing, content: content)
                    LazyVGrid(columns: columns, spacing: WalkLayout.itemSpacing, content: content)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: cellAlignment)
    }

    private var cellAlignment: Alignment {
        Alignment(horizontal: alignment, vertical: .top)
    }

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 112), spacing: WalkLayout.itemSpacing, alignment: cellAlignment)]
    }
}

struct WalkActionPair<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var textSize
    @ViewBuilder let content: () -> Content

    var body: some View {
        if textSize.isAccessibilitySize {
            vertical
        } else {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: WalkLayout.itemSpacing, content: content)
                vertical
            }
        }
    }

    private var vertical: some View {
        VStack(spacing: WalkLayout.itemSpacing, content: content)
    }
}

struct WalkOverlay<Content: View>: View {
    let title: LocalizedStringKey
    let subtitle: LocalizedStringKey?
    let onClose: () -> Void
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(spacing: 0) {
            HStack(alignment: .center, spacing: WalkLayout.itemSpacing) {
                Text(title)
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(Color.textPrimary)
                    .accessibilityAddTraits(.isHeader)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Button(action: onClose) {
                    WalkTextActionLabel(title: "关闭")
                        .foregroundStyle(Color.textMuted)
                }
                .layoutPriority(1)
            }
            .padding(.horizontal, WalkLayout.pagePadding)
            .padding(.vertical, 8)
            .background(Color.charcoalPanel)
            Rectangle().fill(Color.contourLine).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: WalkLayout.sectionSpacing) {
                    if let subtitle {
                        Text(subtitle)
                            .font(.subheadline)
                            .foregroundStyle(Color.textMuted)
                    }
                    content()
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(WalkLayout.pagePadding)
            }
        }
        .background(Color.abyssBlack.ignoresSafeArea())
    }
}

struct WalkSessionScroll<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        GeometryReader { viewport in
            ScrollView {
                VStack(spacing: WalkLayout.sectionSpacing, content: content)
                    .padding(WalkLayout.activePadding)
                    .frame(maxWidth: .infinity, minHeight: viewport.size.height)
            }
        }
    }
}

struct WalkEchoActions: View {
    let recordTitle: String
    let listTitle: String
    let onRecord: () -> Void
    let onList: () -> Void
    var recordEnabled: Bool = true

    var body: some View {
        WalkActionPair {
            Button(action: onRecord) {
                WalkActionLabel(title: recordTitle, symbol: "mic.circle.fill")
            }
            .disabled(!recordEnabled)
            Button(action: onList) {
                WalkActionLabel(title: listTitle, symbol: "waveform.circle")
            }
        }
        .buttonStyle(.bordered)
        .tint(Color.echoViolet)
    }
}

struct WalkOverlayCardActions<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var textSize
    @ViewBuilder let content: () -> Content

    var body: some View {
        VStack(alignment: .trailing, spacing: 4) {
            Rectangle().fill(Color.contourLine).frame(height: 1)
            if textSize.isAccessibilitySize {
                stacked
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: WalkLayout.itemSpacing, content: content)
                    stacked
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .trailing)
    }

    private var stacked: some View {
        VStack(alignment: .trailing, spacing: 4, content: content)
    }
}

struct WalkChoiceGroup<Option: Hashable>: View {
    let title: LocalizedStringKey
    @Binding var selection: Option
    let options: [Option]
    let label: (Option) -> String

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title)
                .font(.caption)
                .foregroundStyle(Color.textMuted)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { choices }
                VStack(alignment: .leading, spacing: 8) { choices }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text(title))
    }

    private var choices: some View {
        ForEach(options, id: \.self) { option in
            let selected = selection == option
            Button {
                selection = option
            } label: {
                Text(label(option))
                    .font(.subheadline)
                    .foregroundStyle(selected ? Color.abyssBlack : Color.textMuted)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.horizontal, 12)
                    .frame(minWidth: WalkLayout.minimumActionHeight, minHeight: WalkLayout.minimumActionHeight)
                    .background(selected ? Color.dawnAmber : Color.charcoalPanel, in: Capsule())
                    .overlay {
                        Capsule().strokeBorder(selected ? Color.dawnAmber : Color.contourLine)
                            .allowsHitTesting(false)
                    }
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityAddTraits(selected ? .isSelected : [])
        }
    }
}

struct WalkActionTarget: ViewModifier {
    var fillsWidth = false

    func body(content: Content) -> some View {
        content
            .frame(minWidth: WalkLayout.minimumActionHeight, maxWidth: fillsWidth ? .infinity : nil,
                   minHeight: WalkLayout.minimumActionHeight)
            .contentShape(Rectangle())
    }
}

struct WalkTextActionLabel: View {
    let title: LocalizedStringKey

    var body: some View {
        Text(title)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .modifier(WalkActionTarget())
    }
}

struct WalkActionLabel: View {
    let title: String
    let symbol: String

    var body: some View {
        Label(title, systemImage: symbol)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .modifier(WalkActionTarget(fillsWidth: true))
    }
}
