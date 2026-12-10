import CablegramCore
import SwiftUI

/// Port of `LibraryHome`: header, search, filter chips, the sync line, the Continue watching row, then every title once in a grid.
struct LibraryHome: View {
    let viewModel: PhoneViewModel
    @State private var gridWidth: CGFloat = 0
    @State private var moreOpen = false
    @State private var cleanupOpen = false

    /// Smallest poster width; narrower screens still get three columns, wider ones (iPad) fit more.
    private static let minPoster: CGFloat = 104
    private static let gap: CGFloat = 12

    var body: some View {
        @Bindable var vm = viewModel
        let filters = viewModel.libraryFilters.withoutUnknownCollections(Set(viewModel.collections.map(\.id)))
        let query = filters.searching(viewModel.searchQuery)
        let entries = applyLibraryQuery(viewModel.items, query)
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 20, pinnedViews: [.sectionHeaders]) {
                header
                searchField
                tvLine
                if let playing = viewModel.tv.nowPlaying { nowPlayingCard(playing) }
                if let step = viewModel.prepareStep { StatusNote(message: step) }
                if let status = viewModel.status { StatusNote(message: status) }
                content(entries, query, filters)
            }
            .background(GeometryReader { geo in
                Color.clear.onAppear { gridWidth = geo.size.width }.onChange(of: geo.size.width) { _, width in gridWidth = width }
            })
            .padding(.horizontal, 20).padding(.top, 20).padding(.bottom, 28)
        }
        // Pull down to check for new videos, e.g. one just shared into the Telegram channel.
        .refreshable { await viewModel.syncLibrary(force: true) }
        // Content scrolls under the status bar; an opaque cap keeps it from showing behind the clock.
        .overlay(alignment: .top) {
            GeometryReader { geo in Color.phoneBackground.frame(height: geo.safeAreaInsets.top).ignoresSafeArea(edges: .top) }.allowsHitTesting(false)
        }
        .phoneScreenBackground()
        .sheet(isPresented: $vm.collectionsDialogOpen) { CollectionsSheet(viewModel: viewModel) }
        .sheet(isPresented: $cleanupOpen) { CleanupSheet(viewModel: viewModel) { cleanupOpen = false } }
        .sheet(isPresented: $moreOpen) {
            LibraryFilterSheet(query: filters, count: entries.count, collections: viewModel.collections) { viewModel.libraryFilters = $0 }
        }
    }

    private var header: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                BrandMark(compact: true)
                ScreenHeading(title: L("ui_your_library_1ad842")).accessibilityIdentifier(MaestroIds.libraryTitle)
            }
            Spacer()
            if !viewModel.cleanupProblems.isEmpty {
                squareButton("wand.and.sparkles", label: "cleanup_title", id: "library_cleanup") { cleanupOpen = true }
            }
            squareButton("folder", label: "ui_collections_9f9fea", id: "library_collections") { viewModel.collectionsDialogOpen = true }
            squareButton("plus", label: "ui_import_videos_fec728", id: nil) { viewModel.selectTab(.browse) }
        }
    }

    private func squareButton(_ symbol: String, label: String, id: String?, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: symbol).font(.system(.body)).foregroundStyle(Color.phoneAccent)
                .frame(width: 48, height: 48).background(Color.phonePanel, in: RoundedRectangle(cornerRadius: 16))
        }
        .accessibilityLabel(L(label))
        .accessibilityIdentifier(id ?? "")
    }

    private var searchField: some View {
        @Bindable var vm = viewModel
        return HStack(spacing: 10) {
            Image(systemName: "magnifyingglass").foregroundStyle(Color.phoneMuted)
            TextField(L("ui_search_your_films_and_shows_dac9bc"), text: $vm.searchQuery)
                .foregroundStyle(.white)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .accessibilityIdentifier(MaestroIds.librarySearch)
            if !viewModel.searchQuery.isEmpty {
                Button { viewModel.searchQuery = "" } label: { Image(systemName: "xmark").foregroundStyle(Color.phoneMuted) }
                    .accessibilityLabel(L("ui_clear_search_3b7ea5"))
            }
        }
        .padding(.horizontal, 16).frame(minHeight: 56)
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color.phoneOutline, lineWidth: 1))
    }

    /// One compact line, so the grid starts higher: the TV, its Connect/Remote action, and the sync button.
    private var tvLine: some View {
        let state = viewModel.librarySyncState
        return HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(viewModel.paired ? viewModel.tvName : L("ui_made_for_your_big_screen_eb0ced")).font(.system(.subheadline).weight(.medium)).foregroundStyle(.white).lineLimit(1)
                Text(key: viewModel.paired ? "ui_keep_your_phone_on_the_same_wi_fi_e373e7" : "ui_connect_a_tv_when_you_re_ready_to_watch_d1ae74")
                    .font(.system(.caption)).foregroundStyle(Color.phoneMuted).lineLimit(1)
            }
            Spacer()
            if !viewModel.paired || viewModel.legacyRemote {
                Button { if viewModel.paired { viewModel.selectTab(.remote) } else { viewModel.tv.startAddTv() } } label: { Text(key: viewModel.paired ? "ui_remote_ffa98e" : "ui_connect_1a2303") }
                    .buttonStyle(AccentTextButtonStyle())
            }
            Button { viewModel.syncNow() } label: {
                Image(systemName: state == .completed ? "checkmark" : "arrow.triangle.2.circlepath").foregroundStyle(Color.phoneAccent).frame(width: 44, height: 44)
            }
            .disabled(state == .running)
            .accessibilityLabel(L(state == .running ? "ui_syncing_library_8e43e6" : state == .completed ? "ui_library_synced_704162"
                                  : state == .failed ? "ui_sync_needs_attention_retry_f4d943" : "ui_sync_library_dd3492"))
            .accessibilityIdentifier("library_sync")
        }
    }

    private func nowPlayingCard(_ item: LibraryItem) -> some View {
        let tv = viewModel.tv!
        let statusLine = L(tv.paused ? "ui_paused_on_a7fb4a" : "ui_playing_on_d56a8e") + tv.nowPlayingTvName
        return HStack(spacing: 12) {
            Button { viewModel.openItem(item) } label: {
                MediaArtwork(item: item, store: viewModel.store)
                    .frame(width: 56, height: 84)
            }
            .buttonStyle(.plain)
            VStack(alignment: .leading, spacing: 6) {
                Button { viewModel.openItem(item) } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(verbatim: statusLine).font(PhoneFont.labelMedium).foregroundStyle(Color.phoneAccent).lineLimit(1)
                        Text(verbatim: item.title).font(PhoneFont.titleMedium).foregroundStyle(.white).lineLimit(2).multilineTextAlignment(.leading)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                if viewModel.canManageSubtitles(item) {
                    Button { viewModel.openSubtitles(item) } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "captions.bubble").font(.system(.caption))
                            Text(key: "ui_subtitles_0ee695").font(PhoneFont.labelLarge)
                        }
                        .padding(.horizontal, 12)
                    }
                    .buttonStyle(OutlinedButtonStyle(minHeight: 36))
                    .fixedSize()
                    .accessibilityIdentifier("library_now_playing_subtitles")
                }
            }
            Button { viewModel.openItem(item) } label: {
                Image(systemName: "chevron.right").foregroundStyle(Color.phoneMuted).frame(width: 24, height: 44)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(L("ui_view_title_c9916d"))
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.phonePanel, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(Color.phoneAccent.opacity(0.45), lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("library_now_playing")
    }

    @ViewBuilder private func content(_ entries: [LibraryEntry], _ query: LibraryQuery, _ filters: LibraryQuery) -> some View {
        if viewModel.items.isEmpty {
            EmptyState(symbol: "movieclapper", title: L("ui_a_home_for_your_favorites_1b3984"),
                       message: L("ui_import_a_few_videos_from_your_phone_your_personal_cine_1f8181"), action: L("ui_import_videos_fec728")) { viewModel.selectTab(.browse) }
        } else {
            if !query.hasFilters {
                let watching = continueWatching(viewModel.items)
                if !watching.isEmpty { Shelf(title: L("ui_continue_watching_81ebbe"), items: watching, viewModel: viewModel, showProgress: true, posterWidth: 112, selectionFor: viewModel.selection(for:)) }
            }
            Section {
                if entries.isEmpty {
                    EmptyState(symbol: "magnifyingglass", title: L("ui_no_titles_found_2aeb6d"), message: L("ui_try_another_title_or_clear_your_filters_to_see_the_who_ab222f"),
                               action: L("ui_clear_filters_7179ea")) { viewModel.searchQuery = ""; viewModel.libraryFilters = filters.cleared() }
                } else {
                    // A series filtered down to some episodes still opens as the whole series: the series page looks it up by key.
                    let columns = Array(repeating: GridItem(.flexible(), spacing: Self.gap), count: max(3, Int((gridWidth + Self.gap) / (Self.minPoster + Self.gap))))
                    LazyVGrid(columns: columns, alignment: .leading, spacing: 20) {
                        ForEach(entries) { entry in
                            switch entry {
                            case .film(let item): PosterCard(item: item, showProgress: false, viewModel: viewModel, width: nil, selection: viewModel.selection(for: [item.id])).frame(maxHeight: .infinity, alignment: .top)
                            case .series: SeriesCard(entry: entry, showProgress: false, viewModel: viewModel, width: nil, selection: viewModel.selection(for: entry.matchedItems.map(\.id))).frame(maxHeight: .infinity, alignment: .top)
                            }
                        }
                    }
                    .accessibilityIdentifier("library_grid")
                }
            } header: {
                LibraryFilterBar(query: filters, count: entries.count, collections: viewModel.collections, onChange: { viewModel.libraryFilters = $0 }, onOpenMore: { moreOpen = true })
            }
        }
    }
}

