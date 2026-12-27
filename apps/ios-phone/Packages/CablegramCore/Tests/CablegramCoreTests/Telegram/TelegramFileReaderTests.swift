import Foundation
import Testing
@testable import CablegramCore

// Port of `TelegramFileReaderTest.kt` (real short waits instead of virtual time; the stall tests move the reader's clock by hand).

@Suite struct TelegramFileReaderTests {
    let mb = TelegramFileReader.mb

    @Test func rangeHeaderParsingCoversWhatPlayersSend() {
        #expect(TelegramByteRange.parse(nil, size: 1000) == .full(size: 1000))
        #expect(TelegramByteRange.parse("bytes=0-", size: 1000) == .partial(start: 0, end: 999, size: 1000))
        #expect(TelegramByteRange.parse("bytes=100-199", size: 1000) == .partial(start: 100, end: 199, size: 1000))
        #expect(TelegramByteRange.parse("bytes=900-5000", size: 1000) == .partial(start: 900, end: 999, size: 1000))
        #expect(TelegramByteRange.parse("bytes=-100", size: 1000) == .partial(start: 900, end: 999, size: 1000))
        #expect(TelegramByteRange.parse("bytes=1000-", size: 1000) == .unsatisfiable(size: 1000))
        #expect(TelegramByteRange.parse("bytes=500-400", size: 1000) == .unsatisfiable(size: 1000))
        #expect(TelegramByteRange.parse("items=0-1", size: 1000) == .full(size: 1000))
        #expect(TelegramByteRange.parse("bytes=100-199", size: 1000).contentRange == "bytes 100-199/1000")
    }

