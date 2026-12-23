import UIKit
import UserNotifications
import WebKit

@MainActor
final class CompletionNotifications: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    static let bridge = "PenguinRemoteCompletion"
    nonisolated private static let enabledTag = "penguin-notifications-enabled"
    private static let taskPrefix = "penguin-task-"
    private let center = UNUserNotificationCenter.current()
    private var pendingPage: URL?
    private var requestingAuthorization = false
    private let defaults = UserDefaults.standard
    private var pushToken: String?
    private var enabled = UserDefaults.standard.bool(forKey: "push.enabled")
    private var pushReady = false
    private var capabilityUntil = Date.distantPast
    private var providerUntil = Date.distantPast
    private var nextRenewal = Date.distantPast
    private var retryAt = Date.distantPast
    private var retryDelay: TimeInterval = 20
    private var currentDevice: String?
    private var capabilityTask: Task<Void, Never>?
    private var generation = 0
    private var ownsCapability: Bool { pushReady && signedIn && enabled && min(providerUntil, capabilityUntil) > Date() }
    private var syncTask: Task<Void, Never>?
    private var needsSync = false
    private var signedIn = false
    private var pendingRemote: (String, String)?
    private var pendingTapAccount: String?
    private var pendingTapBinding: String?
    var openRemoteConversation: ((String, String) -> Void)? {
        didSet {
            if let pendingRemote, let openRemoteConversation {
                self.pendingRemote = nil
                openRemoteConversation(pendingRemote.0, pendingRemote.1)
            }
        }
    }

    private var pushEnvironment: String {
        #if PUSH_PRODUCTION
        return "production"
        #else
        return "sandbox"
        #endif
    }

    private var installationId: String {
        if let id = defaults.string(forKey: "push.installation") { return id }
        let id = UUID().uuidString
        defaults.set(id, forKey: "push.installation")
        return id
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        let token = deviceToken.map { String(format: "%02x", $0) }.joined()
        if token != pushToken {
            generation += 1
            pushReady = false
            providerUntil = .distantPast
            nextRenewal = .distantPast
            retryAt = .distantPast
            defaults.removeObject(forKey: "push.invalidToken")
            defaults.removeObject(forKey: "push.invalidTokenRefreshAt")
        }
        pushToken = token
        synchronize()
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        pushReady = false
        providerUntil = .distantPast
    }

    func beginProbe() {
        generation += 1
        pushReady = false
        providerUntil = .distantPast
        retryAt = .distantPast
        capabilityUntil = .distantPast
    }

    func confirmTap(account: String?) -> Bool {
        defer { pendingTapAccount = nil; pendingTapBinding = nil }
        return account != nil && account == pendingTapAccount && pendingTapBinding != nil && pendingTapBinding == defaults.string(forKey: "push.bindingId")
    }

    func authenticated(device: String?, account: String?) {
        beginProbe()
        if let account, let old = defaults.string(forKey: "push.account"), account != old { retireBinding() }
        if currentDevice != device { capabilityUntil = .distantPast }
        currentDevice = device
        signedIn = true
        UIApplication.shared.registerForRemoteNotifications()
        synchronize()
        startCapabilityPoll()
    }

    private func startCapabilityPoll() {
        guard capabilityTask == nil else { return }
        capabilityTask = Task {
            repeat {
                await retryRevocations()
                if signedIn {
                    await refreshBinding()
                    await refreshCapability()
                }
                try? await Task.sleep(for: .seconds(20))
            } while !Task.isCancelled
        }
    }

    private func refreshCapability() async {
        guard let device = currentDevice, let cookie = await accountCookie() else { return }
        let expected = generation
        var request = URLRequest(url: URL(string: RemoteWebFlow.goOrigin + "/api/remote/devices")!)
        request.setValue(cookie, forHTTPHeaderField: "Cookie")
        let session = pushSession()
        defer { session.finishTasksAndInvalidate() }
        let ready: Bool
        do {
            let (data, response) = try await session.data(for: request)
            ready = (response as? HTTPURLResponse)?.statusCode == 200 && RemoteWebFlow.completionPushReady(from: data, deviceId: device)
        } catch { ready = false }
        if signedIn && generation == expected && currentDevice == device {
            capabilityUntil = ready ? Date().addingTimeInterval(30) : .distantPast
        }
    }

    private func clearProvider() {
        pushReady = false
        providerUntil = .distantPast
    }

    private func registrationFailed(_ expected: Int) {
        guard generation == expected else { return }
        clearProvider()
        retryAt = Date().addingTimeInterval(retryDelay)
        retryDelay = min(retryDelay * 2, 300)
    }

    private func scheduleRecovery() {
        guard signedIn, Date() >= retryAt, syncTask == nil else { return }
        retryAt = Date().addingTimeInterval(retryDelay)
        synchronize()
    }

    private func applyProvider(_ response: [String: Any], requested: Bool, token: String) {
        let invalid = response["tokenInvalid"] as? Bool == true
        let now = Date()
        let lease = (response["leaseExpiresAt"] as? NSNumber).map { Date(timeIntervalSince1970: $0.doubleValue / 1000) }
        pushReady = requested && !invalid && response["providerConfigured"] as? Bool == true
            && response["enabled"] as? Bool == true && (lease.map { $0 > now } ?? true)
        providerUntil = pushReady ? min(now.addingTimeInterval(60), lease ?? .distantFuture) : .distantPast
        if let lease { nextRenewal = lease.addingTimeInterval(-86_400) }
        else if nextRenewal == .distantPast { nextRenewal = now.addingTimeInterval(3_600) }
        if invalid, defaults.string(forKey: "push.invalidToken") != token ||
            now.timeIntervalSince1970 >= defaults.double(forKey: "push.invalidTokenRefreshAt") {
            defaults.set(token, forKey: "push.invalidToken")
            defaults.set(now.timeIntervalSince1970 + 300, forKey: "push.invalidTokenRefreshAt")
            UIApplication.shared.unregisterForRemoteNotifications()
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    private func refreshBinding() async {
        let expected = generation
        guard pushToken != nil else { clearProvider(); return }
        guard let id = defaults.string(forKey: "push.installation"),
              let binding = defaults.string(forKey: "push.bindingId"),
              let account = defaults.string(forKey: "push.account"),
              let token = pushToken, defaults.string(forKey: "push.registeredToken") == token, let cookie = await accountCookie() else {
            guard generation == expected else { return }
            clearProvider()
            scheduleRecovery()
            return
        }
        guard signedIn, generation == expected, syncTask == nil else { return }
        let reply = await writePush("status", body: ["installationId": id], cookie: cookie, accountId: account)
        let currentCookie = await accountCookie()
        guard signedIn, generation == expected,
              defaults.string(forKey: "push.bindingId") == binding, syncTask == nil else { return }
        guard currentCookie == cookie else { clearProvider(); scheduleRecovery(); return }
        guard let response = reply?.body, reply?.status == 200, response["bindingId"] as? String == binding else {
            clearProvider()
            scheduleRecovery()
            return
        }
        let allowed = await permission() == "granted"
        guard signedIn, generation == expected, syncTask == nil,
              defaults.string(forKey: "push.bindingId") == binding else { return }
        let requested = enabled && allowed
        applyProvider(response, requested: requested, token: token)
        if response["enabled"] as? Bool != requested || Date() >= nextRenewal {
            scheduleRecovery()
        }
    }

    private func synchronize(settingsOnly: Bool = false) {
        guard signedIn, let token = pushToken else { return }
        if syncTask != nil {
            needsSync = true
            return
        }
        needsSync = false
        let expected = generation
        syncTask = Task {
            defer {
                syncTask = nil
                if signedIn && needsSync { synchronize() }
            }
            guard let cookie = await accountCookie(), let account = await fetchAccount(cookie) else {
                registrationFailed(expected)
                return
            }
            guard signedIn, generation == expected else { return }
            if let oldAccount = defaults.string(forKey: "push.account"), oldAccount != account.id {
                retireBinding()
            }
            defaults.set(account.id, forKey: "push.account")
            let allowed = await permission() == "granted"
            guard signedIn, generation == expected else { return }
            let requested = enabled && allowed
            var id = installationId
            let environment = pushEnvironment
            func registration() -> [String: Any] {
                var body: [String: Any] = [
                    "installationId": id, "platform": "ios", "token": token,
                    "environment": environment, "enabled": requested
                ]
                if let revision = defaults.string(forKey: "push.revision") { body["previousRevision"] = revision }
                return body
            }
            var reply = await writePush("register", body: registration(), cookie: cookie, accountId: account.id)
            if reply?.status == 409 {
                let status = await writePush("status", body: ["installationId": id], cookie: cookie, accountId: account.id)
                guard signedIn, generation == expected else { return }
                if status?.status == 200, let revision = status?.body?["revision"] as? String {
                    defaults.set(revision, forKey: "push.revision")
                    reply = await writePush("register", body: registration(), cookie: cookie, accountId: account.id)
                } else if status?.status == 404 {
                    retireBinding()
                    id = installationId
                    defaults.set(account.id, forKey: "push.account")
                    reply = await writePush("register", body: registration(), cookie: cookie, accountId: account.id)
                }
            }
            let binding = reply?.body?["bindingId"] as? String
            let currentCookie = await accountCookie()
            guard signedIn, generation == expected, currentCookie == cookie else {
                if let binding, !signedIn || defaults.string(forKey: "push.installation") != id { queueRevocation(id, binding) }
                return
            }
            if let response = reply?.body, let revision = response["revision"] as? String, let binding {
                defaults.set(revision, forKey: "push.revision")
                defaults.set(binding, forKey: "push.bindingId")
                defaults.set(token, forKey: "push.registeredToken")
                applyProvider(response, requested: requested, token: token)
                if response["leaseExpiresAt"] == nil { nextRenewal = Date().addingTimeInterval(3_600) }
                retryAt = .distantPast
                retryDelay = 20
            } else { registrationFailed(expected) }
            if signedIn && ((enabled && allowed) != requested || pushToken != token) { needsSync = true }
            await retryRevocations()
            await refreshCapability()
        }
    }

    private func accountCookie() async -> String? {
        let cookies = await WKWebsiteDataStore.default().httpCookieStore.allCookies()
        let accountCookies = cookies.filter { $0.domain == "go.penguin.ooo" || $0.domain == ".go.penguin.ooo" || $0.domain == ".penguin.ooo" }
        guard accountCookies.contains(where: { $0.name == "relay_session" }) else { return nil }
        return HTTPCookie.requestHeaderFields(with: accountCookies)["Cookie"]
    }

    private func pushSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 8
        config.httpShouldSetCookies = false
        return URLSession(configuration: config, delegate: PushRedirectGuard(), delegateQueue: nil)
    }

    private func fetchAccount(_ cookie: String) async -> (id: String, csrf: String)? {
        let session = pushSession()
        defer { session.finishTasksAndInvalidate() }
        var get = URLRequest(url: URL(string: RemoteWebFlow.goOrigin + "/api/session")!)
        get.setValue(cookie, forHTTPHeaderField: "Cookie")
        do {
            let (data, result) = try await session.data(for: get)
            guard (result as? HTTPURLResponse)?.statusCode == 200,
                  let account = try JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let csrf = account["csrfToken"] as? String,
                  let user = account["user"] as? [String: Any], let id = user["id"] else { return nil }
            return (String(describing: id), csrf)
        } catch { return nil }
    }

    private struct PushReply {
        let status: Int
        let body: [String: Any]?
    }

    private func writePush(_ action: String, body: [String: Any], cookie: String?, accountId: String? = nil) async -> PushReply? {
        let origin = RemoteWebFlow.goOrigin
        let session = pushSession()
        defer { session.finishTasksAndInvalidate() }
        for _ in 0..<2 {
            do {
                var post = URLRequest(url: URL(string: origin + "/api/remote/push/devices/" + action)!)
                post.httpMethod = "POST"
                post.setValue("application/json", forHTTPHeaderField: "Content-Type")
                post.setValue(origin, forHTTPHeaderField: "Origin")
                if let cookie {
                    guard let account = await fetchAccount(cookie), account.id == accountId else { return nil }
                    post.setValue(account.csrf, forHTTPHeaderField: "x-csrf-token")
                    post.setValue(cookie, forHTTPHeaderField: "Cookie")
                }
                post.httpBody = try JSONSerialization.data(withJSONObject: body)
                let (reply, status) = try await session.data(for: post)
                guard let code = (status as? HTTPURLResponse)?.statusCode else { return nil }
                if code == 403, cookie != nil { continue }
                return PushReply(status: code, body: (try? JSONSerialization.jsonObject(with: reply)) as? [String: Any])
            } catch { return nil }
        }
        return nil
    }

    private func queueRevocation(_ installation: String, _ binding: String) {
        var queue = defaults.stringArray(forKey: "push.revocations") ?? []
        let item = installation + ":" + binding
        if !queue.contains(item) { queue.append(item) }
        defaults.set(queue, forKey: "push.revocations")
    }

    private func retireBinding() {
        if let id = defaults.string(forKey: "push.installation"), let binding = defaults.string(forKey: "push.bindingId") {
            queueRevocation(id, binding)
        }
        for key in ["push.installation", "push.revision", "push.bindingId", "push.registeredToken", "push.account"] { defaults.removeObject(forKey: key) }
        clearProvider()
        capabilityUntil = .distantPast
        nextRenewal = .distantPast
        center.removeAllPendingNotificationRequests()
        center.removeAllDeliveredNotifications()
    }

    private func retryRevocations() async {
        for item in defaults.stringArray(forKey: "push.revocations") ?? [] {
            let parts = item.split(separator: ":", maxSplits: 1).map(String.init)
            guard parts.count == 2 else { continue }
            if let reply = await writePush("revoke", body: ["installationId": parts[0], "bindingId": parts[1]], cookie: nil),
               (200..<300).contains(reply.status) {
                let remaining = defaults.stringArray(forKey: "push.revocations") ?? []
                defaults.set(remaining.filter { $0 != item }, forKey: "push.revocations")
            }
        }
    }

    func authLost() {
        signedIn = false
        generation += 1
        pushReady = false
        capabilityUntil = .distantPast
        currentDevice = nil
        enabled = false
        defaults.removeObject(forKey: "push.enabled")
        needsSync = false
        retireBinding()
        UIApplication.shared.unregisterForRemoteNotifications()
        pushToken = nil
        startCapabilityPoll()
    }

    func unregister() async {
        let cookie = await accountCookie()
        authLost()
        if let cookie {
            Task {
                let session = pushSession()
                defer { session.finishTasksAndInvalidate() }
                var request = URLRequest(url: URL(string: RemoteWebFlow.goOrigin + "/api/auth/logout")!)
                request.httpMethod = "POST"
                request.setValue(cookie, forHTTPHeaderField: "Cookie")
                request.setValue(RemoteWebFlow.goOrigin, forHTTPHeaderField: "Origin")
                _ = try? await session.data(for: request)
            }
        }
        // The old binding is discarded locally before clearing account cookies;
        // revocation persists and is retried without needing the old session.
    }

    var openConversation: ((URL) -> Void)? {
        didSet {
            if let page = pendingPage, let openConversation {
                pendingPage = nil
                openConversation(page)
            }
        }
    }

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        center.delegate = self
        startCapabilityPoll()
        application.registerForRemoteNotifications()
        return true
    }

    func requestAuthorizationIfNeeded() async {
        guard !requestingAuthorization, UIApplication.shared.applicationState == .active else { return }
        UIApplication.shared.registerForRemoteNotifications()
        requestingAuthorization = true
        defer { requestingAuthorization = false; synchronize() }

        let settings = await center.notificationSettings()
        guard settings.authorizationStatus == .notDetermined,
              UIApplication.shared.applicationState == .active else { return }
        _ = try? await center.requestAuthorization(options: [.alert, .sound])
    }

    func receive(_ message: String, target: URL, isCurrent: () -> Bool) async -> String {
        guard message.utf8.count <= 2048,
              let data = try? JSONDecoder().decode(Message.self, from: Data(message.utf8)) else { return "default" }
        switch data.action {
        case "status", "permission":
            return await permission()
        case "settings":
            if isCurrent(), let value = data.enabled {
                if enabled != value {
                    enabled = value
                    generation += 1
                    clearProvider()
                    retryAt = .distantPast
                    defaults.set(value, forKey: "push.enabled")
                    synchronize(settingsOnly: true)
                }
                return "settings-synced"
            }
        case "notify":
            if await permission() == "granted", isCurrent(), let tag = data.tag {
                await show(tag, body: data.body, target: target)
            }
        default:
            break
        }
        return "default"
    }

    private struct Message: Decodable {
        let action: String
        let enabled: Bool?
        let tag: String?
        let body: String?
    }

    private func permission() async -> String {
        switch await center.notificationSettings().authorizationStatus {
        case .authorized, .provisional, .ephemeral:
            return "granted"
        case .denied:
            return "denied"
        default:
            return "default"
        }
    }

    private func show(_ tag: String, body: String?, target: URL) async {
        let content = UNMutableNotificationContent()
        if tag == Self.enabledTag {
            content.title = String(localized: "notifications_enabled")
            content.body = String(localized: "notifications_enabled_detail")
        } else {
            guard !ownsCapability, UIApplication.shared.applicationState != .active, tag.hasPrefix(Self.taskPrefix),
                  let host = target.host else { return }
            let session = String(tag.dropFirst(Self.taskPrefix.count))
            guard session.range(of: "^[A-Za-z0-9_-]{1,160}$", options: .regularExpression) != nil else { return }
            var components = URLComponents()
            components.scheme = "https"
            components.host = host
            components.path = "/chat/\(session)"
            guard let page = components.url else { return }
            // The notification header already displays Penguin Remote.
            let text = body?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            content.body = text.isEmpty ? String(localized: "task_completed_detail") : text
            content.userInfo = ["harnessPage": page.absoluteString]
        }
        content.sound = .default
        center.removeDeliveredNotifications(withIdentifiers: [tag])
        try? await center.add(UNNotificationRequest(identifier: tag, content: content, trigger: nil))
    }

    func signOut() {
        pendingPage = nil
        pendingRemote = nil
        pendingTapAccount = nil
        pendingTapBinding = nil
        enabled = false
        defaults.removeObject(forKey: "push.enabled")
        center.removeAllPendingNotificationRequests()
        center.removeAllDeliveredNotifications()
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                            willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        notification.request.identifier == Self.enabledTag ? [.banner, .list] : []
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                            didReceive response: UNNotificationResponse,
                                            withCompletionHandler completionHandler: @escaping @Sendable () -> Void) {
        let isDefaultAction = response.actionIdentifier == UNNotificationDefaultActionIdentifier
        let info = response.notification.request.content.userInfo
        let address = info["harnessPage"] as? String
        let device = info["remoteDeviceId"] as? String
        let session = info["sessionId"] as? String
        let remote = info["type"] as? String == "remote.task.completed"
        let event = info["eventId"] as? String
        let binding = info["bindingId"] as? String
        Task { @MainActor in
            if isDefaultAction, remote, let device, let session, let event, !event.isEmpty, let binding,
               binding == self.defaults.string(forKey: "push.bindingId"),
               session.range(of: "^[A-Za-z0-9_-]{1,160}$", options: .regularExpression) != nil {
                if let account = self.defaults.string(forKey: "push.account") {
                    self.pendingTapAccount = account
                    self.pendingTapBinding = binding
                    if let openRemoteConversation = self.openRemoteConversation { openRemoteConversation(device, session) }
                    else { self.pendingRemote = (device, session) }
                }
            } else if isDefaultAction,
               let address,
               let page = URL(string: address) {
                open(page)
            }
            completionHandler()
        }
    }

    private func open(_ page: URL) {
        let parts = page.path.split(separator: "/")
        guard RemoteWebFlow.isSameOrigin(page, as: page), page.query == nil, page.fragment == nil,
              parts.count == 2, parts[0] == "chat",
              page.path == "/chat/\(parts[1])",
              String(parts[1]).range(of: "^[A-Za-z0-9_-]{1,160}$", options: .regularExpression) != nil else { return }
        if let openConversation {
            openConversation(page)
        } else {
            pendingPage = page
        }
    }
}

private final class PushRedirectGuard: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
