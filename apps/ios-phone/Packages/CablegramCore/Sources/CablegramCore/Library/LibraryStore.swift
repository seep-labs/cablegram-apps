import Foundation

/// A video file found on the phone (Android `DeviceVideo`); on iOS `uri` is a bookmark or asset identifier.
public struct DeviceVideo: Sendable, Equatable {
    public var uri: String
    public var name: String
    public var size: Int64
    public init(uri: String, name: String, size: Int64) {
        self.uri = uri
        self.name = name
        self.size = size
    }
}

public func isoTimestamp(_ date: Date = Date()) -> String {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return formatter.string(from: date)
}

/// The phone's library on disk (Android `LibraryStore`): one JSON index written atomically, plus `videos/`, `posters/`
/// and `cloud/` folders. Paths stored in items (`posterPath`) are relative to `root`, because the app container's
/// absolute path changes between installs and updates on iOS. Importing files (copy, probe, index) arrives with phase 4.
public final class LibraryStore: @unchecked Sendable {
    public let root: URL
    private let lock = NSRecursiveLock()
    private let fm = FileManager.default
    /// Called after every write to the index, so screens can redraw when a background transfer finishes (CAB-51).
    private var writeHandler: (@Sendable () -> Void)?
    private let handlerLock = NSLock()
    public var onWrite: (@Sendable () -> Void)? {
        get { handlerLock.withLock { writeHandler } }
        set { handlerLock.withLock { writeHandler = newValue } }
    }

    public init(root: URL) {
        self.root = root
        for folder in ["", "videos", "posters", "cloud"] {
            try? fm.createDirectory(at: root.appendingPathComponent(folder), withIntermediateDirectories: true)
        }
        // Copied videos are copies of what the person already has in Photos or Files: they stay out of iCloud backups (multi-GB).
        for folder in ["videos", "cloud"] {
            var url = root.appendingPathComponent(folder, isDirectory: true)
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? url.setResourceValues(values)
        }
    }

    public var videosDir: URL { root.appendingPathComponent("videos", isDirectory: true) }
    public var postersDir: URL { root.appendingPathComponent("posters", isDirectory: true) }
    public var cloudDir: URL { root.appendingPathComponent("cloud", isDirectory: true) }
    private var indexFile: URL { root.appendingPathComponent("index.json") }