struct FilterChip: View {
    let label: String
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                Text(key: label).font(PhoneFont.labelLarge)
            }
            .foregroundStyle(selected ? Color.phoneSuccess : .white)
            .padding(.horizontal, 14).frame(minHeight: 32)
            .background(selected ? Color.phoneSuccessContainer : Color.clear, in: RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).stroke(selected ? Color.clear : Color.phoneOutline, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

struct EmptyState: View {
    let symbol: String
    let title: String
    let message: String
    let action: String
    let onAction: () -> Void

    var body: some View {
        VStack(spacing: 16) {
            Image(systemName: symbol).font(.system(.largeTitle)).foregroundStyle(Color.phoneAccent)
                .padding(22).background(Color.phonePanel, in: RoundedRectangle(cornerRadius: 24))
            Text(title).font(PhoneFont.titleLarge).foregroundStyle(.white).multilineTextAlignment(.center)
            Text(message).font(PhoneFont.bodyMedium).foregroundStyle(Color.phoneMuted).multilineTextAlignment(.center)
            Button(action: onAction) { Text(action).padding(.horizontal, 24) }.buttonStyle(PrimaryButtonStyle(minHeight: 48)).fixedSize()
        }
        .frame(maxWidth: .infinity).padding(.horizontal, 24).padding(.vertical, 32)
    }
}

/// Films and whole series as one poster each, in a horizontal row.
struct Shelf: View {
    let title: String
    let items: [LibraryItem]
    let viewModel: PhoneViewModel
    var showProgress = false
    var posterWidth: CGFloat = 144
    var selectionFor: (([String]) -> CardSelection)?

    var body: some View {
        if !items.isEmpty {
            VStack(alignment: .leading, spacing: 12) {
                Text(title).font(PhoneFont.titleMedium).foregroundStyle(.white)
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHStack(alignment: .top, spacing: 14) {
                        ForEach(groupIntoEntries(items)) { entry in
                            switch entry {
                            case .film(let item): PosterCard(item: item, showProgress: showProgress, viewModel: viewModel, width: posterWidth, selection: selectionFor?([item.id]))
                            case .series: SeriesCard(entry: entry, showProgress: showProgress, viewModel: viewModel, width: posterWidth, selection: selectionFor?(entry.matchedItems.map(\.id)))
                            }
                        }
                    }
                }
            }
        }
    }
}

