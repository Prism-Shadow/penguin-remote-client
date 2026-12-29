import StoreKit
import SwiftUI

@MainActor
final class AppUpdateManager: ObservableObject {
    enum Notice: Equatable {
        case available(String)
        case message(String)
    }

    let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
    @Published private(set) var checking = false
    @Published private(set) var notice: Notice?
    private let defaults = UserDefaults.standard
    private var manual = false
    private let day: TimeInterval = 86400

    func check(manual userInitiated: Bool = false) {
        #if DEBUG
        guard userInitiated else { return }
        #endif
        guard notice == nil else { return }
        if userInitiated { manual = true }
        guard !checking else { return }
        let now = Date().timeIntervalSince1970
        if defaults.string(forKey: "updates.installed") != version {
            defaults.set(version, forKey: "updates.installed")
            defaults.removeObject(forKey: "updates.success")
            defaults.removeObject(forKey: "updates.attempt")
            defaults.removeObject(forKey: "updates.promptVersion")
        }
        if !manual && (recent("updates.success", now, day) || recent("updates.attempt", now, 1800)) { return }
        checking = true
        defaults.set(now, forKey: "updates.attempt")
        Task {
            defer {
                checking = false
                manual = false
            }
            do {
                #if !DEBUG
                guard case .verified(let transaction) = try await AppTransaction.shared else {
                    throw URLError(.cannotParseResponse)
                }
                guard transaction.environment == .production else {
                    if manual { message("update_beta") }
                    return
                }
                #endif
                let result = try await Self.lookup(installed: version)
                let finished = Date().timeIntervalSince1970
                defaults.set(finished, forKey: "updates.success")
                switch result {
                case .available(let remote):
                    if manual || defaults.string(forKey: "updates.promptVersion") != remote ||
                        !recent("updates.prompt", finished, day) {
                        notice = .available(remote)
                    }
                case .requiresSystem(let minimum):
                    if manual {
                        notice = .message(String(format: NSLocalizedString("update_requires_ios", comment: ""), minimum))
                    }
                case .current:
                    if manual { message("update_latest") }
                }
            } catch {
                if manual { message("update_failed") }
            }
        }
    }

    private func recent(_ key: String, _ now: TimeInterval, _ interval: TimeInterval) -> Bool {
        UpdatePolicy.recent(defaults.double(forKey: key), now: now, interval: interval)
    }

    private func message(_ key: String) {
        notice = .message(NSLocalizedString(key, comment: ""))
    }

    func dismiss() {
        if case .available(let remote) = notice {
            defaults.set(remote, forKey: "updates.promptVersion")
            defaults.set(Date().timeIntervalSince1970, forKey: "updates.prompt")
        }
        notice = nil
    }

    func openStore() {
        Task {
            let opened = await UIApplication.shared.open(URL(string: "https://apps.apple.com/app/id6843965446")!)
            if !opened { message("update_open_failed") }
        }
    }

    private nonisolated static func lookup(installed: String) async throws -> UpdatePolicy.Result {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        configuration.urlCredentialStorage = nil
        configuration.timeoutIntervalForResource = 8
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let url = URL(string: "https://itunes.apple.com/lookup?id=6843965446")!
        let (bytes, response) = try await session.bytes(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200,
              response.url?.scheme == "https", response.url?.host == url.host
        else { throw URLError(.badServerResponse) }
        var data = Data()
        for try await byte in bytes {
            guard data.count < 256 * 1024 else { throw URLError(.dataLengthExceedsMaximum) }
            data.append(byte)
        }
        return try UpdatePolicy.evaluate(data, installed: installed, system: ProcessInfo.processInfo.operatingSystemVersion)
    }
}
