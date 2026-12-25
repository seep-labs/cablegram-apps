import Foundation

// Port of `TelegramFileReader.kt`.

/// Random-access reads of Telegram files for a local HTTP Range server.
///
/// TDLib, left alone, downloads a whole file as fast as it can: on a Chromecast that filled the storage and froze playback. So only a
/// window ahead of the reader is requested, it moves with the reader, and once more than `maxStored` bytes of a file are on disk the
/// local copy is dropped and the window restarts at the reader's position.
public final class TelegramFileReader: @unchecked Sendable {
    public static let mb: Int64 = 1024 * 1024

    private let api: any TelegramApi
    private let window: Int64
    private let refillAt: Int64
    private let maxStored: Int64
    private let timeout: TimeInterval
    private let stallAfter: TimeInterval
    private let requestRetry: TimeInterval
    private let log: (@Sendable (String) -> Void)?
    private let now: @Sendable () -> Date
    private let lock = NSLock()
    private var windowStart: [Int: Int64] = [:]
    private var newestRead: [Int: UInt64] = [:]
    private var reads: UInt64 = 0
    private var served: Int64 = 0

    /// `log` hears why a stream waited or gave up. Lines hold sizes, positions and error codes, never titles, links, paths or account ids.
    public init(api: any TelegramApi, window: Int64 = 48 * TelegramFileReader.mb, refillAt: Int64 = 16 * TelegramFileReader.mb,
                maxStored: Int64 = 256 * TelegramFileReader.mb, timeout: TimeInterval = 60, stallAfter: TimeInterval = 10,
                requestRetry: TimeInterval = 2, log: (@Sendable (String) -> Void)? = nil, now: @escaping @Sendable () -> Date = { Date() }) {
        self.api = api; self.window = window; self.refillAt = refillAt; self.maxStored = maxStored; self.timeout = timeout
        self.stallAfter = stallAfter; self.requestRetry = requestRetry; self.log = log; self.now = now
    }

    public var bytesServed: Int64 { lock.withLock { served } }

    /// Up to `want` bytes of `fileId` at `position`, waiting for Telegram to deliver them. Nil if nothing arrives within the timeout.
    ///
    /// A download can stop without an error reaching this reader, and nothing restarts it. So when nothing about the file changes for
    /// `stallAfter`, the window is requested again from `position`.
    public func read(fileId: Int, position: Int64, want: Int) async throws -> Data? {
        let deadline = now().addingTimeInterval(timeout)
        // Every read may move the window once, when it starts. After that only the newest one asks again: a read left over from a
        // closed connection must not pull the window away from the active one.
        let id = lock.withLock { () -> UInt64 in reads += 1; newestRead[fileId] = reads; return reads }
        defer { lock.withLock { if newestRead[fileId] == id { newestRead[fileId] = nil } } }
        var first = true
        var seen: TgFile?
        var seenAt = now()
        var readError: TgError?
        while now() < deadline {
            try Task.checkCancellation()
            if first || isNewest(id, fileId) {
                first = false
                guard try await ensureWindow(fileId, position) else {
                    try await waitToRequestAgain(until: deadline)
                    continue
                }
            }
            let file = try await api.file(fileId)
            let available = Self.availableAt(file, position: position)
            if file != seen {
                seen = file
                seenAt = now()
            } else if now().timeIntervalSince(seenAt) >= stallAfter, isNewest(id, fileId) {
                log?("Telegram file \(fileId) stalled at \(position), asking again: \(describe(file))\(readError.map { ", read failed: \(Self.describe($0))" } ?? "")")
                // Bytes TDLib reports but cannot read are of no use: start over without them.
                let requested = try await restart(fileId, position, read: id, drop: available > 0)
                readError = nil
                seen = nil
                if !requested { try await waitToRequestAgain(until: deadline) }
                continue
            }
            if available > 0 {
                let count = min(Int64(want), available)
                do {
                    let bytes = try await api.readPart(fileId: fileId, offset: position, count: count)
                    if !bytes.isEmpty { lock.withLock { served += Int64(bytes.count) }; return bytes }
                } catch let error as TgError {
                    // The window can move between the check and the read; look again shortly.
                    readError = error
                    try await Task.sleep(nanoseconds: 250_000_000)
                    continue
                }
            }
            await waitForUpdate(fileId, seconds: 0.5)
        }
        log?("Telegram file \(fileId) gave nothing at \(position) for \(Int(timeout))s\(isNewest(id, fileId) ? "" : " (a newer read has the window)"): "
            + (seen.map(describe) ?? "connection \(api.connection.rawValue)"))
        return nil
    }

    /// Drops what is stored for `fileId` (playback stopped).
    public func release(_ fileId: Int) async {
        lock.withLock { _ = windowStart.removeValue(forKey: fileId) }
        try? await api.cancelDownload(fileId)
        try? await api.deleteLocalFile(fileId)
    }

    private func waitForUpdate(_ fileId: Int, seconds: Double) async {
        let updates = api.fileUpdates
        _ = try? await withTimeout(seconds: seconds) { () -> Bool in
            for await file in updates where file.id == fileId { return true }
            return false
        }
    }

