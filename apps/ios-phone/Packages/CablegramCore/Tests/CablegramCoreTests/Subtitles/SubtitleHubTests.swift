import XCTest
@testable import CablegramCore

final class SubtitleHubTests: XCTestCase {
    private let saved = SavedSubtitleTiming(id: "s1", language: "en", offset: 1.5, scale: 1.001, cues: [])

    func testTimingFollowsTheTrackTheTVShowsElseTheSavedSubtitle() {
        let embedded = TvSubtitle(kind: "embedded", id: "3", key: "en:1")
        XCTAssertEqual(TimingTarget.of(playingHere: true, tvSubtitle: embedded, saved: saved), .embedded(key: "en:1"))
        XCTAssertEqual(TimingTarget.of(playingHere: true, tvSubtitle: TvSubtitle(kind: "cablegram", id: "1000"), saved: saved), .saved(id: "s1", scale: 1.001))
        // An older TV reports nothing: the saved subtitle, as before.
        XCTAssertEqual(TimingTarget.of(playingHere: true, tvSubtitle: nil, saved: saved), .saved(id: "s1", scale: 1.001))
        XCTAssertNil(TimingTarget.of(playingHere: true, tvSubtitle: TvSubtitle(kind: "off"), saved: saved))
        // A track inside the file can only be lined up while it plays on the TV.
        XCTAssertEqual(TimingTarget.of(playingHere: false, tvSubtitle: embedded, saved: saved), .saved(id: "s1", scale: 1.001))
        XCTAssertNil(TimingTarget.of(playingHere: false, tvSubtitle: nil, saved: nil))
        XCTAssertNil(TimingTarget.of(playingHere: true, tvSubtitle: TvSubtitle(kind: "embedded", id: "3"), saved: saved))
    }

    func testAStepStaysWithinTenMinutesEitherWay() {
        XCTAssertEqual(nextTimingMs(1_000, 250), 1_250)
        XCTAssertEqual(nextTimingMs(599_900, 1_000), 600_000)
        XCTAssertEqual(nextTimingMs(-599_900, -1_000), -600_000)
    }

    func testTheTVsSubtitleReportIsReadAndAnUnknownKindIgnored() throws {
        let o = try JSONSerialization.jsonObject(with: Data(#"{"kind":"embedded","id":"4","key":"fa:1","language":"fa","label":"Persian","text":false,"delay_ms":-500}"#.utf8)) as! [String: Any]
        XCTAssertEqual(TvSubtitle(json: o), TvSubtitle(kind: "embedded", id: "4", key: "fa:1", language: "fa", label: "Persian", text: false, delayMs: -500))
        XCTAssertNil(TvSubtitle(json: ["kind": "teletext"]))
        XCTAssertEqual(TvSubtitle(json: ["kind": "off"]), TvSubtitle(kind: "off"))
    }

    func testEmbeddedTimingsComeWithTheSavedSubtitles() throws {
        let list = try JSONDecoder().decode(SavedSubtitleList.self, from: Data(#"{"subtitles":[],"embeddedTimings":[{"track":"en:1","offsetMs":1500}]}"#.utf8))
        XCTAssertEqual(list.embeddedTimings, [EmbeddedTiming(track: "en:1", offsetMs: 1500)])
        XCTAssertEqual(try JSONDecoder().decode(SavedSubtitleList.self, from: Data(#"{"subtitles":[]}"#.utf8)).embeddedTimings, [])
    }
}
