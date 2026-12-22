import Foundation

/// A proxy for Cablegram's Telegram connection, for places where Telegram is blocked (issue #242). Port of Android `TelegramProxy`;
/// the JSON is the same, so a sealed proxy opens on either platform. Kept on the device only (`TelegramProxies`); it reaches another
/// device only when the owner sends it to their own TV, sealed to that TV.
public struct TelegramProxy: Codable, Equatable, Sendable {
    public enum Kind: String, Codable, CaseIterable, Sendable { case mtproto, socks5, http }
    public enum Problem: Equatable, Sendable { case server, port, secret }

    public var type: Kind
    public var server: String
    public var port: Int
    /// MTProto only: the proxy's secret, hex or base64 as Telegram links carry it.
    public var secret: String
    /// SOCKS5 and HTTP only, both optional.
    public var username: String
    public var password: String
    /// Off keeps the proxy saved but connects directly.
    public var enabled: Bool

    public init(type: Kind, server: String, port: Int, secret: String = "", username: String = "", password: String = "", enabled: Bool = true) {
        self.type = type; self.server = server; self.port = port; self.secret = secret
        self.username = username; self.password = password; self.enabled = enabled
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        type = try c.decode(Kind.self, forKey: .type)
        server = try c.decode(String.self, forKey: .server)
        port = try c.decode(Int.self, forKey: .port)
        secret = try c.decodeIfPresent(String.self, forKey: .secret) ?? ""
        username = try c.decodeIfPresent(String.self, forKey: .username) ?? ""
        password = try c.decodeIfPresent(String.self, forKey: .password) ?? ""
        enabled = try c.decodeIfPresent(Bool.self, forKey: .enabled) ?? true
    }

    /// What is wrong with it, or nil when TDLib can be given it. TDLib still checks the secret itself.
    public var problem: Problem? {
        if server.trimmingCharacters(in: .whitespaces).isEmpty || server.count > 253 || server.contains(where: { $0.isWhitespace || $0 == "/" }) { return .server }
        if !(1...65535).contains(port) { return .port }
        if type == .mtproto && !Self.validSecret(secret) { return .secret }
        return nil
    }

    /// "server:port", for lists and confirmations. Never logged.
    public var address: String { server.contains(":") ? "[\(server)]:\(port)" : "\(server):\(port)" }

    public var json: String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return (try? encoder.encode(self)).map { String(decoding: $0, as: UTF8.self) } ?? "{}"
    }

    public static func fromJson(_ text: String) -> TelegramProxy? { try? JSONDecoder().decode(TelegramProxy.self, from: Data(text.utf8)) }

    /// Hex (32 characters, or longer with the dd/ee prefixes) or base64url, as Telegram's own apps accept.
    static func validSecret(_ secret: String) -> Bool {
        let s = secret.trimmingCharacters(in: .whitespaces)
        guard (32...512).contains(s.count) else { return false }
        let hex = s.allSatisfy { $0.isHexDigit }
        let base64 = s.allSatisfy { ($0.isASCII && ($0.isLetter || $0.isNumber)) || "-_+/=".contains($0) }
        return hex || base64
    }

    /// A proxy from a Telegram proxy link: `tg://proxy?server=…&port=…&secret=…`, `tg://socks?server=…&port=…&user=…&pass=…`, or the
    /// same as `https://t.me/proxy?…` / `t.me/socks?…` (telegram.me too). Text around the link is ignored. Nil when there is none.
    public static func fromLink(_ text: String) -> TelegramProxy? {
        let pattern = #"(?i)(?:tg://|tg:|(?:https?://)?(?:www\.)?(?:t|telegram)\.me/)(proxy|socks)\?(\S+)"#
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
              let kindRange = Range(match.range(at: 1), in: text), let queryRange = Range(match.range(at: 2), in: text) else { return nil }
        let kind = text[kindRange].lowercased()
        let query = String(text[queryRange]).split(separator: "#", maxSplits: 1).first.map(String.init) ?? ""
        var params: [String: String] = [:]
        for part in query.split(separator: "&") where !part.isEmpty {
            let pieces = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            let key = String(pieces[0]).lowercased()
            let raw = pieces.count > 1 ? String(pieces[1]) : ""
            // Form decoding, as Android's URLDecoder: '+' is a space.
            params[key] = raw.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? ""
        }
        let server = (params["server"] ?? "").trimmingCharacters(in: .whitespaces)
        guard !server.isEmpty, let port = Int((params["port"] ?? "").trimmingCharacters(in: .whitespaces)) else { return nil }
        if kind == "proxy" {
            // A base64 secret's '+' became ' ' above; put it back.
            let secret = (params["secret"] ?? "").trimmingCharacters(in: .whitespaces).replacingOccurrences(of: " ", with: "+")
            return TelegramProxy(type: .mtproto, server: server, port: port, secret: secret)
        }
        return TelegramProxy(type: .socks5, server: server, port: port, username: params["user"] ?? "", password: params["pass"] ?? "")
    }
}

/// The device's Telegram proxy, and the Telegram clients that should use it. A client attaches when it starts and gets the saved
/// proxy once TDLib has its parameters; a change reaches the open ones at once. Port of Android `TelegramProxies`.
public final class TelegramProxies: @unchecked Sendable {
    public static let shared = TelegramProxies()

    private let lock = NSLock()
    private var store: SecretStoring?
    private var current: TelegramProxy?
    private var clients: [ObjectIdentifier: WeakClient] = [:]
    private var observers: [UUID: @Sendable (TelegramProxy?) -> Void] = [:]

    private final class WeakClient { weak var api: AnyObject?; init(_ api: AnyObject) { self.api = api } }
    private static let key = "telegram_proxy"

