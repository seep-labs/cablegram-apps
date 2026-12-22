import Foundation

// Port of `ChannelHints.kt` (CAB-60).

/// #245: the details a library channel post gives for its title, read from a caption laid out as a card (see
/// `ChannelHints.card`). Only fields recognised for sure; the server uses them before its cache and TMDB.
public struct TgCard: Sendable, Equatable {
    public var title: String
    public var year: Int?
    public var genres: [String]
    public var runtimeMinutes: Int?
    public var overview: String?
    public init(title: String, year: Int? = nil, genres: [String] = [], runtimeMinutes: Int? = nil, overview: String? = nil) {
        self.title = title; self.year = year; self.genres = genres; self.runtimeMinutes = runtimeMinutes; self.overview = overview
    }
}

/// A TMDB title named for one library video: `uniqueId` is the video's Telegram file id (file_unique_id).
public struct TgTmdbHint: Sendable, Equatable {
    public var uniqueId: String
    public var tmdbType: String
    public var tmdbId: Int
    public var season: Int?
    public var episode: Int?
    public var card: TgCard?
    /// #245: the reference is a photo post, whose photo is the title's poster.
    public var posterMessageId: Int64?
    public init(uniqueId: String, tmdbType: String, tmdbId: Int, season: Int? = nil, episode: Int? = nil, card: TgCard? = nil, posterMessageId: Int64? = nil) {
        self.uniqueId = uniqueId; self.tmdbType = tmdbType; self.tmdbId = tmdbId; self.season = season; self.episode = episode; self.card = card
        self.posterMessageId = posterMessageId
    }
}

/// TMDB references in the library channel. A message that mentions a library video as `#<file_unique_id>` and names one TMDB title
/// (`#movie_<id>`, `#tv_<id>`, `#tv_<id>_s02e03`, or a themoviedb.org link) describes that video, and so does a TMDB reference in the
/// video's own caption. Bots and people both post these; nothing here depends on who did or on how the message is laid out. Several
/// different titles in one message are ambiguous and ignored.
public enum ChannelHints {
    private struct Reference: Hashable { var type: String; var id: Int; var season: Int?; var episode: Int? }

