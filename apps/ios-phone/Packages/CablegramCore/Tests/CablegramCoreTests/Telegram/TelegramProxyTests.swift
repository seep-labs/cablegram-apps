import Foundation
import Testing
@testable import CablegramCore

// Port of Android `TelegramProxyTest.kt` (issue #242), plus the TDLib requests the proxy turns into.

@Suite struct TelegramProxyTests {
    let secret = "ee1603010200010001fc030386e24c3add636c6f75642e636c6f7564666c6172652e636f6d"

    @Test func readsMtprotoLinksInEveryFormTelegramSharesThem() {
        let expected = TelegramProxy(type: .mtproto, server: "proxy.example.org", port: 443, secret: secret)
        for link in [
            "tg://proxy?server=proxy.example.org&port=443&secret=\(secret)",
            "https://t.me/proxy?server=proxy.example.org&port=443&secret=\(secret)",
            "t.me/proxy?server=proxy.example.org&port=443&secret=\(secret)",
            "Try this one: https://telegram.me/proxy?port=443&secret=\(secret)&server=proxy.example.org thanks",
            "TG://PROXY?server=proxy.example.org&port=443&secret=\(secret)",
        ] { #expect(TelegramProxy.fromLink(link) == expected, "\(link)") }
    }

    @Test func readsSocksLinksWithAndWithoutCredentials() {
        #expect(TelegramProxy.fromLink("tg://socks?server=10.0.0.2&port=1080&user=me&pass=p%26ss%20word")
            == TelegramProxy(type: .socks5, server: "10.0.0.2", port: 1080, username: "me", password: "p&ss word"))
        #expect(TelegramProxy.fromLink("https://t.me/socks?server=s.example&port=9050") == TelegramProxy(type: .socks5, server: "s.example", port: 9050))
    }

    @Test func ignoresTextThatIsNoProxyLink() {
        for text in ["", "hello", "https://t.me/cablegram", "tg://resolve?domain=x", "tg://proxy?server=a.b", "tg://proxy?port=1&secret=\(secret)"] {
            #expect(TelegramProxy.fromLink(text) == nil, "\(text)")
        }
    }

    @Test func aBase64SecretKeepsItsPlusSigns() {
        let b64 = "7gAAAAAAAAAAAAAAAAAAAABnb29nbGUuY29t+/="
        #expect(TelegramProxy.fromLink("tg://proxy?server=a.b&port=1&secret=\(b64)")?.secret == b64)
    }

    @Test func checksWhatTdlibWouldReject() {
        let ok = TelegramProxy(type: .mtproto, server: "a.example", port: 443, secret: secret)
        #expect(ok.problem == nil)
        var p = ok; p.server = " "; #expect(p.problem == .server)
        p = ok; p.server = "https://a.example"; #expect(p.problem == .server)
        p = ok; p.port = 0; #expect(p.problem == .port)
        p = ok; p.port = 70000; #expect(p.problem == .port)
        p = ok; p.secret = "abc"; #expect(p.problem == .secret)
        p = ok; p.type = .socks5; p.secret = ""; #expect(p.problem == nil)
    }

    @Test func readsTheJsonAnAndroidPhoneSends() {
        // Exactly what Android's `TelegramProxy.toJson()` writes (TelegramProxyTest.kt).
        let android = #"{"type":"socks5","server":"s","port":1,"secret":"","username":"","password":"","enabled":true}"#
        #expect(TelegramProxy.fromJson(android) == TelegramProxy(type: .socks5, server: "s", port: 1))
        let proxy = TelegramProxy(type: .http, server: "h.example", port: 8080, username: "u", password: "p", enabled: false)
        #expect(TelegramProxy.fromJson(proxy.json) == proxy)
        #expect(TelegramProxy.fromJson("{nope") == nil)
    }

    @Test func showsIpv6ServersWithBrackets() {
        #expect(TelegramProxy(type: .socks5, server: "2001:db8::1", port: 443).address == "[2001:db8::1]:443")
    }

    @Test func aTvsQrLinkReadsBackAsTheSameKey() {
        let keys = PasswordSeal.newTvKeys()
        let link = ProxyTransfer.KeyLink(deviceId: "tv device/1", requestId: "req-1", publicKey: keys.publicKey)
        let text = ProxyTransfer.keyLink(link)
        #expect(text.hasPrefix("cablegram://proxy-key?"))
        #expect(ProxyTransfer.parseKeyLink(text) == link)
        #expect(ProxyTransfer.parseKeyLink("cablegram://pair?x=1") == nil)
        #expect(ProxyTransfer.parseKeyLink("cablegram://proxy-key?d=&r=x&k=AA") == nil)
    }