private extension View {
    /// A 144 x 210 poster on a shelf, or a flexible one with the same proportions in the grid.
    @ViewBuilder func posterFrame(width: CGFloat?) -> some View {
        if let width { frame(width: width, height: width * 210 / 144) } else { aspectRatio(144.0 / 210.0, contentMode: .fit).frame(maxWidth: .infinity) }
    }
}

private struct Badge: View {
    let text: String

    var body: some View {
        Text(text).font(.system(.caption2)).foregroundStyle(.white)
            .padding(.horizontal, 5).padding(.vertical, 2)
            .background(Color.black.opacity(0.6), in: RoundedRectangle(cornerRadius: 4))
    }
}

private struct ProgressBar: View {
    let fraction: Float

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Color(hex: 0x333333)
                Color.phoneAccent.frame(width: geo.size.width * CGFloat(fraction))
            }
        }
        .frame(height: 3)
    }
}

private func percentText(_ item: LibraryItem) -> String { L("ui_message_b6bb55", "\(Int(watchFraction(item) * 100))") }

/// A round "!" on a poster that cannot play from this phone: yellow when a connection would bring it back (Telegram, cloud storage), red when it
/// is gone from here (unavailable, not on this phone).
struct ProblemMark: View {
    let problem: LibraryProblem

    var body: some View {
        Image(systemName: "exclamationmark.circle.fill").font(.system(.title3)).foregroundStyle(problem.needsConnection ? Color.telegramWarning : Color.problemRed)
            .background(Circle().fill(Color.black.opacity(0.75)))
            .accessibilityLabel(problem.label).accessibilityIdentifier("problem_mark_\(problem.identifier)")
    }
}

