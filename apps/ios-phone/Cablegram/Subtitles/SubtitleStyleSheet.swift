import SwiftUI
import CablegramCore

/// Edits a profile's subtitle look on the TVs (#241). Every choice is saved at once and the TVs redraw, so the person
/// can watch the change on the TV while choosing; the preview shows it here too. Same choices as the Android phone app.
struct SubtitleStyleSheet: View {
    let viewModel: PhoneViewModel
    @State var profileId: String?
    @Environment(\.dismiss) private var dismiss

    private var profile: HouseholdProfile? {
        viewModel.profiles.first { $0.id == profileId } ?? viewModel.profiles.first
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let profile {
                        content(profile, style: profile.subtitleStyle ?? .default)
                    } else {
                        Text(key: "subtitle_style_loading").foregroundStyle(Color.phoneMuted)
                    }
                }
                .padding(20)
            }
            .phoneScreenBackground()
            .navigationTitle(L("subtitle_style_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L("subtitle_style_reset")) { if let profile { viewModel.updateProfileSubtitleStyle(profile, nil) } }
                        .disabled(profile?.subtitleStyle == nil)
                        .accessibilityIdentifier("subtitle_style_reset")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(L("subtitle_style_done")) { dismiss() }.accessibilityIdentifier("subtitle_style_done")
                }
            }
        }
        .task { if viewModel.profiles.isEmpty { viewModel.loadProfiles() } }
    }

    @ViewBuilder private func content(_ profile: HouseholdProfile, style: SubtitleStyle) -> some View {
        let change = { (next: SubtitleStyle) in viewModel.updateProfileSubtitleStyle(profile, next) }
        if viewModel.profiles.count > 1 {
            label("subtitle_style_profile")
            Picker(L("subtitle_style_profile"), selection: Binding(get: { profile.id }, set: { profileId = $0 })) {
                ForEach(viewModel.profiles) { Text(verbatim: $0.name).tag($0.id) }
            }
            .pickerStyle(.menu).tint(Color.phoneAccent)
        }
        SubtitlePreview(style: style)
        label("subtitle_style_size")
        choices(SubtitleStyle.Size.allCases, style.size, name: Self.name) { var s = style; s.size = $0; change(s) }
        label("subtitle_style_color")
        choices(SubtitleStyle.TextColor.allCases, style.color, name: Self.name) { var s = style; s.color = $0; change(s) }
        label("subtitle_style_background")
        choices(SubtitleStyle.Background.allCases, style.background, name: Self.name) { var s = style; s.background = $0; change(s) }
        label("subtitle_style_edge")
        choices(SubtitleStyle.Edge.allCases, style.edge, name: Self.name) { var s = style; s.edge = $0; change(s) }
        Toggle(isOn: Binding(get: { style.bold }, set: { var s = style; s.bold = $0; change(s) })) {
            Text(key: "subtitle_style_bold").foregroundStyle(.white)
        }
        .tint(.phoneAccent).accessibilityIdentifier("subtitle_style_bold")
        Text(key: "subtitle_style_note").font(.system(.caption)).foregroundStyle(Color.phoneMuted)
    }

    private func label(_ key: String) -> some View {
        Text(key: key).font(.system(.subheadline, weight: .semibold)).foregroundStyle(Color.phoneMuted)
    }

    private func choices<T: RawRepresentable & Hashable>(_ all: [T], _ selected: T, name: @escaping (T) -> String, onSelect: @escaping (T) -> Void) -> some View where T.RawValue == String {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(all, id: \.self) { value in
                    Button { onSelect(value) } label: {
                        Text(verbatim: name(value))
                            .font(.system(.subheadline, weight: value == selected ? .semibold : .regular))
                            .padding(.horizontal, 12).padding(.vertical, 7)
                            .foregroundStyle(value == selected ? Color.black : .white)
                            .background(value == selected ? Color.phoneAccent : Color.white.opacity(0.08), in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("subtitle_style_\(value.rawValue)")
                    .accessibilityAddTraits(value == selected ? .isSelected : [])
                }
            }
        }
    }

    private static func name(_ size: SubtitleStyle.Size) -> String {
        switch size {
        case .small: return L("subtitle_style_small")
        case .medium: return L("subtitle_style_medium")
        case .large: return L("subtitle_style_large")
        case .xLarge: return L("subtitle_style_x_large")
        }
    }
    private static func name(_ color: SubtitleStyle.TextColor) -> String { L("subtitle_style_\(color.rawValue)") }
    private static func name(_ background: SubtitleStyle.Background) -> String { L("subtitle_style_\(background.rawValue)") }
    private static func name(_ edge: SubtitleStyle.Edge) -> String { L("subtitle_style_\(edge.rawValue)") }
}

/// A frame of "film" with a sample line, drawn the way the TVs draw it (smaller, to fit the phone).
private struct SubtitlePreview: View {
    let style: SubtitleStyle

    var body: some View {
        let rgb = style.color.rgb
        let color = Color(red: Double((rgb >> 16) & 0xFF) / 255, green: Double((rgb >> 8) & 0xFF) / 255, blue: Double(rgb & 0xFF) / 255)
        let size: CGFloat = switch style.size { case .small: 13; case .medium: 16; case .large: 20; case .xLarge: 24 }
        let text = Text(key: "subtitle_style_sample").font(.system(size: size, weight: style.bold ? .bold : .medium)).multilineTextAlignment(.center)
        ZStack(alignment: .bottom) {
            LinearGradient(colors: [Color(red: 0.42, green: 0.56, blue: 0.66), Color(red: 0.23, green: 0.29, blue: 0.21)], startPoint: .top, endPoint: .bottom)
            ZStack {
                // The outline: the same text in black, nudged around the filled text.
                if style.edge == .outline {
                    ForEach(Array([(-1.5, 0.0), (1.5, 0.0), (0.0, -1.5), (0.0, 1.5), (-1, -1), (1, 1), (-1, 1), (1, -1)].enumerated()), id: \.offset) { _, d in
                        text.foregroundStyle(.black).offset(x: d.0, y: d.1)
                    }
                }
                text.foregroundStyle(color)
                    .shadow(color: style.edge == .shadow ? .black.opacity(0.9) : .clear, radius: 2, x: 2, y: 2)
            }
            .padding(.horizontal, 6).padding(.vertical, 2)
            .background(background, in: RoundedRectangle(cornerRadius: 4))
            .padding(12)
        }
        .frame(maxWidth: .infinity, minHeight: 112)
        .clipShape(RoundedRectangle(cornerRadius: 12))
    }

    private var background: Color {
        switch style.background {
        case .none: return .clear
        case .translucent: return .black.opacity(0.35)
        case .solid: return .black
        }
    }
}
