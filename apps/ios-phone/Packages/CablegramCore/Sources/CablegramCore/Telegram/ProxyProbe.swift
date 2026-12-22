import Foundation
import Network

/// "Test" without a running Telegram client (before sign-in, or before TDLib has its parameters): asks the proxy itself to reach
/// Telegram. Port of Android `ProxyProbe`. SOCKS5 and HTTP proxies are asked to connect to one of Telegram's data centres, so a pass
/// means Telegram is reachable through them. An MTProto proxy speaks Telegram's own protocol, which only TDLib does: there a pass means
/// the proxy answers.
public enum ProxyProbe {
    /// Telegram's data centre 2, the one TDLib starts with.
    public static let telegramDc = "149.154.167.51"
    public static let telegramPort = 443

    public struct Failure: Error, Sendable { public let reason: String }

    /// Milliseconds until the proxy confirmed the connection; throws when it didn't within `timeout` seconds.
    public static func probe(_ proxy: TelegramProxy, timeout: Double = 10, target: (host: String, port: Int) = (telegramDc, telegramPort)) async throws -> Int64 {
        let started = DispatchTime.now()
        guard let port = NWEndpoint.Port(rawValue: UInt16(clamping: proxy.port)) else { throw Failure(reason: "port") }
        let connection = Link(NWConnection(host: NWEndpoint.Host(proxy.server.trimmingCharacters(in: .whitespaces)), port: port, using: .tcp))
        defer { connection.cancel() }
        try await withTimeout(seconds: timeout) {
            try await connection.open()
            switch proxy.type {
            case .mtproto: break
            case .socks5: try await socks5(connection, proxy, target)
            case .http: try await httpConnect(connection, proxy, target)
            }
        }
        return Int64((DispatchTime.now().uptimeNanoseconds - started.uptimeNanoseconds) / 1_000_000)
    }

    private static func socks5(_ link: Link, _ proxy: TelegramProxy, _ target: (host: String, port: Int)) async throws {
        let withPassword = !proxy.username.isEmpty
        try await link.send(withPassword ? [5, 2, 0, 2] : [5, 1, 0])
        let greeting = try await link.receive(2)
        guard greeting[0] == 5 else { throw Failure(reason: "not a SOCKS5 proxy") }
        switch greeting[1] {
        case 0: break
        case 2:
            let user = Array(proxy.username.utf8), pass = Array(proxy.password.utf8)
            try await link.send([1, UInt8(clamping: user.count)] + user + [UInt8(clamping: pass.count)] + pass)
            guard try await link.receive(2)[1] == 0 else { throw Failure(reason: "proxy refused the username or password") }
        default: throw Failure(reason: "proxy wants an unsupported sign-in")
        }
        let host = Array(target.host.utf8)
        try await link.send([5, 1, 0, 3, UInt8(clamping: host.count)] + host + [UInt8(target.port >> 8), UInt8(target.port & 0xFF)])
        let reply = try await link.receive(4)
        guard reply[1] == 0 else { throw Failure(reason: "proxy couldn't reach Telegram (\(reply[1]))") }
    }

    private static func httpConnect(_ link: Link, _ proxy: TelegramProxy, _ target: (host: String, port: Int)) async throws {
        let authority = "\(target.host):\(target.port)"
        let auth = proxy.username.isEmpty ? "" : "Proxy-Authorization: Basic \(Data("\(proxy.username):\(proxy.password)".utf8).base64EncodedString())\r\n"
        try await link.send(Array("CONNECT \(authority) HTTP/1.1\r\nHost: \(authority)\r\n\(auth)\r\n".utf8))
        let head = String(decoding: try await link.receive(12), as: UTF8.self)  // "HTTP/1.1 200"
        guard head.split(separator: " ").dropFirst().first == "200" else { throw Failure(reason: "proxy couldn't reach Telegram (\(head))") }
    }

    /// An `NWConnection` with async open/send/receive.
    private final class Link: @unchecked Sendable {
        let connection: NWConnection
        init(_ connection: NWConnection) { self.connection = connection }

        func open() async throws {
            try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
                let once = Once()
                connection.stateUpdateHandler = { state in
                    switch state {
                    case .ready: once.run { done.resume() }
                    case .failed(let error): once.run { done.resume(throwing: error) }
                    case .waiting(let error): once.run { done.resume(throwing: error) }
                    case .cancelled: once.run { done.resume(throwing: Failure(reason: "cancelled")) }
                    default: break
                    }
                }
                connection.start(queue: .global())
            }
        }

        func send(_ bytes: [UInt8]) async throws {
            try await withCheckedThrowingContinuation { (done: CheckedContinuation<Void, Error>) in
                connection.send(content: Data(bytes), completion: .contentProcessed { error in
                    if let error { done.resume(throwing: error) } else { done.resume() }
                })
            }
        }

        func receive(_ count: Int) async throws -> [UInt8] {
            try await withCheckedThrowingContinuation { (done: CheckedContinuation<[UInt8], Error>) in
                connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, error in
                    if let data, data.count == count { done.resume(returning: Array(data)) }
                    else { done.resume(throwing: error ?? Failure(reason: "proxy closed the connection")) }
                }
            }
        }

        func cancel() { connection.cancel() }
    }

    private final class Once: @unchecked Sendable {
        private let lock = NSLock()
        private var done = false
        func run(_ body: () -> Void) {
            let first = lock.withLock { () -> Bool in defer { done = true }; return !done }
            if first { body() }
        }
    }
}
