import CablegramCore
import SwiftUI

/// The film page's single entry to subtitles: what is saved now, and the way into the Subtitles screen (Android `SubtitlesRow`).
struct SubtitlesRow: View {
    let viewModel: PhoneViewModel
    let enabled: Bool

    var body: some View {
        Button { viewModel.subtitles.hubOpen = true } label: {
            HStack(spacing: 12) {
                Image(systemName: "captions.bubble")
                VStack(alignment: .leading, spacing: 2) {
                    Text(key: "subtitle_hub_title").fontWeight(.semibold)
                    Text(verbatim: viewModel.subtitles.savedSubtitle ?? L("subtitle_hub_row_summary"))
                        .font(.system(.caption)).foregroundStyle(Color.phoneMuted).lineLimit(1)
                }
                Spacer()
                Image(systemName: "chevron.forward")
            }
        }
        .buttonStyle(OutlinedButtonStyle()).disabled(!enabled).accessibilityIdentifier(MaestroIds.detailSubtitles)
    }
}

/// Everything about one title's subtitles in one place: which subtitle (find, attach, remove, or pick one on the TV), its timing, and
/// the look. While the title plays on a TV, a timing tap changes it there at once and is saved a moment later; the phone preview opens
/// only when asked (Android `SubtitleHub`).
struct SubtitleHub: View {
    let viewModel: PhoneViewModel
    let item: LibraryItem
    let onClose: () -> Void
    @State private var saved: SavedSubtitleTiming?
    @State private var embeddedTimings: [String: Int64] = [:]
    @State private var loaded = false
    /// Bumped when the phone preview closes: a fine-tune made there must be the start of the next quick tap.
    @State private var reload = 0
    /// The reload whose data has arrived: the timing buttons restart from it, not from the bump, which would start
    /// them from the offset loaded before the preview.
    @State private var loadedReload = 0
    @State private var styling = false

