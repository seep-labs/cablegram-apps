import Foundation

/// How a profile's subtitles look on every TV (#241). Kept on the server with the profile (`subtitle_style`); the
/// phone edits it, and the TVs redraw when the server tells them it changed. Same values and defaults as the TV apps
/// and the Android phone app.
public struct SubtitleStyle: Codable, Sendable, Equatable {
    public enum Size: String, Codable, Sendable, CaseIterable { case small, medium, large, xLarge = "x_large" }
    public enum TextColor: String, Codable, Sendable, CaseIterable {
        case white, yellow, cyan, green
        /// The text color on the TVs, as 0xRRGGBB.
        public var rgb: UInt32 {
            switch self {
            case .white: return 0xFFFFFF
            case .yellow: return 0xFFE94D
            case .cyan: return 0x5FF4FF
            case .green: return 0x7DFF7A
            }
        }
    }
    public enum Background: String, Codable, Sendable, CaseIterable { case none, translucent, solid }
    public enum Edge: String, Codable, Sendable, CaseIterable { case none, outline, shadow }

    public var size: Size
    public var color: TextColor
    public var background: Background
    public var edge: Edge
    public var bold: Bool

    public static let `default` = SubtitleStyle()

    public init(size: Size = .medium, color: TextColor = .white, background: Background = .translucent, edge: Edge = .outline, bold: Bool = false) {
        self.size = size; self.color = color; self.background = background; self.edge = edge; self.bold = bold
    }

    /// An unknown or missing value is that field's default, so a newer server's value never hides the whole style.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = SubtitleStyle.default
        size = (try? c.decodeIfPresent(Size.self, forKey: .size)) ?? d.size
        color = (try? c.decodeIfPresent(TextColor.self, forKey: .color)) ?? d.color
        background = (try? c.decodeIfPresent(Background.self, forKey: .background)) ?? d.background
        edge = (try? c.decodeIfPresent(Edge.self, forKey: .edge)) ?? d.edge
        bold = (try? c.decodeIfPresent(Bool.self, forKey: .bold)) ?? d.bold
    }

    /// The body of `PATCH /api/profiles/{id}/subtitle-style`.
    public var json: [String: Any] {
        ["size": size.rawValue, "color": color.rawValue, "background": background.rawValue, "edge": edge.rawValue, "bold": bold]
    }
}