    private func isNewest(_ read: UInt64, _ fileId: Int) -> Bool { lock.withLock { newestRead[fileId] == read } }

    private func waitToRequestAgain(until deadline: Date) async throws {
        let seconds = min(requestRetry, max(0, deadline.timeIntervalSince(now())))
        try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
    }

    /// False when Telegram refused the request; the next call asks again.
    private func ensureWindow(_ fileId: Int, _ position: Int64) async throws -> Bool {
        let start = lock.withLock { windowStart[fileId] }
        guard needsMove(start: start, position: position) else { return true }
        let file = try await api.file(fileId)
        if file.downloadedSize > maxStored {
            try? await api.cancelDownload(fileId)
            try? await api.deleteLocalFile(fileId)
        }
        return try await request(fileId, position)
    }

    /// Cancelled first, so that TDLib starts afresh even if it still counts the old download as running.
    private func restart(_ fileId: Int, _ position: Int64, read: UInt64, drop: Bool) async throws -> Bool {
        // Forgotten first: a newer read that starts meanwhile then requests its own window.
        lock.withLock { _ = windowStart.removeValue(forKey: fileId) }
        try? await api.cancelDownload(fileId)
        if drop { try? await api.deleteLocalFile(fileId) }
        guard isNewest(read, fileId) else { return true }
        return try await request(fileId, position)
    }

    private func request(_ fileId: Int, _ position: Int64) async throws -> Bool {
        lock.withLock { windowStart[fileId] = position }
        do {
            try await api.download(fileId: fileId, offset: position, limit: window)
            return true
        } catch {
            // Forget the window, or later reads would wait for a download that never started.
            lock.withLock { if windowStart[fileId] == position { windowStart[fileId] = nil } }
            guard let refusal = error as? TgError else { throw error }
            log?("Telegram refused file \(fileId) at \(position): \(Self.describe(refusal)), connection \(api.connection.rawValue)")
            return false
        }
    }

    private func describe(_ file: TgFile) -> String {
        let start = lock.withLock { windowStart[file.id] }
        return "window \(start.map(String.init) ?? "none"), offset \(file.downloadOffset), ready \(file.downloadedPrefixSize), "
            + "stored \(file.downloadedSize), completed \(file.completed), connection \(api.connection.rawValue)"
    }

    /// TDLib's own messages can quote a local path, and with it the video's title. Only server constants such as `FLOOD_WAIT_5` are kept.
    private static func describe(_ error: TgError) -> String {
        let constant = !error.name.isEmpty && error.name.utf8.allSatisfy { (65...90).contains($0) || (48...57).contains($0) || $0 == 95 }
        return constant ? "\(error.code) \(error.name)" : "error \(error.code)"
    }

    func needsMove(start: Int64?, position: Int64) -> Bool {
        guard let start else { return true }
        return position < start || position > start + window - refillAt
    }

    /// Bytes readable at `position` from what TDLib has contiguously downloaded.
    public static func availableAt(_ file: TgFile, position: Int64) -> Int64 {
        let start = file.downloadOffset
        let end = start + file.downloadedPrefixSize
        return position >= start && position < end ? end - position : 0
    }
}

/// A parsed HTTP `Range` header against a Telegram file of `size` bytes. Single ranges only (what players send); anything malformed is
/// served as the full file. (Not the library server's strict `ByteRange`, which answers 416 to a malformed range.)
public enum TelegramByteRange: Equatable, Sendable {
    case full(size: Int64)
    case partial(start: Int64, end: Int64, size: Int64)
    case unsatisfiable(size: Int64)

    public var length: Int64 { if case let .partial(start, end, _) = self { return end - start + 1 }; return 0 }
    public var contentRange: String? {
        switch self {
        case let .partial(start, end, size): "bytes \(start)-\(end)/\(size)"
        case let .unsatisfiable(size): "bytes */\(size)"
        case .full: nil
        }
    }

    public static func parse(_ header: String?, size: Int64) -> TelegramByteRange {
        guard let header, header.hasPrefix("bytes="), size > 0 else { return .full(size: size) }
        let spec = String(header.dropFirst(6)).split(separator: ",", omittingEmptySubsequences: false).first.map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
        // As Kotlin's substringBefore/After: with no dash the whole spec is the start ("bytes=500" is 500 to the end).
        let dash = spec.firstIndex(of: "-")
        let first = Int64((dash.map { String(spec[..<$0]) } ?? spec).trimmingCharacters(in: .whitespaces))
        let last = dash.flatMap { Int64(spec[spec.index(after: $0)...].trimmingCharacters(in: .whitespaces)) }
        if let first, first >= size { return .unsatisfiable(size: size) }
        if let first {
            let end = min(last ?? (size - 1), size - 1)
            return first <= end ? .partial(start: first, end: end, size: size) : .unsatisfiable(size: size)
        }
        if let last, last > 0 { return .partial(start: max(0, size - last), end: size - 1, size: size) }
        return .full(size: size)
    }
}
