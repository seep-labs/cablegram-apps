import Foundation

/// What a TV last said its player was doing (`GET /api/control/playback/{deviceId}`).
public struct TvPlayback: Sendable, Equatable {
    public var state: String
    public var videoId: String?
    public var originId: String?
    public var positionMs: Int64?
    /// How long ago the server received the report; nil when the TV has not reported since the server started.
    public var ageMs: Int64?
    public var online: Bool
    public var volume: Int?
    /// The subtitle on screen there; nil from a TV that does not report it.
    public var subtitle: TvSubtitle?
    /// The subtitles it can switch to; nil when it takes no track choice from the phone (LG, Samsung).
    public var subtitleTracks: [TvSubtitle]?

    public init(state: String, videoId: String? = nil, originId: String? = nil, positionMs: Int64? = nil, ageMs: Int64? = nil, online: Bool, volume: Int? = nil,
                subtitle: TvSubtitle? = nil, subtitleTracks: [TvSubtitle]? = nil) {
        self.state = state; self.videoId = videoId; self.originId = originId; self.positionMs = positionMs; self.ageMs = ageMs; self.online = online; self.volume = volume
        self.subtitle = subtitle; self.subtitleTracks = subtitleTracks
    }
}

/// A subtitle as the TV reports it: `kind` "cablegram" (a saved subtitle), "embedded" (a track inside the video file, `key` naming its
/// saved timing fix) or "off". `text` is false for picture subtitles, whose look cannot change (Android `TvSubtitle`).
public struct TvSubtitle: Sendable, Equatable, Hashable {
    public var kind: String
    public var id: String?
    public var key: String?
    public var language: String?
    public var label: String?
    public var text: Bool
    public var delayMs: Int64?

    public init(kind: String, id: String? = nil, key: String? = nil, language: String? = nil, label: String? = nil, text: Bool = true, delayMs: Int64? = nil) {
        self.kind = kind; self.id = id; self.key = key; self.language = language; self.label = label; self.text = text; self.delayMs = delayMs
    }

    /// Reads one from the playback report; nil for a kind this app does not know.
    public init?(json o: [String: Any]) {
        guard let kind = o["kind"] as? String, ["cablegram", "embedded", "off"].contains(kind) else { return nil }
        self.init(kind: kind, id: o["id"] as? String, key: o["key"] as? String, language: o["language"] as? String, label: o["label"] as? String,
                  text: o["text"] as? Bool ?? true, delayMs: (o["delay_ms"] as? NSNumber)?.int64Value)
    }
}

/// What the phone's remote should do after reading `TvPlayback`.
public enum TvFollow: Sendable, Equatable {
    /// Nothing new, or nothing the phone can trust: keep showing what it has.
    case keep
    /// The TV is not playing anything (the title ended or was stopped there, or the TV went away).
    case stopped
    case playing(paused: Bool)
    /// The TV is playing another title, started on the TV itself.
    case other(videoId: String?, originId: String?, paused: Bool)
}

/// How often the phone asks while a title plays on a TV and the app is open.
public let tvFollowPollMs: Int64 = 3_000
/// How often the phone checks an idle paired TV while the app is open, so TV-started playback appears on the phone.
public let tvIdleFollowPollMs: Int64 = 6_000
/// For this long after the phone's own command, a TV report made before it is not trusted (CAB-57).
public let ownCommandShieldMs: Int64 = 10_000
/// A TV with a title open refreshes its report every 15 s, paused or playing; one this old means the player is gone
/// (closed with Home, the screensaver, sleep or a crash) without a "stopped" report (#249).
public let tvPlayingStaleMs: Int64 = 45_000
/// A TV's answers to play, pause or stop that mean it has no player open, so nothing plays there (#249).
public let nothingPlayingReasons: Set<String> = ["not_applicable", "not_handled", "player_closed"]
/// The TV's command channel has been closed this long: it is off or the app was closed.
public let tvGoneMs: Int64 = 20_000

/// CAB-57: the phone's remote follows the TV instead of the last command it sent. `sinceOwnCommandMs` is how long ago this phone's
/// last command was answered: shortly after it, a report older than that may predate the command's effect. Later the TV's newest
/// report wins. A stopped TV does not report again; a playing or paused one refreshes its report.
public func followTv(_ report: TvPlayback, nowPlayingId: String?, sinceOwnCommandMs: Int64, nowPlayingCatalogId: String? = nil) -> TvFollow {
    guard let age = report.ageMs, report.state != "unknown" else { return .keep }
    if age >= sinceOwnCommandMs && sinceOwnCommandMs < ownCommandShieldMs { return .keep }
    if !report.online && age > tvGoneMs { return .stopped }
    switch report.state {
    case "stopped": return .stopped
    case "playing", "paused":
        let paused = report.state == "paused"
        if age > tvPlayingStaleMs { return .stopped }
        let sameTitle = nowPlayingId != nil && (
            nowPlayingId == report.videoId ||
            nowPlayingId == report.originId ||
            (nowPlayingCatalogId != nil && nowPlayingCatalogId == report.videoId)
        )
        if sameTitle { return .playing(paused: paused) }
        if report.videoId != nil || report.originId != nil { return .other(videoId: report.videoId, originId: report.originId, paused: paused) }
        return .playing(paused: paused)
    default: return .keep
    }
}

/// Matches a TV playback report (`videoId` catalog UUID and/or `originId` local identity) to a phone library item.
public func matchPlayingItem(_ items: [LibraryItem], videoId: String?, originId: String?) -> LibraryItem? {
    let hasVideo = !(videoId ?? "").isEmpty
    let hasOrigin = !(originId ?? "").isEmpty
    guard hasVideo || hasOrigin else { return nil }
    return items.first { item in
        (hasVideo && (item.id == videoId || item.catalogItemId == videoId)) ||
        (hasOrigin && (item.id == originId || item.catalogItemId == originId))
    }
}

/// Which paired TV the remote should point at after a round of playback reports, or nil to keep `selectedId`.
/// A TV that is playing wins; with nothing playing, an offline selection gives way to the first online TV in
/// `online` (in poll order). A TV the person picked by hand (`manualChoice`) is never overridden.
public func tvToSelect(selectedId: String?, playingId: String?, online: [(id: String, online: Bool)], manualChoice: Bool) -> String? {
    if manualChoice { return nil }
    if let playingId { return playingId == selectedId ? nil : playingId }
    if let selectedId, online.first(where: { $0.id == selectedId })?.online != false { return nil }
    return online.first(where: { $0.online && $0.id != selectedId })?.id
}
