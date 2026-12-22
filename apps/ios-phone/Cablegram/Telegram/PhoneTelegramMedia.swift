import CablegramCore
import Foundation

/// The household's hidden and deleted Telegram sources, as the control plane lists them. Refreshed at most once a minute; a failed refresh
/// keeps the last list. Until it has been loaded once, `contains` is nil and nothing is served: serving nothing is safer than serving a
/// video the owner hid, and the TV hears "try again" rather than "gone" (#252).
actor RemovedTelegramSources {
    private let client: @Sendable () -> CatalogClient
    private let token: @Sendable () -> String?
    private var keys: Set<String>?
    private var loadedAt = Date.distantPast

    init(client: @escaping @Sendable () -> CatalogClient, token: @escaping @Sendable () -> String?) { self.client = client; self.token = token }

    func contains(_ stableSourceKey: String) async -> Bool? {
        if keys == nil || Date().timeIntervalSince(loadedAt) > 60, let token = token(), let latest = await client().telegramTombstones(token: token) {
            keys = Set(latest.map(\.stableSourceKey))
            loadedAt = Date()
        }
        return keys?.contains(stableSourceKey)
    }
}

/// Serves Telegram titles from this phone's own session, for TVs that must not hold one (temporary TVs). Only the household's library
/// channel is read. The window reader keeps at most a small part of the file on the phone, and it is dropped a minute after the last request.
final class PhoneTelegramMedia: TelegramMedia, @unchecked Sendable {
    private let removed: RemovedTelegramSources
    private let chatId: @Sendable () async -> Int64?
    private let window: Int64
    private let refillAt: Int64
    private let lock = NSLock()
    private var known: [String: TelegramFileRef] = [:]
    private var lastUsed: [Int: Date] = [:]
    private var releaseTask: Task<Void, Never>?
    private var reader: TelegramFileReader?
    /// The session everything cached here belongs to; TDLib file ids mean nothing in another client's database.
    private var cachedFor: ObjectIdentifier?

    private static let idleRelease: TimeInterval = 60

    init(removed: RemovedTelegramSources, chatId: @escaping @Sendable () async -> Int64?, window: Int64 = 48 * TelegramFileReader.mb, refillAt: Int64 = 16 * TelegramFileReader.mb) {
        self.removed = removed; self.chatId = chatId; self.window = window; self.refillAt = refillAt
    }

    private func dropCachesIfSessionChanged() async {
        let now = await MainActor.run { PhoneTelegram.sessionIdentity }
        lock.withLock {
            guard cachedFor != now else { return }
            cachedFor = now
            known = [:]; lastUsed = [:]; reader = nil
        }
    }

    var signedOut: Bool {
        get async {
            guard await MainActor.run(body: { PhoneTelegram.wasLinked }) else { return true }
            let session = await MainActor.run { PhoneTelegram.session() }
            switch await MainActor.run(body: { session.state }) {
            case .starting, .ready: return false
            default: return true
            }
        }
    }

    func resolve(uniqueId: String) async -> TelegramFileRef? {
        if case let .found(file) = await lookup(uniqueId: uniqueId) { return file }
        return nil
    }

    func lookup(uniqueId: String) async -> TelegramLookup {
        guard await MainActor.run(body: { PhoneTelegram.wasLinked }) else { return .notFound }
        await dropCachesIfSessionChanged()
        guard let isRemoved = await removed.contains("tgfile:\(uniqueId)") else { return .unavailable }
        if isRemoved { return .notFound }
        let session = await MainActor.run { PhoneTelegram.session() }
        // A phone woken by the TV's request may still be starting Telegram; stop waiting once it asks for a sign-in.
        guard let settled = await session.first(timeout: 20, where: { if case .starting = $0 { false } else { true } }) else { return .unavailable }
        // Any other state is a sign-in the user has to do: the router sees `signedOut` and says so.
        guard case .ready = settled else { return .notFound }
        if let hit = lock.withLock({ known[uniqueId] }) { return .found(hit) }
        guard let channel = await chatId() else { return .unavailable }
        let api = session.api
        do {
            try await TelegramLibrarySync.forEachVideo(api, channel) { [self] video in
                lock.withLock { known[video.file.uniqueId] = TelegramFileRef(fileId: video.file.id, size: video.file.size, mime: video.mimeType.isEmpty ? "video/mp4" : video.mimeType) }
                return video.file.uniqueId == uniqueId
            }
        } catch {
            return .unavailable
        }
        return lock.withLock { known[uniqueId] }.map { .found($0) } ?? .notFound
    }

    func read(fileId: Int, position: Int64, want: Int) async -> Data? {
        await dropCachesIfSessionChanged()
        touch(fileId)
        let reader = await readerForSession()
        return try? await reader.read(fileId: fileId, position: position, want: want)
    }

    func release(fileId: Int) {
        lock.withLock { _ = lastUsed.removeValue(forKey: fileId) }
        Task { await readerForSession().release(fileId) }
    }

    private func readerForSession() async -> TelegramFileReader {
        if let existing = lock.withLock({ reader }) { return existing }
        let api = await MainActor.run { PhoneTelegram.session().api }
        return lock.withLock {
            if let existing = reader { return existing }
            let created = TelegramFileReader(api: api, window: window, refillAt: refillAt)
            reader = created
            return created
        }
    }

    /// Each file's window is dropped a minute after its own last read, not when another file is read.
    private func touch(_ fileId: Int) {
        let start: Bool = lock.withLock {
            lastUsed[fileId] = Date()
            guard releaseTask == nil else { return false }
            releaseTask = Task {}   // placeholder replaced below
            return true
        }
        guard start else { return }
        let task = Task { [self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                let stale: [Int] = lock.withLock {
                    let now = Date()
                    let ids = lastUsed.filter { now.timeIntervalSince($0.value) >= Self.idleRelease }.map(\.key)
                    ids.forEach { lastUsed[$0] = nil }
                    return ids
                }
                for id in stale { await readerForSession().release(id) }
                let done = lock.withLock { () -> Bool in if lastUsed.isEmpty { releaseTask = nil; return true }; return false }
                if done { return }
            }
        }
        lock.withLock { releaseTask = task }
    }
}
