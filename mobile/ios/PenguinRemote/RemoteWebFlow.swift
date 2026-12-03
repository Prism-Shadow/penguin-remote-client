import Foundation

enum RemoteWebFlow {
    static let goOrigin = "https://go.penguin.ooo"
    static let devicesPath = "/api/remote/devices"
    private static let landingPath = "/?page=remote"
    static let landingURL = URL(string: goOrigin + landingPath)!

    static var loginURL: URL {
        var parts = URLComponents(string: goOrigin + "/api/auth/oauth/login")!
        parts.queryItems = [URLQueryItem(name: "return_to", value: landingPath)]
        return parts.url!
    }

    static func isGo(_ url: URL) -> Bool {
        isHTTPS(url) && url.host?.lowercased() == "go.penguin.ooo"
    }

    static func isLanding(_ url: URL) -> Bool {
        isGo(url) && url.path == "/" && URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?.contains(URLQueryItem(name: "page", value: "remote")) == true
    }

    static func isLoginFailure(_ url: URL) -> Bool {
        isGo(url) && url.path == "/" && URLComponents(url: url, resolvingAgainstBaseURL: false)?
            .queryItems?.contains(where: { $0.name == "auth_error" }) == true
    }

    static func isTrustedLoginPage(_ url: URL) -> Bool {
        guard isHTTPS(url) else { return false }
        if isGo(url) { return url.path.hasPrefix("/api/auth/oauth/") }
        switch url.host?.lowercased() {
        case "qying.site", "github.com", "watcha.cn", "www.watcha.cn":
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

    static func tunnelURL(from data: Data) throws -> URL? {
        let result = try JSONDecoder().decode(DevicesResponse.self, from: data)
        return result.devices
            .filter { $0.status == "authorized" && $0.revokedAt == nil }
            .flatMap(\.tunnels)
            .filter { $0.status == "active" && $0.revokedAt == nil && $0.slotIndex > 0 }
            .sorted { $0.slotIndex < $1.slotIndex }
            .lazy.compactMap { tunnel -> URL? in
                guard let url = URL(string: tunnel.publicUrl), isHTTPS(url),
                      let host = url.host?.lowercased(), host.contains("."),
                      host == tunnel.publicHost.lowercased(), !isGo(url),
                      url.query == nil, url.fragment == nil else { return nil }
                return url
            }.first
    }

    private struct DevicesResponse: Decodable {
        let devices: [Device]
    }

    private struct Device: Decodable {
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
