import CablegramCore
import SwiftUI
import UIKit

/// Settings → Telegram proxy (issue #242), the iOS counterpart of Android `TelegramProxyScreen`: for networks where Telegram is
/// blocked. The proxy stays on this iPhone (Keychain); "Send to a TV" seals it to the key a TV shows as a QR, so the control plane
/// that relays it can't read it.
struct TelegramProxySheet: View {
    let viewModel: PhoneViewModel
    let onClose: () -> Void
    @State private var saved = TelegramProxies.shared.saved
    @State private var editing = TelegramProxies.shared.saved == nil
    @State private var sending = false
    @State private var observer: UUID?

    var body: some View {
        ZStack {
            Color.phoneBackground.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Button(action: onClose) { Text(key: "ui_close_7d9eb7") }.buttonStyle(AccentTextButtonStyle())
                    Text(key: "proxy_title").font(PhoneFont.headlineSmall).foregroundStyle(.white)
                    Text(key: "proxy_intro").font(PhoneFont.bodyMedium).foregroundStyle(Color.phoneMuted)
                    if sending, let saved {
                        SendProxyToTv(viewModel: viewModel, proxy: saved) { sending = false }
                    } else if editing || saved == nil {
                        ProxyEditor(start: saved, onSaved: { editing = false }, onCancel: saved == nil ? nil : { editing = false })
                    } else if let saved {
                        SavedProxyCard(proxy: saved, onEdit: { editing = true }, onSend: { sending = true })
                    }
                }
                .padding(20)
            }
        }
        .accessibilityIdentifier("telegram_proxy_screen")
        .onAppear {
            observer = TelegramProxies.shared.observe { proxy in Task { @MainActor in saved = proxy } }
        }
        .onDisappear { if let observer { TelegramProxies.shared.removeObserver(observer) } }
    }
}

private func typeName(_ type: TelegramProxy.Kind) -> String {
    switch type {
    case .mtproto: L("proxy_mtproto")
    case .socks5: L("proxy_socks5")
    case .http: L("proxy_http")
    }
}

private struct SavedProxyCard: View {
    let proxy: TelegramProxy
    let onEdit: () -> Void
    let onSend: () -> Void
    @State private var problem: String?

    var body: some View {
        SectionCard(title: typeName(proxy.type)) {
            Text(proxy.address).font(PhoneFont.titleMedium).foregroundStyle(.white)
            Toggle(isOn: Binding(get: { proxy.enabled }, set: { on in
                var changed = proxy
                changed.enabled = on
                Task { problem = await TelegramProxies.shared.save(changed) == nil ? nil : L("proxy_save_failed") }
            })) { Text(key: "proxy_use").foregroundStyle(.white) }
                .tint(Color.phoneAccent)
                .accessibilityIdentifier("telegram_proxy_enabled")
            Text(proxy.enabled ? L("proxy_in_use", proxy.address) : L("proxy_off")).font(.caption).foregroundStyle(Color.phoneMuted)
            if let problem { Text(problem).font(.caption).foregroundStyle(Color.phoneError) }
            ProxyTestRow(proxy: proxy)
            HStack(spacing: 8) {
                Button(action: onEdit) { Text(key: "proxy_edit") }.buttonStyle(OutlinedButtonStyle())
                Button(action: onSend) { Text(key: "proxy_send_to_tv") }.buttonStyle(OutlinedButtonStyle()).accessibilityIdentifier("telegram_proxy_send")
            }
            Button { Task { await TelegramProxies.shared.save(nil) } } label: { Text(key: "proxy_remove").foregroundStyle(Color.phoneError) }
                .buttonStyle(.plain).padding(.vertical, 8)
        }
    }
}

private struct ProxyEditor: View {
    let start: TelegramProxy?
    let onSaved: () -> Void
    let onCancel: (() -> Void)?
    @State private var type: TelegramProxy.Kind = .mtproto
    @State private var server = ""
    @State private var port = ""
    @State private var secret = ""
    @State private var username = ""
    @State private var password = ""
    @State private var note: String?
    @State private var showProblems = false
    @State private var loaded = false

    private var draft: TelegramProxy {
        TelegramProxy(type: type, server: server.trimmingCharacters(in: .whitespaces), port: Int(port.trimmingCharacters(in: .whitespaces)) ?? 0,
                      secret: secret.trimmingCharacters(in: .whitespaces), username: username, password: password)
    }

    private func fill(_ proxy: TelegramProxy) {
        type = proxy.type; server = proxy.server; port = String(proxy.port); secret = proxy.secret
        username = proxy.username; password = proxy.password; note = nil
    }