    public init() {}

    /// Reads the saved proxy from `store` (the Keychain in the app); call once when the app starts, before any Telegram client.
    public func load(from store: SecretStoring) {
        let saved = store.read(Self.key).flatMap(TelegramProxy.fromJson)
        lock.withLock { self.store = store; current = saved }
    }

    /// The saved proxy, on or off; nil when there is none.
    public var saved: TelegramProxy? { lock.withLock { current } }
    /// The proxy Telegram connections go through now.
    public var active: TelegramProxy? { saved.flatMap { $0.enabled ? $0 : nil } }

    /// Called with the saved proxy whenever it changes; returns a token for `removeObserver`.
    @discardableResult
    public func observe(_ body: @escaping @Sendable (TelegramProxy?) -> Void) -> UUID {
        let id = UUID()
        lock.withLock { observers[id] = body }
        return id
    }

    public func removeObserver(_ id: UUID) { _ = lock.withLock { observers.removeValue(forKey: id) } }

    /// Saves `proxy` (nil removes it) and switches the open clients over. Returns the first client's error, if any.
    @discardableResult
    public func save(_ proxy: TelegramProxy?) async -> Error? {
        let (store, notify) = lock.withLock { () -> (SecretStoring?, [@Sendable (TelegramProxy?) -> Void]) in
            current = proxy
            return (self.store, Array(observers.values))
        }
        store?.write(Self.key, proxy?.json)
        notify.forEach { $0(proxy) }
        let wanted = proxy.flatMap { $0.enabled ? $0 : nil }
        var failure: Error?
        for api in openClients() {
            do { try await withTimeout(seconds: Self.pingTimeout) { try await api.useProxy(wanted) } } catch { if failure == nil { failure = error } }
        }
        return failure
    }

    func attach(_ api: TelegramApi & AnyObject) { lock.withLock { clients[ObjectIdentifier(api)] = WeakClient(api) } }
    func detach(_ api: TelegramApi & AnyObject) { _ = lock.withLock { clients.removeValue(forKey: ObjectIdentifier(api)) } }

    private func openClients() -> [TelegramApi] {
        lock.withLock {
            clients = clients.filter { $0.value.api != nil }
            return clients.values.compactMap { $0.api as? TelegramApi }
        }
    }

    /// How long Telegram takes to answer through `proxy`, in milliseconds. A running client asks TDLib, which also checks an MTProto
    /// proxy end to end; with none, `ProxyProbe` asks the proxy itself. Fails after `pingTimeout` seconds rather than waiting forever.
    public func ping(_ proxy: TelegramProxy) async throws -> Int64 {
        if let open = openClients().first {
            let api = open as any TelegramApi
            return try await withTimeout(seconds: Self.pingTimeout) { try await api.pingProxy(proxy) }
        }
        return try await ProxyProbe.probe(proxy, timeout: Self.pingTimeout - 1)
    }

    public static let pingTimeout: Double = 15
}

/// Moving a proxy from the phone to the owner's TV without the control plane being able to read it. Port of Android `ProxyTransfer`:
/// the TV shows a one-time key as a QR, the phone seals the proxy to it (`PasswordSeal`, request ids prefixed "proxy:") and sends it as
/// the `telegram_proxy` command to that TV, which asks before using it.
public enum ProxyTransfer {
    public static let command = "telegram_proxy"
    public static let argRequest = "request_id"
    public static let argSealed = "sealed"

    public struct KeyLink: Equatable, Sendable {
        public let deviceId: String
        public let requestId: String
        /// Base64 SPKI, as `PasswordSeal.TvKeys.publicKey`.
        public let publicKey: String
        public init(deviceId: String, requestId: String, publicKey: String) { self.deviceId = deviceId; self.requestId = requestId; self.publicKey = publicKey }
    }

    public static func keyLink(_ link: KeyLink) -> String {
        func enc(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: "-._~"))) ?? s }
        let key = (Data(base64Encoded: link.publicKey) ?? Data()).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        return "cablegram://proxy-key?d=\(enc(link.deviceId))&r=\(enc(link.requestId))&k=\(key)"
    }

    public static func parseKeyLink(_ text: String) -> KeyLink? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("cablegram://proxy-key?") else { return nil }
        var params: [String: String] = [:]
        for part in trimmed.dropFirst("cablegram://proxy-key?".count).split(separator: "&") {
            let pieces = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            params[String(pieces[0])] = pieces.count > 1 ? (String(pieces[1]).replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? "") : ""
        }
        var b64 = (params["k"] ?? "").replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64 += "=" }
        guard let device = params["d"], !device.isEmpty, let request = params["r"], !request.isEmpty,
              let key = Data(base64Encoded: b64), !key.isEmpty else { return nil }
        return KeyLink(deviceId: device, requestId: request, publicKey: key.base64EncodedString())
    }

    /// Phone: the proxy sealed for the TV that showed `link`. Sent turned on: the TV asks before it uses it.
    public static func seal(_ link: KeyLink, _ proxy: TelegramProxy) throws -> String {
        var on = proxy
        on.enabled = true
        return try PasswordSeal.seal(tvPublicKey: link.publicKey, requestId: "proxy:\(link.requestId)", password: on.json)
    }

    /// TV (and tests): the proxy, or nil when `sealed` wasn't made for these keys and `requestId`, or isn't a proxy.
    public static func open(_ keys: PasswordSeal.TvKeys, requestId: String, sealed: String) -> TelegramProxy? {
        PasswordSeal.open(keys, requestId: "proxy:\(requestId)", sealed: sealed).flatMap(TelegramProxy.fromJson).flatMap { $0.problem == nil ? $0 : nil }
    }
}