    private static let tag = try! NSRegularExpression(pattern: #"#(movie|tv)_(\d{1,10})(?:_s(\d{1,4})e(\d{1,5}))?(?![A-Za-z0-9_])"#, options: .caseInsensitive)
    private static let link = try! NSRegularExpression(pattern: #"themoviedb\.org/(movie|tv)/(\d{1,10})(?:-[^\s/?#]*)?(?:/season/(\d{1,4})(?:/episode/(\d{1,5}))?)?"#, options: .caseInsensitive)
    private static let mention = try! NSRegularExpression(pattern: #"#([A-Za-z0-9_-]{8,64})"#)
    private static let headline = try! NSRegularExpression(pattern: #"^(.{1,300}?)\s*\((\d{4})\)$"#)
    private static let yearLine = try! NSRegularExpression(pattern: #"^Year:\s*(\d{4})$"#, options: .caseInsensitive)
    private static let genresLine = try! NSRegularExpression(pattern: #"^Genres?:\s*(.+)$"#, options: .caseInsensitive)
    private static let runtimeLine = try! NSRegularExpression(pattern: #"^Runtime:\s*(\d{1,4})\s*min(?:utes?)?\.?$"#, options: .caseInsensitive)
    private static let anyLabel = try! NSRegularExpression(pattern: #"^[\p{L} ]{2,24}:\s"#)
    private static let url = try! NSRegularExpression(pattern: #"https?://"#, options: .caseInsensitive)

    private static func whole(_ regex: NSRegularExpression, _ line: String) -> [String]? {
        guard let m = regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
              m.range.location == 0, m.range.length == (line as NSString).length else { return nil }
        return (1..<m.numberOfRanges).map { Range(m.range(at: $0), in: line).map { String(line[$0]) } ?? "" }
    }

    private static func contains(_ regex: NSRegularExpression, _ line: String) -> Bool {
        regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)) != nil
    }

    /// #245: a caption laid out as a card, as bots post them with the poster ("Title (Year)", then tags, "Year:",
    /// "Genres:", "Runtime: N min", a summary and a TMDB link). A card starts with "Title (Year)" and has at least one of
    /// the Year, Genres or Runtime lines. The summary is the plain text left over: no tag, link or "Label:" line. Anything
    /// else isn't a card, and nothing is guessed. Same rules as `ChannelHints.kt`.
    public static func card(_ text: String) -> TgCard? {
        let lines = text.components(separatedBy: .newlines).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        guard let first = lines.first, let head = whole(headline, first) else { return nil }
        let title = head[0].trimmingCharacters(in: .whitespaces)
        guard !title.isEmpty, !title.hasPrefix("#"), !contains(url, title), let headYear = Int(head[1]) else { return nil }
        var year: Int?
        var genres: [String]?
        var runtime: Int?
        var summary: [String] = []
        for line in lines.dropFirst() {
            if let y = whole(yearLine, line) {
                year = Int(y[0])
            } else if let g = whole(genresLine, line) {
                genres = Array(g[0].split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty && $0.count <= 60 }.prefix(12))
            } else if let r = whole(runtimeLine, line) {
                runtime = Int(r[0]).flatMap { (1...1500).contains($0) ? $0 : nil }
            } else if line.contains("#") || contains(url, line) || contains(anyLabel, line) {
                continue
            } else {
                summary.append(line)
            }
        }
        if year == nil && genres == nil && runtime == nil { return nil }
        // The headline and the Year line disagreeing means the layout isn't what we think.
        if let year, year != headYear { return nil }
        let overview = String(summary.joined(separator: "\n").prefix(4000))
        return TgCard(title: String(title.prefix(300)), year: (1870...2100).contains(headYear) ? headYear : nil, genres: genres ?? [],
                      runtimeMinutes: runtime, overview: overview.isEmpty ? nil : overview)
    }

    private static func groups(_ match: NSTextCheckingResult, in text: String) -> [String] {
        (1...4).map { index in Range(match.range(at: index), in: text).map { String(text[$0]) } ?? "" }
    }

    private static func reference(_ text: String) -> Reference? {
        let whole = NSRange(text.startIndex..., in: text)
        var found = Set<Reference>()
        for match in tag.matches(in: text, range: whole) + link.matches(in: text, range: whole) {
            let g = groups(match, in: text)
            guard let id = Int(g[1]), id > 0 else { continue }
            let tv = g[0].lowercased() == "tv"
            found.insert(Reference(type: tv ? "tv" : "movie", id: id, season: tv && !g[3].isEmpty ? Int(g[2]) : nil, episode: tv && !g[2].isEmpty ? Int(g[3]) : nil))
        }
        // The same title written twice (a tag and a link) is one; two different titles are a guess not worth making.
        let titles = Set(found.map { "\($0.type):\($0.id)" })
        guard titles.count == 1 else { return nil }
        return found.first { $0.season != nil } ?? found.first
    }

    /// The hints in `message` for videos in `known` (file ids); other hashtags are never sent anywhere.
    public static func from(_ message: TgMessage, known: Set<String>) -> [TgTmdbHint] {
        let text = message.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? (message.video?.caption ?? "") : message.text
        guard let ref = reference(text) else { return [] }
        var ids: [String] = []
        if let own = message.video?.file.uniqueId, !own.isEmpty { ids.append(own) }
        for match in mention.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            if let range = Range(match.range(at: 1), in: text) { let id = String(text[range]); if known.contains(id), !ids.contains(id) { ids.append(id) } }
        }
        let card = card(text)
        return ids.map { TgTmdbHint(uniqueId: $0, tmdbType: ref.type, tmdbId: ref.id, season: ref.season, episode: ref.episode, card: card,
                                     posterMessageId: message.photo ? message.messageId : nil) }
    }
}
