import Foundation
import Testing
@testable import CablegramCore

// Port of `ChannelHintsTest.kt`.

@Suite struct ChannelHintsTests {
    let chat: Int64 = -1004481882279
    let nickels = "AgADZR4AAh5DeFI"

    func note(_ text: String) -> TgMessage { TgMessage(chatId: chat, messageId: 50, video: nil, text: text) }

    func video(_ unique: String, _ caption: String) -> TgVideo {
        TgVideo(chatId: chat, messageId: 40, file: TgFile(id: 1, size: 100, uniqueId: unique), fileName: "N.2026.mkv", caption: caption, mimeType: "video/x-matroska")
    }

    @Test func aReplyNamingALibraryVideoAndAMovieDescribesThatVideo() {
        let reply = note("✅ Video enrichment completed.\nvideo_id: #\(nickels)\n#movie_1313826")
        #expect(ChannelHints.from(reply, known: [nickels]) == [TgTmdbHint(uniqueId: nickels, tmdbType: "movie", tmdbId: 1313826)])
    }

    @Test func aCardWithTheSameTitleAsATagAndALinkIsOneReference() {
        let card = note("Nickels (2026)\n#movie_1313826\nvideo_id: #\(nickels)\nhttps://www.themoviedb.org/movie/1313826-nickels")
        #expect(ChannelHints.from(card, known: [nickels]) == [TgTmdbHint(uniqueId: nickels, tmdbType: "movie", tmdbId: 1313826)])
    }

    @Test func episodesKeepTheirSeasonAndEpisodeFromATagOrALink() {
        #expect(ChannelHints.from(note("#\(nickels) #tv_42_s02e03"), known: [nickels]) == [TgTmdbHint(uniqueId: nickels, tmdbType: "tv", tmdbId: 42, season: 2, episode: 3)])
        #expect(ChannelHints.from(note("#\(nickels) https://www.themoviedb.org/tv/1399-game-of-thrones/season/1/episode/9"), known: [nickels])
            == [TgTmdbHint(uniqueId: nickels, tmdbType: "tv", tmdbId: 1399, season: 1, episode: 9)])
    }

    @Test func aTMDBReferenceInAVideosOwnCaptionDescribesIt() {
        let captioned = TgMessage(chatId: chat, messageId: 40, video: video(nickels, "Nickels (2026) #movie_1313826"), text: "Nickels (2026) #movie_1313826")
        #expect(ChannelHints.from(captioned, known: []) == [TgTmdbHint(uniqueId: nickels, tmdbType: "movie", tmdbId: 1313826)])
    }

    @Test func nothingWithoutALibraryVideoAReferenceOrWithTwoDifferentTitles() {
        #expect(ChannelHints.from(note("#AgADunknown1 #movie_1"), known: [nickels]) == [])
        #expect(ChannelHints.from(note("⏳ Processing video… video_id: #\(nickels)"), known: [nickels]) == [])
        #expect(ChannelHints.from(note("#\(nickels) #movie_1 #movie_2"), known: [nickels]) == [])
    }

    // #245: a caption laid out as a card gives the title's details.

    @Test func cardPostGivesTheDetails() {
        let hollywood = "AgAD1BIAAnLgWFM"
        let posted = """
        Once Upon a Time in... Hollywood (2019)
        #movie_466272
        video_id: #\(hollywood)
        Year: 2019
        Genres: Comedy, Drama, Thriller
        Runtime: 162 min
        A faded television actor and his stunt double strive to achieve fame.
        https://www.themoviedb.org/movie/466272
        """
        let card = TgCard(title: "Once Upon a Time in... Hollywood", year: 2019, genres: ["Comedy", "Drama", "Thriller"], runtimeMinutes: 162,
                          overview: "A faded television actor and his stunt double strive to achieve fame.")
        #expect(ChannelHints.from(note(posted), known: [hollywood]) == [TgTmdbHint(uniqueId: hollywood, tmdbType: "movie", tmdbId: 466272, card: card)])
    }

    @Test func notACard() {
        #expect(ChannelHints.card("Nickels (2026)\n#movie_1313826\nSome words") == nil)
        #expect(ChannelHints.card("✅ Video enrichment completed.\nYear: 2019\nGenres: Drama") == nil)
        #expect(ChannelHints.card("#movie_1 (2019)\nYear: 2019") == nil)
        #expect(ChannelHints.card("Heat (1995)\nYear: 2001\nGenres: Crime") == nil)
    }

    @Test func unknownLabelsAndLinksStayOutOfTheSummary() {
        let card = ChannelHints.card("Heat (1995)\nDirector: Michael Mann\nRuntime: 2h 50m\nGenres: Crime, Drama\nhttps://x.y/z\nA heist.")
        #expect(card == TgCard(title: "Heat", year: 1995, genres: ["Crime", "Drama"], runtimeMinutes: nil, overview: "A heist."))
    }

    @Test func aPhotoPostIsThePoster() {
        let photo = TgMessage(chatId: chat, messageId: 77, text: "#movie_603 #AgAD1BIAAnLgWFM", photo: true)
        #expect(ChannelHints.from(photo, known: ["AgAD1BIAAnLgWFM"]).map(\.posterMessageId) == [77])
        #expect(ChannelHints.from(note("#movie_603 #AgAD1BIAAnLgWFM"), known: ["AgAD1BIAAnLgWFM"]).map(\.posterMessageId) == [nil])
    }
}