    private var playingHere: Bool { viewModel.paired && viewModel.tv.nowPlaying?.id == item.id }
    private var tvSubtitle: TvSubtitle? { playingHere ? viewModel.tv.tvSubtitle : nil }
    private var tvTracks: [TvSubtitle]? { playingHere ? viewModel.tv.tvSubtitleTracks : nil }
    private var signedIn: Bool { viewModel.subtitles.accountToken != nil }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Button(action: onClose) {
                    HStack(spacing: 8) { Image(systemName: "arrow.backward").font(.system(.callout)); Text(key: "ui_back_76900f") }
                }
                .buttonStyle(AccentTextButtonStyle()).accessibilityIdentifier(MaestroIds.subtitleHubBack)
                VStack(alignment: .leading, spacing: 4) {
                    Text(key: "subtitle_hub_title").font(PhoneFont.headlineSmall).foregroundStyle(.white)
                    Text(item.title).foregroundStyle(Color.phoneMuted)
                }
                subtitleSection
                timingSection
                lookSection
                // Room for the "playing on TV" bar that floats over the bottom of the screen.
                Color.clear.frame(height: 88)
            }
            .padding(20)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .phoneScreenBackground()
        .task(id: "\(item.id)|\(viewModel.subtitles.savedSubtitle ?? "")|\(reload)") { await load() }
        .sheet(isPresented: $styling) { SubtitleStyleSheet(viewModel: viewModel, profileId: nil) }
    }

    private func load() async {
        let generation = reload
        defer { loadedReload = generation }
        guard let token = viewModel.subtitles.accountToken else { loaded = true; return }
        if let list = try? JSONDecoder().decode(SavedSubtitleList.self, from: Data(try await viewModel.subtitles.request("playback/item/\(item.id)", token: token).utf8)) {
            embeddedTimings = Dictionary(list.embeddedTimings.map { ($0.track, $0.offsetMs) }, uniquingKeysWith: { _, last in last })
            if let track = list.subtitles.first(where: { !$0.trackId.isEmpty }) {
                saved = try? JSONDecoder().decode(SavedSubtitleTiming.self, from: Data(try await viewModel.subtitles.request("\(track.trackId)/timing", token: token).utf8))
            } else { saved = nil }
        }
        loaded = true
    }

    // Which subtitle: the one on the TV now (and the others to switch to), then the saved Cablegram subtitle.
    @ViewBuilder private var subtitleSection: some View {
        SectionCard(title: L("subtitle_hub_subtitle")) {
            if let tv = tvSubtitle {
                Text(verbatim: L("subtitle_hub_on_tv", viewModel.tv.nowPlayingTvName, label(tv))).foregroundStyle(.white)
                if let tracks = tvTracks {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            chip(L("subtitle_hub_off"), selected: tv.kind == "off", id: "subtitle_hub_track_off") { viewModel.tv.selectTvSubtitle(nil) }
                            ForEach(tracks, id: \.self) { track in
                                chip(label(track), selected: track.id == tv.id, id: "subtitle_hub_track_\(track.id ?? "")") { viewModel.tv.selectTvSubtitle(track.id) }
                            }
                        }
                    }
                }
            }
            Text(verbatim: viewModel.subtitles.savedSubtitle.map { L("subtitle_hub_saved", $0) } ?? L("subtitle_hub_none_saved"))
                .font(PhoneFont.bodyMedium).foregroundStyle(Color.phoneMuted)
            Button { viewModel.subtitles.flowOpen = true } label: {
                Text(verbatim: viewModel.subtitles.savedSubtitle != nil ? L("subtitle_hub_find_another") : L("ui_find_subtitles_8a4dbc"))
            }
            .buttonStyle(OutlinedButtonStyle()).disabled(!signedIn).accessibilityIdentifier(MaestroIds.detailFindSubtitles)
            LocalSubtitleAttachmentButton(viewModel: viewModel, item: item, enabled: signedIn)
            if viewModel.subtitles.savedSubtitle != nil {
                Button { viewModel.subtitles.removeSaved(item) } label: { Text(key: "ui_remove_saved_subtitle_4ed88f").frame(maxWidth: .infinity) }
                    .buttonStyle(AccentTextButtonStyle())
            }
        }
    }

    @ViewBuilder private var timingSection: some View {
        let target = TimingTarget.of(playingHere: playingHere, tvSubtitle: tvSubtitle, saved: saved)
        SectionCard(title: L("subtitle_hub_timing")) {
            if !loaded {
                Text(key: "ui_opening_the_subtitle_2629bd").foregroundStyle(Color.phoneMuted)
            } else if let target {
                // LG and Samsung take no remote commands (they report no track list): they follow the saved timing instead.
                QuickTiming(viewModel: viewModel, item: item, target: target, startMs: start(target),
                            live: playingHere && (tvTracks != nil || tvSubtitle == nil), followsSave: playingHere) { savedMs in
                    switch target {
                    case .embedded(let key): embeddedTimings[key] = savedMs
                    case .saved: saved?.offset = Double(savedMs) / 1000
                    }
                }
                .id("\(target)|\(loadedReload)")
            } else {
                Text(key: playingHere && tvSubtitle?.kind == "off" ? "subtitle_hub_timing_off" : "subtitle_hub_timing_nothing").foregroundStyle(Color.phoneMuted)
            }
            if case .saved = target {
                SavedSubtitleTimingButton(viewModel: viewModel, item: item, enabled: signedIn, label: L("subtitle_hub_preview")) { reload += 1 }
            }
            if !playingHere {
                Text(key: "subtitle_hub_timing_embedded_hint").font(.system(.caption)).foregroundStyle(Color.phoneMuted)
            }
        }
    }

    private func start(_ target: TimingTarget) -> Int64 {
        switch target {
        case .saved: return Int64(((saved?.offset ?? 0) * 1000).rounded())
        case .embedded(let key): return embeddedTimings[key] ?? 0
        }
    }

    @ViewBuilder private var lookSection: some View {
        SectionCard(title: L("subtitle_hub_look")) {
            SubtitlePreview(style: viewModel.profiles.first?.subtitleStyle ?? .default)
            if let tv = tvSubtitle, tv.kind == "embedded", !tv.text {
                Text(key: "subtitle_hub_picture_look").font(.system(.caption)).foregroundStyle(Color.phoneMuted)
            }
            Button { styling = true } label: { Text(key: "subtitle_hub_change_look") }
                .buttonStyle(OutlinedButtonStyle()).accessibilityIdentifier("subtitles_style")
        }
        .task { if viewModel.profiles.isEmpty { viewModel.loadProfiles() } }
    }

    private func label(_ subtitle: TvSubtitle) -> String {
        switch subtitle.kind {
        case "off": return L("subtitle_hub_off")
        case "embedded":
            let name = subtitle.label.flatMap { $0.isEmpty ? nil : $0 } ?? subtitle.language ?? L("subtitle_hub_in_file")
            return subtitle.text ? name : L("subtitle_hub_picture_track", name)
        default: return subtitle.label.flatMap { $0.isEmpty ? nil : $0 } ?? L("subtitle_hub_saved_short")
        }
    }

    private func chip(_ text: String, selected: Bool, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(verbatim: text)
                .font(.system(.subheadline, weight: selected ? .semibold : .regular))
                .padding(.horizontal, 12).padding(.vertical, 7)
                .foregroundStyle(selected ? Color.black : .white)
                .background(selected ? Color.phoneAccent : Color.white.opacity(0.08), in: Capsule())
        }
        .buttonStyle(.plain).accessibilityIdentifier(id).accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/// The quick timing buttons. Each tap moves the timing; while the title plays on a TV it changes there at once (as a shift from what