    @Test func onlyTheTvThatShowedTheKeyOpensTheProxy() throws {
        let keys = PasswordSeal.newTvKeys()
        let proxy = TelegramProxy(type: .socks5, server: "s.example", port: 1080, username: "u", password: "p", enabled: false)
        let sealed = try ProxyTransfer.seal(.init(deviceId: "tv", requestId: "req-1", publicKey: keys.publicKey), proxy)
        var on = proxy; on.enabled = true
        #expect(ProxyTransfer.open(keys, requestId: "req-1", sealed: sealed) == on)
        #expect(ProxyTransfer.open(keys, requestId: "req-2", sealed: sealed) == nil)
        #expect(ProxyTransfer.open(PasswordSeal.newTvKeys(), requestId: "req-1", sealed: sealed) == nil)
        #expect(PasswordSeal.open(keys, requestId: "req-1", sealed: sealed) == nil, "never taken for a two-step password")
    }

    @Test func aSavedProxyReachesOpenClientsAndOffConnectsDirectly() async {
        let proxies = TelegramProxies()
        let a = FakeTelegramApi(), b = FakeTelegramApi()
        proxies.attach(a); proxies.attach(b)
        let proxy = TelegramProxy(type: .socks5, server: "s.example", port: 1080)
        #expect(await proxies.save(proxy) == nil)
        var off = proxy; off.enabled = false
        #expect(await proxies.save(off) == nil)
        #expect(a.proxiesUsed == [proxy, nil] && b.proxiesUsed == [proxy, nil])
        #expect(proxies.saved == off && proxies.active == nil)
    }

    @Test func savingWritesOnlyToTheStoreItWasLoadedFrom() async {
        let store = InMemorySecretStore()
        let proxies = TelegramProxies()
        proxies.load(from: store)
        let proxy = TelegramProxy(type: .mtproto, server: "a.b", port: 443, secret: secret)
        await proxies.save(proxy)
        let reloaded = TelegramProxies()
        reloaded.load(from: store)
        #expect(reloaded.saved == proxy)
        await proxies.save(nil)
        #expect(store.read("telegram_proxy") == nil)
    }

    @Test func aPingGoesThroughARunningClient() async throws {
        let proxies = TelegramProxies()
        let open = FakeTelegramApi()
        open.pingMillis = 87
        proxies.attach(open)
        #expect(try await proxies.ping(TelegramProxy(type: .socks5, server: "s", port: 1)) == 87)
    }

    @Test func withoutAClientAProxyThatIsNotThereFailsInsteadOfWaiting() async {
        // Port 9 on loopback: nothing listens there.
        await #expect(throws: (any Error).self) {
            try await TelegramProxies().ping(TelegramProxy(type: .socks5, server: "127.0.0.1", port: 9))
        }
    }

    @Test func tdlibGetsTheProxyAsItsSchemaNamesIt() async throws {
        let td = FakeTd()
        td.handlers["getProxies"] = { _ in ["@type": "addedProxies", "proxies": [["@type": "addedProxy", "id": 7, "is_enabled": true,
            "proxy": ["@type": "proxy", "server": "old.example", "port": 1, "type": ["@type": "proxyTypeSocks5", "username": "", "password": ""]]]]] }
        let api = TdlibTelegramApi(transport: td)
        try await api.useProxy(TelegramProxy(type: .mtproto, server: "a.b", port: 443, secret: secret))
        #expect(td.sent("removeProxy").first?["proxy_id"] as? Int == 7)
        let added = try #require(td.sent("addProxy").first)
        #expect(added["enable"] as? Bool == true)
        let proxy = try #require(added["proxy"] as? [String: Any])
        #expect(proxy["@type"] as? String == "proxy" && proxy["server"] as? String == "a.b" && proxy["port"] as? Int == 443)
        #expect((proxy["type"] as? [String: Any])?["@type"] as? String == "proxyTypeMtproto")
        #expect((proxy["type"] as? [String: Any])?["secret"] as? String == secret)
    }

    @Test func tdlibIsLeftAloneWhenItAlreadyUsesTheProxy() async throws {
        let td = FakeTd()
        td.handlers["getProxies"] = { _ in ["@type": "addedProxies", "proxies": [["@type": "addedProxy", "id": 3, "is_enabled": true,
            "proxy": ["@type": "proxy", "server": "s", "port": 1, "type": ["@type": "proxyTypeSocks5", "username": "", "password": ""]]]]] }
        try await TdlibTelegramApi(transport: td).useProxy(TelegramProxy(type: .socks5, server: "s", port: 1))
        #expect(td.sent("removeProxy").isEmpty && td.sent("addProxy").isEmpty)
    }

    @Test func pingAnswersInMilliseconds() async throws {
        let td = FakeTd()
        td.handlers["pingProxy"] = { _ in ["@type": "seconds", "seconds": 0.25] }
        #expect(try await TdlibTelegramApi(transport: td).pingProxy(TelegramProxy(type: .socks5, server: "s", port: 1)) == 250)
    }
}