extension Color {
    static let problemRed = Color(hex: 0xFF5252)
}

extension LibraryProblem {
    /// The poster mark's VoiceOver label, the status line under a poster and the Clean up row.
    var label: String {
        switch self {
        case .unavailable: L(StorageBadge.unavailable.labelKey)
        case .notOnPhone: L(StorageBadge.notOnPhone.labelKey)
        case .telegramNotConnected: L("library_problem_telegram")
        case .cloudNotConnected: L("library_problem_cloud")
        }
    }

    var identifier: String {
        switch self {
        case .unavailable: "unavailable"
        case .notOnPhone: "not_on_phone"
        case .telegramNotConnected: "telegram"
        case .cloudNotConnected: "cloud"
        }
    }
}

struct PosterCard: View {
    let item: LibraryItem
    let showProgress: Bool
    let viewModel: PhoneViewModel
    /// The shelf's fixed poster width, or nil to fill a grid cell.
    var width: CGFloat? = 144
    var selection: CardSelection?

    /// Why this title cannot play from this phone (nil when it can).
    private var problem: LibraryProblem? { libraryProblem(item, viewModel.libraryConnections) }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            ZStack {
                MediaArtwork(item: item, store: viewModel.store)
                SelectionMark(selection: selection)
                VStack {
                    HStack(alignment: .top) {
                        if item.isPrivate {
                            Image(systemName: "lock.fill").font(.system(.callout)).foregroundStyle(.white).accessibilityLabel(L("ui_private_video_f0d5d4"))
                        }
                        if let problem { ProblemMark(problem: problem) }
                        Spacer()
                        Badge(text: L(storageBadge(item).labelKey))
                    }
                    .padding(6)
                    Spacer()
                    if showProgress { ProgressBar(fraction: watchFraction(item)) }
                }
            }
            .posterFrame(width: width).clipShape(RoundedRectangle(cornerRadius: 16))
            Text(item.title).font(.system(.subheadline)).foregroundStyle(.white).lineLimit(2).multilineTextAlignment(.leading).padding(.top, 10)
            // Off in the grid: the badge on the poster already says where the title is.
            if width != nil {
                if let problem, problem.needsConnection {
                    Text(verbatim: problem.label).font(.system(.caption2)).foregroundStyle(Color.telegramWarning).lineLimit(2).multilineTextAlignment(.leading)
                } else {
                    Text(key: storageBadge(item).statusLineKey)
                        .font(.system(.caption2)).foregroundStyle(storageBadge(item) == .failed ? Color(hex: 0xFFB74D) : Color.phoneMuted).lineLimit(2).multilineTextAlignment(.leading)
                }
            }
            if showProgress {
                Text(remainingDuration(item).map { L("ui_left_bc8cab", $0) } ?? percentText(item)).font(.system(.caption2)).foregroundStyle(Color.phoneMuted)
            }
        }
        .frame(width: width, alignment: .leading).frame(maxWidth: width == nil ? .infinity : nil, alignment: .leading)
        .selectableCard(selection) { viewModel.openItem(item) }
        .accessibilityIdentifier("poster_\(item.id)")
    }
}