    @Test func readsWaitForTelegramAndNeverAskForMoreThanAWindow() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256)

        let read = Task { try await reader.read(fileId: 1, position: 0, want: 512) }
        #expect(await eventually { api.calls == ["download:1@0+1024"] })
        api.deliver(1, bytes: 300)
        let bytes = try #require(try await finish(read))
        #expect(bytes.count == 300, "only what is downloaded is served")
        #expect(bytes == api.content[1]!.subdata(in: 0..<300))
        #expect(reader.bytesServed == 300)
    }

    @Test func theWindowMovesWithTheReader() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 8192)
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256, timeout: 0.5)
        #expect(!reader.needsMove(start: 0, position: 700))
        #expect(reader.needsMove(start: 0, position: 800), "past window - refillAt")
        #expect(reader.needsMove(start: 1000, position: 10), "seek backwards")
        #expect(reader.needsMove(start: nil, position: 0))

        api.deliver(1, bytes: 1024)
        _ = try await reader.read(fileId: 1, position: 0, want: 100)
        api.updateFile(1) { $0.downloadedPrefixSize = 8192 } // everything present
        _ = try await reader.read(fileId: 1, position: 900, want: 100)
        #expect(api.calls == ["download:1@0+1024", "download:1@900+1024"])
    }

    @Test func theLocalCopyIsDroppedOnceItExceedsTheStorageCap() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 64 * 1024)
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256, maxStored: 2048, timeout: 10)
        api.deliver(1, bytes: 1024, stored: 1024)
        _ = try await reader.read(fileId: 1, position: 0, want: 10)
        // A seek far ahead after 3 KB were stored: drop, then download at the new position.
        api.updateFile(1) { $0.downloadedSize = 3072 }
        let far = Task { try await reader.read(fileId: 1, position: 40_000, want: 10) }
        let expected = ["download:1@0+1024", "cancelDownload:1", "deleteLocalFile:1", "download:1@40000+1024"]
        #expect(await eventually { api.calls == expected })
        #expect(api.calls == expected)
        api.deliver(1, bytes: 1024)
        #expect(try await finish(far)?.count == 10)
    }

    @Test func aFailedReadIsRetriedInsteadOfEndingTheStream() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.deliver(1, bytes: 4096)
        api.failReadsRemaining = 2
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256)
        #expect(try await reader.read(fileId: 1, position: 0, want: 64)?.count == 64)
    }

    @Test func nothingArrivingEndsTheReadWithNilAfterTheTimeout() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256, timeout: 0.4)
        #expect(try await reader.read(fileId: 1, position: 0, want: 64) == nil)
    }

    // MARK: stalls

    private func reader(_ api: FakeTelegramApi, _ clock: TgLocked<Date>, _ log: TgLocked<[String]> = TgLocked([])) -> TelegramFileReader {
        TelegramFileReader(api: api, window: 1024, refillAt: 256, requestRetry: 0.05, log: { line in log.update { $0.append(line) } }, now: { clock.value })
    }

    /// Moves the clock, then waits until `reads` waiting reads have each looked at the file and acted on it.
    private func advance(_ clock: TgLocked<Date>, _ seconds: TimeInterval, _ api: FakeTelegramApi, reads: Int = 1) async {
        clock.update { $0.addTimeInterval(seconds) }
        await looksAgain(api, reads: reads)
    }

    private func looksAgain(_ api: FakeTelegramApi, reads: Int = 1) async {
        let before = api.fileRequests
        #expect(await eventually { api.fileRequests >= before + 3 * reads })
    }

    @Test func aStalledDownloadIsRequestedAgainAndTheReadGoesOn() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.deliver(1, bytes: 300)
        let clock = TgLocked(Date()), log = TgLocked<[String]>([])
        let reader = reader(api, clock, log)
        #expect(try await reader.read(fileId: 1, position: 0, want: 300)?.count == 300)

        // TDLib stops here and never says so.
        let next = Task { try await reader.read(fileId: 1, position: 300, want: 100) }
        await looksAgain(api)
        await advance(clock, 9, api)
        #expect(api.calls == ["download:1@0+1024"], "a short pause is not a stall")
        clock.update { $0.addTimeInterval(2) }
        let expected = ["download:1@0+1024", "cancelDownload:1", "download:1@300+1024"]
        #expect(await eventually { api.calls == expected })
        #expect(api.calls == expected)
        api.deliver(1, bytes: 200)
        #expect(try await finish(next) == api.content[1]!.subdata(in: 300..<400))
        #expect(log.value.count == 1)
        #expect(log.value.first?.contains("stalled at 300") == true)
    }

    @Test func aSlowDownloadThatStillMovesIsLeftAlone() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.deliver(1, bytes: 10)
        let clock = TgLocked(Date())
        let reader = reader(api, clock)
        _ = try await reader.read(fileId: 1, position: 0, want: 10)
        let ahead = Task { try await reader.read(fileId: 1, position: 700, want: 10) }
        await looksAgain(api)
        for step in 1...6 {
            await advance(clock, 8, api)
            api.deliver(1, bytes: Int64(step * 100))
            await looksAgain(api)
        }
        #expect(api.calls == ["download:1@0+1024"])
        api.deliver(1, bytes: 800)
        #expect(try await finish(ahead)?.count == 10)
    }

    @Test func storedBytesThatCannotBeReadAreDroppedAndFetchedAgain() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.deliver(1, bytes: 500)
        api.failReadsRemaining = .max
        api.readFailure = TgError(code: 400, name: "Can't open file \"/videos/Private Title.mp4\"")
        let clock = TgLocked(Date()), log = TgLocked<[String]>([])
        let reader = reader(api, clock, log)
        let read = Task { try await reader.read(fileId: 1, position: 0, want: 10) }
        await looksAgain(api)
        clock.update { $0.addTimeInterval(11) }
        let expected = ["download:1@0+1024", "cancelDownload:1", "deleteLocalFile:1", "download:1@0+1024"]
        #expect(await eventually { api.calls == expected })
        #expect(api.calls == expected)
        api.failReadsRemaining = 0
        api.deliver(1, bytes: 500)
        #expect(try await finish(read)?.count == 10)
        #expect(log.value.first?.contains("read failed: error 400") == true)
        #expect(!log.value.joined().contains("Private Title"), "TDLib's message can quote a path")
    }

    @Test func aRefusedRequestIsMadeAgain() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.failDownloadsRemaining = 2
        let clock = TgLocked(Date()), log = TgLocked<[String]>([])
        let reader = reader(api, clock, log)
        let read = Task { try await reader.read(fileId: 1, position: 0, want: 10) }
        #expect(await eventually { api.calls.count == 3 })
        await looksAgain(api)
        #expect(api.calls == Array(repeating: "download:1@0+1024", count: 3), "asked until accepted, then left alone")
        api.deliver(1, bytes: 100)
        #expect(try await finish(read)?.count == 10)
        #expect(log.value.count == 2)
        #expect(log.value.first?.contains("refused file 1 at 0: 500 INTERNAL") == true)
    }

    @Test func aRequestThatKeepsBeingRefusedEndsAtTheTimeoutAndIsForgotten() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 4096)
        api.failDownloadsRemaining = .max
        let log = TgLocked<[String]>([])
        let reader = TelegramFileReader(api: api, window: 1024, refillAt: 256, timeout: 0.3, requestRetry: 60, log: { line in log.update { $0.append(line) } })
        #expect(try await reader.read(fileId: 1, position: 0, want: 10) == nil, "the wait ends with the read's own limit")
        #expect(log.value.last?.contains("gave nothing at 0") == true)
        api.failDownloadsRemaining = 0
        api.calls = []
        api.updateFile(1) { $0.downloadedPrefixSize = 100 }
        #expect(try await reader.read(fileId: 1, position: 0, want: 10)?.count == 10)
        #expect(api.calls == ["download:1@0+1024"], "the next read does not believe a download is running")
    }

    @Test func anAbandonedReadNeverTakesTheWindowFromTheNewestOne() async throws {
        let api = FakeTelegramApi()
        api.addFile(1, size: 8192)
        let clock = TgLocked(Date())
        let reader = reader(api, clock)
        let abandoned = Task { try await reader.read(fileId: 1, position: 700, want: 10) }
        #expect(await eventually { api.calls == ["download:1@700+1024"] })
        let newest = Task { try await reader.read(fileId: 1, position: 5000, want: 10) }
        var expected = ["download:1@700+1024", "download:1@5000+1024"]
        #expect(await eventually { api.calls == expected })
        await looksAgain(api, reads: 2)
        #expect(api.calls == expected, "the window stays with the newest read")

        await advance(clock, 11, api, reads: 2)
        expected += ["cancelDownload:1", "download:1@5000+1024"]
        #expect(api.calls == expected, "only the newest read asks again")
        api.deliver(1, bytes: 100)
        #expect(try await finish(newest)?.count == 10)

        // Between two reads of the active connection the abandoned one still has no say.
        await advance(clock, 11, api)
        await advance(clock, 11, api)
        #expect(api.calls == expected)
        abandoned.cancel()
        _ = try? await abandoned.value
    }

    @Test func releaseCancelsAndDeletesTheLocalCopy() async {
        let api = FakeTelegramApi()
        api.addFile(7, size: 10)
        await TelegramFileReader(api: api).release(7)
        #expect(api.calls == ["cancelDownload:7", "deleteLocalFile:7"])
    }

    @Test func availableBytesOnlyCountTheContiguousPrefixOfTheWindow() {
        let f = TgFile(id: 1, size: 10 * mb, uniqueId: "u", downloadOffset: 2 * mb, downloadedPrefixSize: mb, downloadedSize: 5 * mb, completed: false)
        #expect(TelegramFileReader.availableAt(f, position: 0) == 0)
        #expect(TelegramFileReader.availableAt(f, position: 2 * mb) == mb)
        #expect(TelegramFileReader.availableAt(f, position: 3 * mb - 1) == 1)
        #expect(TelegramFileReader.availableAt(f, position: 3 * mb) == 0)
    }
}