    private func locked<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock(); defer { lock.unlock() }
        return try body()
    }

    // MARK: Reading

    /// False while the index file exists but cannot be read or understood. Then nothing is written over it and no video is swept:
    /// treating it as an empty library would delete the person's copied videos (Android throws instead of returning empty).
    public private(set) var indexTrusted = true

    public func snapshot() -> LibraryFile {
        locked {
            let data: Data
            do { data = try Data(contentsOf: indexFile) } catch {
                // No file is a new library; a file that cannot be read (before first unlock, a disk error) is not.
                indexTrusted = !fm.fileExists(atPath: indexFile.path)
                return LibraryFile()
            }
            if let file = try? JSONDecoder().decode(LibraryFile.self, from: data) { indexTrusted = true; return file }
            // Keep the unreadable file for support; the library starts empty and stays protected from the sweep.
            indexTrusted = false
            let aside = root.appendingPathComponent("index.unreadable-\(Int(Date().timeIntervalSince1970)).json")
            if !fm.fileExists(atPath: aside.path) { try? fm.copyItem(at: indexFile, to: aside) }
            return LibraryFile()
        }
    }

    public func list() -> [LibraryItem] { snapshot().items }
    public func collections() -> [UserCollection] { snapshot().collections }
    public func folders() -> [IndexedFolder] { snapshot().folders }
    public func get(_ id: String) -> LibraryItem? { list().first { $0.id == id } }
    public func dismissedRemoteIds() -> Set<String> { Set(snapshot().dismissedRemoteIds) }
    public func promptedTelegramIds() -> Set<String> { Set(snapshot().promptedTelegramIds) }

    /// Catalog ids and file names come from a server: only plain ids are accepted, and a stored name can never leave its folder.
    public static func isSafeId(_ id: String) -> Bool { id.range(of: #"^[A-Za-z0-9_-]{1,200}$"#, options: .regularExpression) != nil }
    static func safeFileName(_ name: String) -> String {
        let flat = name.replacingOccurrences(of: "/", with: "_")
        return flat == "." || flat == ".." || flat.isEmpty ? "_" : flat
    }

    public func videoFile(_ item: LibraryItem) -> URL { videosDir.appendingPathComponent(Self.safeFileName(item.fileName)) }
    public func cloudFile(_ item: LibraryItem) -> URL { cloudDir.appendingPathComponent(Self.safeFileName(item.fileName)) }

    /// The poster file if it exists on disk.
    public func posterFile(_ item: LibraryItem) -> URL? {
        guard let path = item.posterPath, !path.isEmpty else { return nil }
        // Staged editor covers are absolute cache paths; library covers are relative to the library root.
        let url = path.hasPrefix("/") ? URL(fileURLWithPath: path) : root.appendingPathComponent(path)
        return fm.fileExists(atPath: url.path) ? url : nil
    }

    public func hasLocalBytes(_ item: LibraryItem) -> Bool { fm.fileExists(atPath: videoFile(item).path) }
    public func hasCloudBytes(_ item: LibraryItem) -> Bool { fm.fileExists(atPath: cloudFile(item).path) }

    // MARK: Writing

    private var importingIds = Set<String>()

    func markImporting(_ id: String, _ on: Bool) { locked { if on { importingIds.insert(id) } else { importingIds.remove(id) } } }
    func isImporting(_ id: String) -> Bool { locked { importingIds.contains(id) } }
    /// Stored names of the files being copied in right now (`<id>.<ext>`), which a sweep must not touch.
    func importingNames() -> Set<String> { locked { Set(snapshot().pendingSharedImports.filter { importingIds.contains($0.id) }.map { p in "\(p.id).\(fileExtension(of: p.displayName, fallback: "mp4"))" }) } }
    func writeSnapshot(_ file: LibraryFile) { save(file) }

    /// Writes the index; false when it could not (the previous file is then still intact).
    @discardableResult
    private func save(_ file: LibraryFile) -> Bool {
        let written: Bool = locked {
            // An index that could not be read is never overwritten with what was built from nothing.
            if !indexTrusted && fm.fileExists(atPath: indexFile.path) { return false }
            guard let data = try? JSONEncoder().encode(file), (try? data.write(to: indexFile, options: .atomic)) != nil else { return false }
            indexTrusted = true
            return true
        }
        if written { onWrite?() }
        return written
    }

    public func update(_ item: LibraryItem) {
        locked {
            var file = snapshot()
            file.items = file.items.map { $0.id == item.id ? item : $0 }
            save(file)
        }
    }

    public func updateItem(_ id: String, _ transform: (LibraryItem) -> LibraryItem) {
        locked {
            var file = snapshot()
            file.items = file.items.map { $0.id == id ? transform($0) : $0 }
            save(file)
        }
    }

    /// Adds a new item to the index (used by imports, restores and Telegram registration).
    public func add(_ item: LibraryItem) {
        locked {
            var file = snapshot()
            file.items.append(item)
            save(file)
        }
    }

    // MARK: Households

    /// Binds the library to the signed-in account. Another account's library is set aside (never merged or synced into
    /// this one) and brought back when that account signs in. Returns true when a different library was set aside.
    @discardableResult
    public func bindHousehold(_ householdId: String) -> Bool {
        locked {
            let current = snapshot()
            if current.householdId == householdId { return false }
            guard let previous = current.householdId else {
                var bound = current
                bound.householdId = householdId
                save(bound)
                return false
            }
            // The other account's library must be safely set aside before this one replaces it; if it cannot be (disk full), keep it.
            guard let stashed = try? JSONEncoder().encode(current), (try? stashed.write(to: root.appendingPathComponent("index-\(previous).json"), options: .atomic)) != nil else { return false }
            let stash = root.appendingPathComponent("index-\(householdId).json")
            var next = (try? Data(contentsOf: stash)).flatMap { try? JSONDecoder().decode(LibraryFile.self, from: $0) }
                ?? LibraryFile(householdId: householdId)
            next.householdId = householdId
            save(next)
            try? fm.removeItem(at: stash)
            return !current.items.isEmpty
        }
    }

    /// The account was deleted: nothing tied to it may stay or sync into a later account. Videos that are files on this
    /// phone stay (they are the person's own); titles that only existed because of the account and its bookkeeping go.
    public func forgetHousehold() {
        locked {
            var file = snapshot()
            let previous = file.householdId
            file.householdId = nil
            file.dismissedRemoteIds = []
            file.promptedTelegramIds = []
            file.items = file.items.filter { !$0.householdOnly && $0.sourceKind != "telegram" && $0.sourceKind != "web" }.map { var i = $0; i.telegramCopy = false; return i }
            save(file)
            if let previous { try? fm.removeItem(at: root.appendingPathComponent("index-\(previous).json")) }
        }
    }

    // MARK: Household catalog

    /// A household title without a file on this phone (restored after a reinstall / on a new phone).
    @discardableResult
    public func restoreFromHousehold(_ remote: RemoteCatalogItem, source: RemoteCatalogSource) -> LibraryItem {
        locked {
            if let existing = get(remote.id) { return existing }
            let name = nonBlank(source.originFilename) ?? remote.title ?? "Video"
            let ext = fileExtension(of: name, fallback: "mp4")
            let item = LibraryItem(
                id: remote.id,
                title: nonBlank(remote.title) ?? (name.contains(".") ? String(name[..<name.lastIndex(of: ".")!]) : name),
                filename: name,
                fileName: "\(remote.id).\(ext)",
                durationSeconds: remote.durationSeconds,
                genres: remote.genres,
                year: remote.year,
                overview: remote.overview,
                posterUrl: remote.posterUrl,
                mediaType: remote.mediaType ?? "movie",
                importedAt: isoTimestamp(),
                copied: false,
                sourceAvailable: false,
                storageState: storageLocal,
                fingerprint: source.sourceFingerprint,
                tmdbId: remote.tmdbId,
                seasonNumber: remote.seasonNumber,
                episodeNumber: remote.episodeNumber,
                isPrivate: source.isPrivate,
                householdOnly: true,
                userMetadataFields: Set(remote.userMetadataFields.map { $0 == "media_type" ? "mediaType" : $0 }),
                catalogItemId: remote.id,
                metadataRevision: remote.metadataRevision,
                artworkOrigin: remote.posterUrl == nil ? artworkPlaceholder : artworkCatalog
            )
            add(item)
            return item
        }
    }

    /// A household title that exists only as a web link (the reviewer's sample films): listed on the phone, played by the
    /// TV from its link. Adding web links stays off (CAB-80); this only lists titles the server already holds.
    @discardableResult
    public func registerWeb(_ remote: RemoteCatalogItem, canonicalUrl: String) -> LibraryItem {
        locked {
            if let existing = get(remote.id) { return existing }
            let item = LibraryItem(
                id: remote.id,
                title: nonBlank(remote.title) ?? "Video",
                filename: canonicalUrl,
                fileName: remote.id,
                durationSeconds: remote.durationSeconds,
                overview: remote.overview,
                posterUrl: remote.posterUrl,
                mediaType: "movie",
                importedAt: isoTimestamp(),
                sourceKind: "web",
                canonicalUrl: canonicalUrl,
                copied: false,
                sourceAvailable: true,
                storageState: storageLocal,
                catalogItemId: remote.id,
                artworkOrigin: remote.posterUrl == nil ? artworkPlaceholder : artworkCatalog
            )
            add(item)
            return item
        }
    }

    /// A video in the household's Telegram channel: listed on the phone, played by the TV from Telegram.
    @discardableResult
    public func registerTelegram(_ remote: RemoteCatalogItem, source: RemoteCatalogSource) -> LibraryItem {
        locked {
            let name = nonBlank(source.originFilename) ?? remote.title ?? "Video"
            let existing = get(remote.id)
            var item = existing ?? LibraryItem(
                id: remote.id,
                title: name.contains(".") ? String(name[..<name.lastIndex(of: ".")!]) : name,
                filename: name,
                fileName: remote.id,
                importedAt: isoTimestamp(),
                sourceKind: "telegram",
                copied: false,
                storageState: storageCloud,
                householdOnly: false,
                artworkOrigin: remote.posterUrl == nil ? artworkPlaceholder : artworkCatalog
            )
            item.durationSeconds = remote.durationSeconds ?? existing?.durationSeconds
            item.genres = remote.genres
            item.tmdbId = remote.tmdbId
            item.seasonNumber = remote.seasonNumber
            item.episodeNumber = remote.episodeNumber
            item.channelTmdb = remote.channelTmdb
            item.channelPosterMessageId = remote.channelPoster?.messageId
            item.posterUrl = remote.posterUrl ?? existing?.posterUrl
            item.sourceAvailable = source.availability != "unavailable"
            item.telegramFileKey = source.stableSourceKey.flatMap { $0.hasPrefix("tgfile:") ? $0 : nil } ?? existing?.telegramFileKey
            let merged = mergeManualMetadata(item, remote: remote)
            if existing == nil { add(merged) } else { update(merged) }
            return merged
        }
    }

    public func markTelegramPrompted(_ id: String) {
        locked {
            var file = snapshot()
            if !file.promptedTelegramIds.contains(id) {
                file.promptedTelegramIds.append(id)
                save(file)
            }
        }
    }

    /// Telegram titles that left the household catalog (hidden or deleted on another device) leave this list too.
    public func pruneTelegram(remoteIds: Set<String>) {
        locked {
            var file = snapshot()
            let kept = file.items.filter { !($0.sourceKind == "telegram" && !remoteIds.contains($0.id)) }
            if kept.count != file.items.count {
                file.items = kept
                save(file)
            }
        }
    }

    /// Points a restored title at the matching file found on this phone.
    @discardableResult
    public func relink(_ id: String, video: DeviceVideo) -> LibraryItem? {
        locked {
            guard var item = get(id) else { return nil }
            item.sourceUri = video.uri
            item.filename = video.name
            item.fileSizeBytes = video.size
            item.sourceAvailable = true
            item.householdOnly = false
            update(item)
            return item
        }
    }

    // MARK: Removing

    /// Removes a title from the list. A removed household title must not come back on the next sync.
    public func removeFromLibrary(_ id: String) {
        locked {
            var file = snapshot()
            let restored = file.items.first { $0.id == id }?.householdOnly == true
            file.items.removeAll { $0.id == id }
            if restored && !file.dismissedRemoteIds.contains(id) { file.dismissedRemoteIds.append(id) }
            save(file)
        }
    }

    /// Puts titles back after "Remove from library" was undone, including household titles dismissed by it.
    public func restoreRemoved(_ removed: [LibraryItem]) {
        locked {
            var file = snapshot()
            let present = Set(file.items.map(\.id))
            file.items.append(contentsOf: removed.filter { !present.contains($0.id) })
            let ids = Set(removed.map(\.id))
            file.dismissedRemoteIds.removeAll { ids.contains($0) }
            save(file)
        }
    }

    /// Drops a restored placeholder that a re-imported file now represents (not a dismissal).
    public func dropPlaceholder(_ id: String) {
        locked {
            var file = snapshot()
            guard file.items.first(where: { $0.id == id })?.householdOnly == true else { return }
            file.items.removeAll { $0.id == id }
            save(file)
        }
    }

    public func deleteFile(_ id: String) {
        locked {
            guard let item = get(id) else { return }
            try? fm.removeItem(at: videoFile(item))
            try? fm.removeItem(at: cloudFile(item))
            if let poster = posterFile(item) { try? fm.removeItem(at: poster) }
            var file = snapshot()
            file.items.removeAll { $0.id == id }
            save(file)
        }
    }

    /// The enhanced file (one video and one audio track) replaces the title's video; the original is deleted.
    public func markEnhanced(_ id: String, newFile: URL) {
        guard let item = get(id) else { return }
        let target = videoFile(item)
        try? fm.removeItem(at: target)
        if newFile.standardizedFileURL != target.standardizedFileURL { try? fm.copyItem(at: newFile, to: target) }
        let size = (try? fm.attributesOfItem(atPath: target.path)[.size] as? Int64) ?? nil
        updateItem(id) { var changed = $0; changed.enhanced = true; changed.fileSizeBytes = size ?? $0.fileSizeBytes; changed.copied = true; return changed }
    }

    /// Frees the phone copy once a verified copy exists elsewhere (see `canRemoveLocalCopy`).
    @discardableResult
    public func removeLocalCopy(_ id: String) -> LibraryItem? {
        locked {
            guard var item = get(id) else { return nil }
            if !canRemoveLocalCopy(item) { return item }
            try? fm.removeItem(at: videoFile(item))
            item.copied = false
            item.storageState = storageCloud
            update(item)
            return item
        }
    }

    // MARK: Collections and folders

    @discardableResult
    public func addCollection(_ name: String) -> UserCollection {
        locked {
            let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
            var file = snapshot()
            // The name is unique, ignoring case: asking for one that exists gives that collection.
            if let existing = file.collections.first(where: { $0.name.caseInsensitiveCompare(clean) == .orderedSame }) { return existing }
            let collection = UserCollection(id: UUID().uuidString.lowercased(), name: clean)
            file.collections.append(collection)
            save(file)
            return collection
        }
    }

    /// A synced collection is remembered for the server to delete; its titles stay and only lose the collection.
    public func deleteCollection(_ id: String) {
        locked {
            var file = snapshot()
            let wasSynced = file.collections.first { $0.id == id }?.synced == true
            file.items = file.items.map { var i = $0; i.collectionIds.removeAll { $0 == id }; return i }
            file.collections.removeAll { $0.id == id }
            if wasSynced && !file.pendingCollectionDeletes.contains(id) { file.pendingCollectionDeletes.append(id) }
            save(file)
        }
    }

    /// The new name is sent to the server by the next sync; the name stays unique here too, ignoring case.
    @discardableResult
    public func renameCollection(_ id: String, name: String) -> Bool {
        locked {
            let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
            var file = snapshot()
            guard let index = file.collections.firstIndex(where: { $0.id == id }) else { return false }
            if clean.isEmpty || file.collections.contains(where: { $0.id != id && $0.name.caseInsensitiveCompare(clean) == .orderedSame }) { return false }
            if file.collections[index].name == clean { return true }
            file.collections[index].name = clean
            file.collections[index].dirty = file.collections[index].synced
            save(file)
            return true
        }
    }

    public func setItemCollections(_ itemId: String, collectionIds: [String]) {
        locked {
            guard var item = get(itemId) else { return }
            var seen = Set<String>()
            item.collectionIds = collectionIds.filter { seen.insert($0).inserted }
            // Edited here: the server hears about it with the next sync.
            item.collectionsPending = true
            update(item)
        }
    }

    public func collectionsState() -> CollectionsState {
        locked {
            let file = snapshot()
            return CollectionsState(collections: file.collections, pendingDeletes: file.pendingCollectionDeletes,
                                    members: file.items.map { MemberState(itemId: $0.id, serverItemId: $0.catalogItemId ?? $0.id, collectionIds: $0.collectionIds, pending: $0.collectionsPending) })
        }
    }

    /// Writes the result of `syncCollections` back. A part that changed here while the sync ran is skipped and redone by the next sync,
    /// which is safe because every step of it can be repeated.
    public func applyCollectionsState(base: CollectionsState, result: CollectionsState) {
        locked {
            var file = snapshot()
            let before = Dictionary(base.members.map { ($0.itemId, $0) }, uniquingKeysWith: { first, _ in first })
            let after = Dictionary(result.members.map { ($0.itemId, $0) }, uniquingKeysWith: { first, _ in first })
            file.items = file.items.map { item in
                guard let old = before[item.id], let new = after[item.id] else { return item }
                guard item.collectionIds == old.collectionIds, item.collectionsPending == old.pending else { return item }
                var item = item
                item.collectionIds = new.collectionIds
                item.collectionsPending = new.pending
                return item
            }
            if file.collections == base.collections && file.pendingCollectionDeletes == base.pendingDeletes {
                file.collections = result.collections
                file.pendingCollectionDeletes = result.pendingDeletes
            }
            save(file)
        }
    }

    public func rememberFolder(uri: String, name: String, volumeId: String? = nil) {
        locked {
            var file = snapshot()
            file.folders.removeAll { $0.uri == uri || (volumeId != nil && $0.volumeId == volumeId) }
            file.folders.append(IndexedFolder(uri: uri, name: name, volumeId: volumeId))
            save(file)
        }
    }

    public func forgetFolder(_ uri: String) {
        locked {
            var file = snapshot()
            file.folders.removeAll { $0.uri == uri }
            save(file)
        }
    }

    public func setWatchProgress(_ id: String, positionSeconds: Int) {
        locked {
            guard var item = get(id) else { return }
            item.positionSeconds = max(positionSeconds, 0)
            item.lastWatchedAt = isoTimestamp()
            update(item)
        }
    }

    // MARK: Metadata

    public func editMetadata(_ id: String, title: String, year: Int?, mediaType: String, overview: String?) throws {
        try locked {
            guard let item = get(id) else { return }
            update(try commitManualMetadata(item, title: title, year: year, mediaType: mediaType, overview: overview))
        }
    }

    public func editMetadataDraft(base: LibraryItem, title: String, year: Int?, mediaType: String, overview: String?) throws {
        try locked {
            guard let current = get(base.id) else { return }
            update(try commitManualMetadataDraft(current: current, base: base, title: title, year: year, mediaType: mediaType, overview: overview))
        }
    }

    public func setCatalogIdentity(_ id: String, catalogId: String) {
        updateItem(id) { var i = $0; i.catalogItemId = catalogId; return i }
    }

    public func acceptMetadata(sent: LibraryItem, result: MetadataSyncResult) {
        locked {
            guard var current = get(sent.id) else { return }
            switch result {
            case .saved(let remote): update(acknowledgeManualMetadata(current, sent: sent, remote: remote))
            case .conflict(let remote):
                if current.metadataEditId == sent.metadataEditId {
                    current.metadataConflict = true
                    current.metadataRevision = remote.metadataRevision
                    update(current)
                }
            case .failed: break
            }
        }
    }

    public func mergeRemoteMetadata(_ id: String, remote: RemoteCatalogItem) {
        updateItem(id) { mergeManualMetadata($0, remote: remote) }
    }

    /// Catalog details for a title, except fields the person set themselves. `posterFile` is relative to `root`.
    @discardableResult
    public func applyCatalog(_ id: String, metadata: CatalogMetadata, posterFile: String?) -> LibraryItem? {
        locked {
            guard var item = get(id) else { return nil }
            let mayReplaceArtwork = catalogPosterMayReplace(item)
            let mine = item.userMetadataFields
            if !mine.contains("title") { item.title = metadata.title.isEmpty ? item.title : metadata.title }
            if !mine.contains("year") { item.year = metadata.year ?? item.year }
            if !mine.contains("overview") { item.overview = metadata.overview ?? item.overview }
            item.genres = metadata.genres.isEmpty ? item.genres : metadata.genres
            if !mine.contains("mediaType") { item.mediaType = metadata.mediaType.isEmpty ? item.mediaType : metadata.mediaType }
            if !item.catalogIdentityUserSelected {
                item.tmdbId = metadata.tmdbId ?? item.tmdbId
                item.seasonNumber = metadata.seasonNumber ?? item.seasonNumber
                item.episodeNumber = metadata.episodeNumber ?? item.episodeNumber
            }
            if mayReplaceArtwork {
                item.posterPath = posterFile ?? item.posterPath
                item.posterUrl = metadata.posterUrl ?? item.posterUrl
                item.artworkOrigin = artworkCatalog
            }
            update(item)
            return item
        }
    }

    /// Writes a catalog poster and bumps `posterVersion`: same path, new bytes, so views must reload it.
    @discardableResult
    public func writeCatalogPoster(_ id: String, bytes: Data) -> String? {
        locked {
            guard Self.isSafeId(id), var current = get(id), catalogPosterMayReplace(current) else { return nil }
            let relative = "posters/\(id).jpg"
            guard (try? bytes.write(to: root.appendingPathComponent(relative), options: .atomic)) != nil else { return nil }
            current.posterVersion += 1
            current.artworkOrigin = artworkCatalog
            current.artworkUserSelected = false
            update(current)
            return relative
        }
    }

    /// #245: the title's library channel photo becomes its poster, ahead of a catalog poster. A cover chosen by hand stays.
    /// The photo stays on this phone (and goes to this household's TVs over the LAN); it is never uploaded.
    @discardableResult
    public func writeChannelPoster(_ id: String, messageId: Int64, bytes: Data) -> String? {
        locked {
            guard Self.isSafeId(id), var current = get(id), catalogMayReplaceArtwork(current) else { return nil }
            let relative = "posters/\(id).jpg"
            guard (try? bytes.write(to: root.appendingPathComponent(relative), options: .atomic)) != nil else { return nil }
            current.posterPath = relative
            current.posterVersion += 1
            current.artworkOrigin = artworkChannel
            current.artworkUserSelected = false
            current.channelPosterShown = messageId
            update(current)
            return relative
        }
    }

    /// Saves an edited title: a versioned cover image plus one atomic index write keeps the old cover intact on failure.
    /// `isValidImage` checks that a chosen cover file decodes (the app passes a UIImage check).
    public func saveArtworkDraft(_ draft: ArtworkDraft, isValidImage: (URL) -> Bool) throws -> LibraryItem {
        try locked {
            guard draft.valid else { throw MetadataValidationError(reason: "draft") }
            guard let current = get(draft.base.id) else { throw MetadataValidationError(reason: "Video no longer exists") }
            guard !hasDuplicateEpisode(list(), draft: draft) || draft.keepBoth else { throw MetadataValidationError(reason: "Episode already exists") }
            var updated = try commitArtworkDraft(current: current, draft: draft)
            let source: URL?
            switch draft.cover {
            case .keep: source = nil
            case .frame(let path), .catalog(let path, _): source = URL(fileURLWithPath: path)
            }
            var committed: URL?
            do {
                if let source {
                    guard fm.fileExists(atPath: source.path), isValidImage(source) else { throw MetadataValidationError(reason: "Cover unavailable") }
                    let name = "\(current.id)-chosen-\(UUID().uuidString.lowercased()).jpg"
                    let target = postersDir.appendingPathComponent(name)
                    committed = target
                    try fm.copyItem(at: source, to: target)
                    updated.posterPath = "posters/\(name)"
                    if case .catalog(_, let url) = draft.cover { updated.posterUrl = url } else { updated.posterUrl = nil }
                    updated.posterVersion = current.posterVersion + 1
                    updated.artworkUserSelected = true
                    if case .catalog = draft.cover { updated.artworkOrigin = artworkCatalog } else { updated.artworkOrigin = artworkFrame }
                }
                update(updated)
                return updated
            } catch {
                if let committed { try? fm.removeItem(at: committed) }
                throw error
            }
        }
    }

    public func clearPosters() {
        locked {
            for url in (try? fm.contentsOfDirectory(at: postersDir, includingPropertiesForKeys: nil)) ?? [] { try? fm.removeItem(at: url) }
            var file = snapshot()
            file.items = file.items.map { var i = $0; i.posterPath = nil; return i }
            save(file)
        }
    }

    private func nonBlank(_ text: String?) -> String? {
        let t = text?.trimmingCharacters(in: .whitespacesAndNewlines)
        return t?.isEmpty == false ? t : nil
    }
}