    var body: some View {
        let problem = showProblems ? draft.problem : nil
        // No card title: the screen's own heading already says "Telegram proxy".
        VStack(alignment: .leading, spacing: 12) {
            Button {
                if let proxy = UIPasteboard.general.string.flatMap(TelegramProxy.fromLink) { fill(proxy) } else { note = L("proxy_no_link") }
            } label: { Text(key: "proxy_paste_link") }
                .buttonStyle(OutlinedButtonStyle()).accessibilityIdentifier("telegram_proxy_paste")
            Text(key: "proxy_link_hint").font(.caption).foregroundStyle(Color.phoneMuted)
            Picker(L("proxy_title"), selection: $type) {
                ForEach(TelegramProxy.Kind.allCases, id: \.self) { Text(typeName($0)).tag($0) }
            }.pickerStyle(.segmented)
            PhoneTextField(label: L("proxy_server"), text: $server, supporting: problem == .server ? L("proxy_bad_server") : nil,
                           keyboard: .URL, isError: problem == .server, leftToRight: true, capitalizes: false, id: "telegram_proxy_server")
            PhoneTextField(label: L("proxy_port"), text: $port, supporting: problem == .port ? L("proxy_bad_port") : nil,
                           keyboard: .numberPad, isError: problem == .port, leftToRight: true, id: "telegram_proxy_port")
            if type == .mtproto {
                PhoneTextField(label: L("proxy_secret"), text: $secret, supporting: problem == .secret ? L("proxy_bad_secret") : nil,
                               keyboard: .asciiCapable, isError: problem == .secret, leftToRight: true, capitalizes: false, id: "telegram_proxy_secret")
            } else {
                PhoneTextField(label: L("proxy_username"), text: $username, keyboard: .asciiCapable, leftToRight: true, capitalizes: false)
                PhoneTextField(label: L("proxy_password"), text: $password, leftToRight: true, capitalizes: false, secure: true)
            }
            if let note { Text(note).font(.caption).foregroundStyle(Color.phoneError) }
            if draft.problem == nil { ProxyTestRow(proxy: draft) }
            Button {
                showProblems = true
                guard draft.problem == nil else { return }
                let proxy = draft
                Task {
                    if await TelegramProxies.shared.save(proxy) == nil { onSaved() } else { note = L("proxy_save_failed") }
                }
            } label: { Text(key: "proxy_save") }
                .buttonStyle(PrimaryButtonStyle()).accessibilityIdentifier("telegram_proxy_save")
            if let onCancel { Button(action: onCancel) { Text(key: "proxy_cancel") }.buttonStyle(AccentTextButtonStyle()) }
        }
        .padding(18)
        .background(Color.phonePanel, in: RoundedRectangle(cornerRadius: 20))
        .onAppear {
            guard !loaded else { return }
            loaded = true
            if let start { fill(start) }
        }
    }
}

/// "Test": how long Telegram takes to answer through `proxy`. Nothing is saved.
private struct ProxyTestRow: View {
    let proxy: TelegramProxy
    @State private var testing = false
    @State private var result: Int64??

    var body: some View {
        HStack(spacing: 12) {
            Button {
                testing = true
                result = nil
                let proxy = proxy
                Task {
                    let ms = try? await TelegramProxies.shared.ping(proxy)
                    result = .some(ms)
                    testing = false
                }
            } label: { Text(key: testing ? "proxy_testing" : "proxy_test") }
                .buttonStyle(OutlinedButtonStyle()).fixedSize().disabled(testing).accessibilityIdentifier("telegram_proxy_test")
            if let result {
                if let ms = result {
                    Text(L("proxy_test_ok", Int(ms))).font(.caption).foregroundStyle(Color.phoneSuccess)
                } else {
                    Text(key: "proxy_test_failed").font(.caption).foregroundStyle(Color.phoneError)
                }
            }
        }
        .onChange(of: proxy) { result = nil }
    }
}

/// Scan the TV's "Get from phone" QR, seal the proxy to its key, send it to that TV.
private struct SendProxyToTv: View {
    let viewModel: PhoneViewModel
    let proxy: TelegramProxy
    let onDone: () -> Void
    @State private var status: String?
    @State private var busy = false
    @State private var sent = false
    @State private var scan = 0

    var body: some View {
        SectionCard(title: L("proxy_send_to_tv")) {
            Text(key: "proxy_send_steps").font(PhoneFont.bodyMedium).foregroundStyle(Color.phoneMuted)
            if !busy && !sent {
                PairingScanner { code in handle(code) }
                    .frame(height: 260).clipShape(RoundedRectangle(cornerRadius: 20)).id(scan)
            }
            if let status { Text(status).font(PhoneFont.bodyMedium).foregroundStyle(.white) }
            Button(action: onDone) { Text(key: "ui_done_11a676") }.buttonStyle(AccentTextButtonStyle())
        }
    }

    private func handle(_ code: String) {
        guard let link = ProxyTransfer.parseKeyLink(code) else { status = L("proxy_not_a_tv_code"); scan += 1; return }
        busy = true
        status = L("proxy_sending")
        let tvName = viewModel.tv.tvs.first { $0.deviceId == link.deviceId }?.name ?? L("proxy_the_tv")
        let catalog = viewModel.catalog
        let token = viewModel.pairing.accountToken
        let proxy = proxy
        Task {
            var result = CommandSend.failed
            if let token, !token.isEmpty, let sealed = try? ProxyTransfer.seal(link, proxy) {
                result = await catalog().postCommand(token: token, command: ProxyTransfer.command, targetDeviceId: link.deviceId,
                                                     arguments: [ProxyTransfer.argRequest: link.requestId, ProxyTransfer.argSealed: sealed])
            }
            // Never log the proxy or the sealed bytes.
            switch result {
            case .accepted: status = L("proxy_sent", tvName); sent = true
            case .targetGone: status = L("proxy_unknown_tv"); scan += 1
            case .failed: status = L("proxy_send_failed"); scan += 1
            }
            busy = false
        }
    }
}
