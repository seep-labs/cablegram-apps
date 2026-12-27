import Testing
@testable import CablegramCore

struct MetadataCreditTests {
    @Test func artworkAddressNamesTheServiceToCredit() {
        #expect(MetadataCredit.of("https://artworks.thetvdb.com/banners/v4/movie/1/posters/a.jpg") == .theTVDB)
        #expect(MetadataCredit.of("https://image.tmdb.org/t/p/w500/a.jpg") == .tmdb)
        #expect(MetadataCredit.of(nil, "https://artworks.thetvdb.com/backgrounds/a.jpg") == .theTVDB)
    }

    @Test func ownCoverNoCoverAndLookAlikesCreditNobody() {
        #expect(MetadataCredit.of(nil) == nil)
        #expect(MetadataCredit.of("https://api.cablegram.app/api/catalog/items/1/poster") == nil)
        #expect(MetadataCredit.of("https://example.com/artworks.thetvdb.com/a.jpg") == nil)
    }
}
