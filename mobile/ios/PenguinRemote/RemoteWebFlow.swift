import Foundation

enum RemoteWebFlow {
    static let goOrigin = "https://go.penguin.ooo"
    static let devicesPath = "/api/remote/devices"
    private static let authCenterHost = "qying.site"
    private static let landingPath = "/?page=remote"
    static let landingURL = URL(string: goOrigin + landingPath)!

    static var loginURL: URL {
        var parts = URLComponents(string: goOrigin + "/api/auth/oauth/login")!
        parts.queryItems = [URLQueryItem(name: "return_to", value: landingPath)]
        return parts.url!
    }

    static func authCenterLanguageCookie(_ locale: String) -> HTTPCookie? {
        let language = locale == "zh-CN" ? "zh-CN" : "en"
        let origin = URL(string: "https://\(authCenterHost)/")!
        let value = "auth_language=\(language); Path=/; Secure; HttpOnly; SameSite=Lax"
        return HTTPCookie.cookies(withResponseHeaderFields: ["Set-Cookie": value], for: origin).first
    }

    static func isSavedAuthCenterLanguageCookie(_ cookie: HTTPCookie) -> Bool {
        cookie.name == "auth_language" &&
            (cookie.domain == authCenterHost || cookie.domain == "." + authCenterHost) &&
            cookie.path == "/" && cookie.expiresDate != nil &&
            (cookie.value == "en" || cookie.value == "zh-CN")
    }

    static func isGo(_ url: URL) -> Bool {
        isHTTPS(url) && url.host?.lowercased() == "go.penguin.ooo"
    }

    static func isLanding(_ url: URL) -> Bool {
        isGo(url) && url.path == "/" && URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?.contains(URLQueryItem(name: "page", value: "remote")) == true
    }

    static func isLoginCallback(_ url: URL) -> Bool {
        isGo(url) && url.path == "/api/auth/oauth/callback"
    }

    static func isLoginFailure(_ url: URL) -> Bool {
        isGo(url) && url.path == "/" && URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?.contains(where: { $0.name == "auth_error" }) == true
    }

    static func isTrustedLoginPage(_ url: URL) -> Bool {
        guard isHTTPS(url) else { return false }
        if isGo(url) { return url.path.hasPrefix("/api/auth/oauth/") }
        switch url.host?.lowercased() {
        case authCenterHost, "github.com", "watcha.cn", "www.watcha.cn":
            return true
        default:
            return false
        }
    }

    static func isGatewayLogin(_ url: URL, for target: URL) -> Bool {
        guard isGo(url), url.path == "/api/auth/oauth/login",
              let returnTo = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                .queryItems?.first(where: { $0.name == "return_to" })?.value,
              let destination = URL(string: returnTo) else { return false }
        return isSameOrigin(destination, as: target)
    }

    static func isSameOrigin(_ url: URL, as target: URL) -> Bool {
        isHTTPS(url) && url.host?.lowercased() == target.host?.lowercased()
    }

    static func isBrowserLink(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http",
              let host = url.host?.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: ".")),
              !host.isEmpty, url.user == nil, url.password == nil else { return false }
        return host != "localhost" && !host.hasSuffix(".localhost") && !host.hasPrefix("127.")
            && host != "[::1]" && host != "::1" && host != "0.0.0.0"
    }

    private static func isHTTPS(_ url: URL) -> Bool {
        url.scheme == "https" && url.host != nil && url.user == nil && url.password == nil
            && (url.port == nil || url.port == 443)
    }

    struct TunnelSelection {
        let url: URL
        let deviceId: String?
    }

    static func completionPushReady(from data: Data, deviceId: String) -> Bool {
        guard let result = try? JSONDecoder().decode(DevicesResponse.self, from: data) else { return false }
        return result.devices.contains { $0.deviceId == deviceId && $0.status == "authorized" && $0.revokedAt == nil && $0.completionPushReady == true }
    }

    static func tunnelURL(from data: Data, deviceId: String? = nil) throws -> URL? {
        try tunnelSelection(from: data, deviceId: deviceId)?.url
    }

    static func tunnelSelection(from data: Data, deviceId: String? = nil) throws -> TunnelSelection? {
        let result = try JSONDecoder().decode(DevicesResponse.self, from: data)
        let authorizedDevices: [Device] = result.devices.filter { device in
            device.status == "authorized" && device.revokedAt == nil
                && (deviceId == nil || device.deviceId == deviceId)
        }
        let deviceTunnels: [(deviceId: String?, tunnel: Tunnel)] = authorizedDevices.flatMap { device in
            device.tunnels.map { tunnel in (deviceId: device.deviceId, tunnel: tunnel) }
        }
        let activeTunnels: [(deviceId: String?, tunnel: Tunnel)] = deviceTunnels.filter { candidate in
            candidate.tunnel.status == "active" && candidate.tunnel.revokedAt == nil
                && candidate.tunnel.slotIndex > 0
        }
        let orderedTunnels: [(deviceId: String?, tunnel: Tunnel)] = activeTunnels.sorted { first, second in
            first.tunnel.slotIndex < second.tunnel.slotIndex
        }
        for candidate in orderedTunnels {
            let tunnel = candidate.tunnel
            guard let url = URL(string: tunnel.publicUrl), isHTTPS(url),
                  let host = url.host?.lowercased(), host.contains("."),
                  host == tunnel.publicHost.lowercased(), !isGo(url),
                  url.query == nil, url.fragment == nil else { continue }
            return TunnelSelection(url: url, deviceId: candidate.deviceId)
        }
        return nil
    }

    private struct DevicesResponse: Decodable {
        let devices: [Device]
    }

    private struct Device: Decodable {
        let deviceId: String?
        let completionPushReady: Bool?
        let status: String
        let revokedAt: String?
        let tunnels: [Tunnel]
    }

    private struct Tunnel: Decodable {
        let status: String
        let revokedAt: String?
        let slotIndex: Int
        let publicHost: String
        let publicUrl: String
    }
}