struct SeriesCard: View {
    let entry: LibraryEntry
    let showProgress: Bool
    let viewModel: PhoneViewModel
    /// The shelf's fixed poster width, or nil to fill a grid cell.
    var width: CGFloat? = 144
    var selection: CardSelection?

    var body: some View {
        let lead = entry.lead
        VStack(alignment: .leading, spacing: 0) {
            ZStack {
                MediaArtwork(item: lead, store: viewModel.store)
                SelectionMark(selection: selection)
                VStack {
                    HStack(alignment: .top) {
                        if let problem = libraryProblem(lead, viewModel.libraryConnections) { ProblemMark(problem: problem) }
                        Spacer(); Badge(text: L("ui_tv_series_e50677"))
                    }.padding(6)
                    Spacer()
                    if showProgress { ProgressBar(fraction: watchFraction(lead)) }
                }
            }
            .posterFrame(width: width).clipShape(RoundedRectangle(cornerRadius: 16))
            Text(entry.title).font(.system(.subheadline)).foregroundStyle(.white).lineLimit(2).multilineTextAlignment(.leading).padding(.top, 10)
            Text(seriesSummary(entry)).font(.system(.caption2)).foregroundStyle(Color.phoneMuted).lineLimit(2).multilineTextAlignment(.leading)
            if showProgress {
                let parts = [episodeBadge(lead), remainingDuration(lead).map { L("ui_left_bc8cab", $0) }].compactMap { $0 }
                Text(parts.isEmpty ? percentText(lead) : parts.joined(separator: " · ")).font(.system(.caption2)).foregroundStyle(Color.phoneMuted)
            }
        }
        .frame(width: width, alignment: .leading).frame(maxWidth: width == nil ? .infinity : nil, alignment: .leading)
        .selectableCard(selection) { viewModel.openSeries(entry) }
        .accessibilityIdentifier("series_\(entry.key)")
    }
}

/// "2 seasons · 3 episodes" / "3 episodes", from the plural entries of the catalog.
func seriesSummary(_ entry: LibraryEntry) -> String {
    let count = String.localizedStringWithFormat(NSLocalizedString("ui_episode_count", comment: ""), entry.episodeCount)
    guard entry.seasonCount > 1 else { return count }
    let seasons = String.localizedStringWithFormat(NSLocalizedString("ui_season_count", comment: ""), entry.seasonCount)
    return L("ui_series_summary", seasons, count)
}