/// that TV loaded), and a moment after the last tap it is saved, so it sticks and every TV uses it.
private struct QuickTiming: View {
    let viewModel: PhoneViewModel
    let item: LibraryItem
    let target: TimingTarget
    let startMs: Int64
    let live: Bool
    let followsSave: Bool
    let onSaved: (Int64) -> Void
    @State private var offsetMs: Int64 = 0
    /// What the TV loaded: a live tap is sent as the difference from it. A save makes the TV reload, so it moves with it.
    @State private var tvBaseMs: Int64 = 0
    @State private var savedMs: Int64 = 0
    @State private var started = false
    @State private var note: String?
    @State private var saving = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(verbatim: formatSyncOffset(Double(offsetMs) / 1000))
                .font(PhoneFont.headlineSmall).foregroundStyle(.white)
                .frame(maxWidth: .infinity).padding(.vertical, 12)
                .background(Color.black, in: RoundedRectangle(cornerRadius: 12))
                .accessibilityIdentifier("subtitle_hub_offset")
            HStack(spacing: 8) {
                ForEach(quickTimingSteps, id: \.self) { step in
                    Button { move(nextTimingMs(offsetMs, step)) } label: { Text(verbatim: stepLabel(step)).lineLimit(1).frame(maxWidth: .infinity) }
                        .buttonStyle(OutlinedButtonStyle()).accessibilityIdentifier("subtitle_hub_step_\(step)")
                }
            }
            .environment(\.layoutDirection, .leftToRight)
            HStack {
                Text(verbatim: statusText).font(.system(.caption)).foregroundStyle(Color.phoneMuted)
                Spacer()
                if offsetMs != 0 {
                    Button { move(0) } label: { Text(key: "subtitle_hub_reset") }.buttonStyle(AccentTextButtonStyle()).accessibilityIdentifier("subtitle_hub_timing_reset")
                }
            }
            Text(key: "subtitle_hub_timing_direction").font(.system(.caption)).foregroundStyle(Color.phoneMuted)
        }
        .onAppear { if !started { started = true; offsetMs = startMs; tvBaseMs = startMs; savedMs = startMs } }
        // A save waits a moment after the last tap, so a run of taps is one save (and one reload on the TV).
        .task(id: offsetMs) {
            guard started, offsetMs != savedMs else { return }
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard !Task.isCancelled else { return }
            await save(offsetMs)
        }
    }

    private var statusText: String {
        if saving { return L("ui_saving_23e392") }
        if let note { return note }
        // Android TV draws subtitles from the file with VLC, which has already timed the next line.
        if live, case .embedded = target { return L("subtitle_hub_timing_next_line", viewModel.tv.nowPlayingTvName) }
        if live { return L("subtitle_hub_timing_live", viewModel.tv.nowPlayingTvName) }
        return followsSave ? L("subtitle_hub_timing_soon", viewModel.tv.nowPlayingTvName) : L("subtitle_hub_timing_every_tv")
    }

    private func move(_ to: Int64) {
        offsetMs = to
        note = nil
        if live { viewModel.tv.nudgeSubtitleOnTv(delayMs: offsetMs - tvBaseMs) }
    }

    private func save(_ value: Int64) async {
        guard let token = viewModel.subtitles.accountToken else { return }
        saving = true
        let path: String, method: String, body: [String: Any]
        switch target {
        case .saved(let id, let scale): (path, method, body) = ("\(id)/sync", "PATCH", ["offset": Double(value) / 1000, "scale": scale])
        case .embedded(let key): (path, method, body) = ("embedded-timing/item/\(item.id)", "PUT", ["track": key, "offset_ms": value])
        }
        let json = (try? JSONSerialization.data(withJSONObject: body)).flatMap { String(data: $0, encoding: .utf8) }
        let ok = (try? await viewModel.subtitles.request(path, token: token, method: method, body: json)) != nil
        saving = false
        // A tap during the save cancels it (a newer value follows): that is no failure to report.
        guard !Task.isCancelled else { return }
        guard ok else { note = L("subtitle_hub_timing_save_failed"); return }
        savedMs = value
        onSaved(value)
        if live {
            // The TV reloads with the saved timing and drops its live shift; a tap made meanwhile is sent again.
            viewModel.tv.notifySubtitlesChanged(item)
            tvBaseMs = value
            if offsetMs != value { viewModel.tv.nudgeSubtitleOnTv(delayMs: offsetMs - tvBaseMs) }
        }
        note = L("subtitle_hub_timing_saved")
    }

    private func stepLabel(_ step: Int64) -> String {
        let text = step % 1000 == 0 ? String(format: "%+d s", step / 1000) : String(format: "%+.2f", locale: Locale(identifier: "en_US_POSIX"), Double(step) / 1000)
        return text.replacingOccurrences(of: "-", with: "−")
    }
}
