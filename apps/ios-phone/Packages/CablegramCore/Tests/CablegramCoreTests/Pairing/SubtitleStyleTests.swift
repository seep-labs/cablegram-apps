import XCTest
@testable import CablegramCore

final class SubtitleStyleTests: XCTestCase {
    private func profile(_ json: String) throws -> HouseholdProfile {
        try JSONDecoder().decode(HouseholdProfile.self, from: Data(json.utf8))
    }

    func testProfileWithoutStyleOrWithNullUsesTheDefaults() throws {
        XCTAssertNil(try profile(#"{"id":"p","name":"Me"}"#).subtitleStyle)
        XCTAssertNil(try profile(#"{"id":"p","name":"Me","subtitle_style":null}"#).subtitleStyle)
    }

    func testReadsTheStyleAndDefaultsUnknownValues() throws {
        let full = try profile(#"{"id":"p","name":"Me","subtitle_style":{"size":"x_large","color":"cyan","background":"solid","edge":"shadow","bold":true}}"#)
        XCTAssertEqual(full.subtitleStyle, SubtitleStyle(size: .xLarge, color: .cyan, background: .solid, edge: .shadow, bold: true))
        let odd = try profile(#"{"id":"p","name":"Me","subtitle_style":{"size":"huge","color":"yellow","bold":"yes"}}"#)
        XCTAssertEqual(odd.subtitleStyle, SubtitleStyle(color: .yellow))
    }

    func testSendsExactlyTheFieldsTheServerAccepts() {
        let json = SubtitleStyle(size: .xLarge, color: .green, background: .none, edge: .none, bold: true).json
        XCTAssertEqual(json["size"] as? String, "x_large")
        XCTAssertEqual(json["background"] as? String, "none")
        XCTAssertEqual(json["bold"] as? Bool, true)
        XCTAssertEqual(Set(json.keys), ["size", "color", "background", "edge", "bold"])
    }
}
