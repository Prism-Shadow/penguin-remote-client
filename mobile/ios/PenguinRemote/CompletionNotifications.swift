import UIKit
import UserNotifications

@MainActor
final class CompletionNotifications: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    static let bridge = "PenguinRemoteCompletion"
    nonisolated private static let enabledTag = "penguin-notifications-enabled"
    private static let taskPrefix = "penguin-task-"
    private let center = UNUserNotificationCenter.current()
    private var pendingPage: URL?
    private var requestingAuthorization = false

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
        return true
    }

    func requestAuthorizationIfNeeded() async {
        guard !requestingAuthorization, UIApplication.shared.applicationState == .active else { return }
        requestingAuthorization = true
        defer { requestingAuthorization = false }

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
            guard UIApplication.shared.applicationState != .active, tag.hasPrefix(Self.taskPrefix),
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
        let address = response.notification.request.content.userInfo["harnessPage"] as? String
        Task { @MainActor in
            if isDefaultAction,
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
