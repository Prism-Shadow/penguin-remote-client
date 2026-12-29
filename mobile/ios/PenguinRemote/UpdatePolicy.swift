import Foundation

enum UpdatePolicy {
    enum Result: Equatable {
        case current
        case available(String)
        case requiresSystem(String)
    }

    private struct Lookup: Decodable {
        struct App: Decodable {
            let trackId: Int64
            let bundleId: String
            let version: String
            let minimumOsVersion: String
        }
        let resultCount: Int
        let results: [App]
    }

    private static func components(_ version: String) throws -> [Int] {
        let parts = version.split(separator: ".", omittingEmptySubsequences: false)
        guard (1...3).contains(parts.count) else { throw URLError(.cannotParseResponse) }
        return try parts.map { part in
            guard !part.isEmpty, part.utf8.allSatisfy({ (48...57).contains($0) }), let value = Int(part)
            else { throw URLError(.cannotParseResponse) }
            return value
        } + Array(repeating: 0, count: 3 - parts.count)
    }

    static func evaluate(_ data: Data, installed: String, system: OperatingSystemVersion) throws -> Result {
        let lookup = try JSONDecoder().decode(Lookup.self, from: data)
        guard lookup.resultCount == 1, lookup.results.count == 1, let app = lookup.results.first,
              app.trackId == 6843965446, app.bundleId == "ooo.penguin.remote"
        else { throw URLError(.cannotParseResponse) }
        let local = try components(installed)
        let remote = try components(app.version)
        let minimum = try components(app.minimumOsVersion)
        guard local.lexicographicallyPrecedes(remote) else { return .current }
        let device = [system.majorVersion, system.minorVersion, system.patchVersion]
        return device.lexicographicallyPrecedes(minimum) ? .requiresSystem(app.minimumOsVersion) : .available(app.version)
    }

    static func recent(_ previous: TimeInterval, now: TimeInterval, interval: TimeInterval) -> Bool {
        previous > 0 && (0..<interval).contains(now - previous)
    }
}