/// The long-press menu of one title: on a poster, and on an episode inside a series.
struct ItemMenu: View {
    let item: LibraryItem
    let viewModel: PhoneViewModel

    var body: some View {
        Button { viewModel.tv.playOnTv(item) } label: { Text(key: "ui_play_436e61") }
            .disabled(!(item.sourceAvailable != false || item.cloudObjectPresent || item.telegramCopy || item.ownCloudCopy || item.sourceKind == "telegram"))
        if canSaveToCloud(item) { Button { viewModel.cloud.beginSaveToCloud(item) } label: { Text(key: "ui_save_to_cloud_0fd280") } }
        if canSaveToTelegram(item) && viewModel.telegram.signedInHere { Button { viewModel.telegram.saveToTelegram(item) } label: { Text(key: "ui_save_to_telegram_f6c595") } }
        if (item.cloudObjectPresent || item.ownCloudCopy) && !item.copied { Button { viewModel.cloud.downloadFromCloud(item) } label: { Text(key: "ui_download_from_cloud_14cd0d") } }
        if canRemoveLocalCopy(item) { Button { viewModel.cloud.askFreeUp(item) } label: { Text(key: "ui_free_up_phone_space_6d089c") } }
        if canRemoveOwnCloudCopy(item) { Button { viewModel.cloud.askRemoveCloudCopy(item) } label: { Text(key: "ui_remove_cloud_copy_0b8eaf") } }
        ForEach(viewModel.collections) { collection in
            Button { viewModel.toggleCollection(item, collection.id) } label: { Text(L("ui_move_to_3fa287", collection.name)) }
        }
        Button { viewModel.openItem(item); viewModel.editingMetadata = true } label: { Text(key: "ui_edit_details_fd9c61") }
        Button(role: .destructive) { viewModel.askDelete(item) } label: { Text(key: "ui_delete_e2d0a5") }
    }
}

/// One collection in the Collections sheet: its name with Rename and Remove, or the name being edited.
private struct CollectionRow: View {
    let viewModel: PhoneViewModel
    let collection: UserCollection
    @State private var renaming = false
    @State private var draft = ""

    var body: some View {
        HStack {
            if renaming {
                PhoneTextField(label: L("ui_collection_name_922214"), text: $draft).accessibilityIdentifier("collection_rename_field")
                Button { if viewModel.renameCollection(collection.id, draft) { renaming = false } } label: { Text(key: "ui_save_1509f5") }
                    .buttonStyle(AccentTextButtonStyle()).disabled(draft.trimmingCharacters(in: .whitespaces).isEmpty)
                    .accessibilityIdentifier("collection_rename_save")
            } else {
                Text(collection.name).foregroundStyle(.white)
                Spacer()
                Button { draft = collection.name; renaming = true } label: { Text(key: "tv_rename") }
                    .buttonStyle(AccentTextButtonStyle()).accessibilityIdentifier("collection_rename_\(collection.id)")
                Button { viewModel.deleteCollection(collection.id) } label: { Text(key: "ui_remove_c3812f") }.buttonStyle(AccentTextButtonStyle())
            }
        }
    }
}

private struct CollectionsSheet: View {
    let viewModel: PhoneViewModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        @Bindable var vm = viewModel
        NavigationStack {
            VStack(alignment: .leading, spacing: 10) {
                PhoneTextField(label: L("ui_collection_name_922214"), text: $vm.collectionDraft)
                Button { viewModel.createCollection() } label: { Text(key: "ui_create_collection_69152b") }
                    .buttonStyle(OutlinedButtonStyle()).disabled(viewModel.collectionDraft.trimmingCharacters(in: .whitespaces).isEmpty)
                ForEach(viewModel.collections) { collection in
                    CollectionRow(viewModel: viewModel, collection: collection)
                }
                Spacer()
            }
            .padding(20)
            .phoneScreenBackground()
            .navigationTitle(L("ui_collections_9f9fea")).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(L("ui_done_11a676")) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }
}
