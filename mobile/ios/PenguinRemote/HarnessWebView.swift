import AVFAudio
import SwiftUI
import UIKit
import WebKit

struct HarnessWebView: UIViewRepresentable {
    let webView: WKWebView
    let selectionTint: UIColor

    func makeUIView(context: Context) -> WKWebView {
        webView.tintColor = selectionTint
        return webView
    }

    func updateUIView(_ webView: WKWebView, context: Context) {
        webView.tintColor = selectionTint
    }
}

@MainActor
final class RemoteBrowser: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate {
    enum Screen {
        case loading
        case connectingHarness
        case signIn(LocalizedStringKey?)
        case loginProgress(LocalizedStringKey)
        case webLogin
        case harness
        case connectionOptions
        case unavailable(title: LocalizedStringKey, detail: LocalizedStringKey?)
    }

    private enum Destination {
        case idle
        case devices
        case signIn
        case harness(URL)
    }

    let webView: WKWebView
    private let focusZoom: HarnessFocusZoom
    private let notifications: CompletionNotifications
    private var notificationPage: URL?
    private var remotePushTarget: (String, String)?
    private var currentDeviceId: String?
    private var currentAccountId: String?
    private var pendingPushTap = false
    private var pendingRemoteReload: (String, String)?
    private var pendingNotificationPage: URL?
    private lazy var notificationScript: String? = {
        #if SWIFT_PACKAGE
        let bundle = Bundle.module
        #else
        let bundle = Bundle.main
        #endif
        guard let url = bundle.url(forResource: "harness-notifications", withExtension: "js") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }()
    @Published private(set) var screen: Screen = .signIn(nil)
    @Published private(set) var sessionConfirmed = false
    @Published var loginNotice = false
    @Published var notificationReloadNotice = false
    @Published var browserUnavailable = false
    @Published var downloadFailed = false
    @Published var downloadBusy = false
    @Published private(set) var downloadActive = false
    @Published private(set) var selectionTint = RemoteBrowser.lightSelectionTint
    private static let lightSelectionTint = UIColor(red: 36 / 255, green: 98 / 255, blue: 171 / 255, alpha: 1)
    private static let darkSelectionTint = UIColor(red: 139 / 255, green: 188 / 255, blue: 1, alpha: 1)
    private static let selectionBridge = "PenguinRemoteSelection"
    private static let fixedHarnessViewportScript = #"""
    (() => {
        if (window.__penguinRemoteFixedHarnessViewport) return;
        window.__penguinRemoteFixedHarnessViewport = true;

        const enforce = () => {
            const viewports = document.querySelectorAll('meta[name="viewport" i]');
            if (viewports.length === 0) {
                const parent = document.head || document.documentElement;
                if (!parent) return;
                const viewport = document.createElement("meta");
                viewport.name = "viewport";
                viewport.content = "width=device-width, initial-scale=1, minimum-scale=1, maximum-scale=1, user-scalable=no";
                parent.appendChild(viewport);
                return;
            }

            for (const viewport of viewports) {
                const values = (viewport.content || "width=device-width, initial-scale=1")
                    .split(",")
                    .map(value => value.trim())
                    .filter(value => !["minimum-scale", "maximum-scale", "user-scalable"].includes(value.split("=", 1)[0].trim().toLowerCase()));
                values.push("minimum-scale=1", "maximum-scale=1", "user-scalable=no");
                const content = values.join(", ");
                if (viewport.content !== content) viewport.content = content;
            }
        };

        enforce();
        const observer = new MutationObserver(enforce);
        observer.observe(document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ["name", "content"] });
    })();
    """#
    private lazy var selectionScript: String? = {
        #if SWIFT_PACKAGE
        let bundle = Bundle.module
        #else
        let bundle = Bundle.main
        #endif
        guard let url = bundle.url(forResource: "web-selection", withExtension: "js") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }()
    private lazy var downloads = HarnessDownload(webView: webView, activeHarness: { [weak self] in
        self?.activeHarness
    }, showFailure: { [weak self] in
        self?.downloadFailed = true
    }, showBusy: { [weak self] in
        self?.downloadBusy = true
    }, activityChanged: { [weak self] active in
        self?.downloadActive = active
    })

    private var destination: Destination = .idle
    private var pendingLanguageSync: UUID?
    private var pendingNavigation: WKNavigation?
    private var mainFrameGeneration = 0
    private var requestingMicrophonePermission = false
    private var pageTimeout: Task<Void, Never>?
    private var loginRetry: Task<Void, Never>?
    private var didRetryLogin = false
    private var harnessRetry: Task<Void, Never>?
    private var didRetryHarness = false
    private var popup: WKWebView?
    private var popupTimeout: Task<Void, Never>?
    private var gatewaySigningIn = false
    private var didOpenHarness = false
    private var started = false
    private static let pageTimeoutSeconds: TimeInterval = 60
    private static let connectionBridge = "PenguinRemoteConnection"
    private lazy var connectionMenuScript: String? = {
        #if SWIFT_PACKAGE
        let bundle = Bundle.module
        #else
        let bundle = Bundle.main
        #endif
        guard let url = bundle.url(forResource: "connection-menu", withExtension: "js") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }()

    init(notifications: CompletionNotifications) {
        self.notifications = notifications
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        let webView = WKWebView(frame: .zero, configuration: configuration)
        // Suppress edge bounce on the shared login/Harness container without disabling scrolling.
        webView.scrollView.bounces = false
        self.webView = webView
        focusZoom = HarnessFocusZoom(scrollView: webView.scrollView)
        super.init()
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.underPageBackgroundColor = .systemBackground
        webView.tintColor = selectionTint
        webView.configuration.userContentController.add(
            BrowserMessageHandler { [weak self] message in self?.receiveSelectionTheme(message) },
            contentWorld: .defaultClient,
            name: Self.selectionBridge
        )
        webView.configuration.userContentController.add(
            BrowserMessageHandler { [weak self] message in self?.receiveConnectionMessage(message) },
            contentWorld: .defaultClient,
            name: Self.connectionBridge
        )
        webView.configuration.userContentController.add(
            BrowserMessageHandler { [weak self] message in self?.receiveFocusMessage(message) },
            contentWorld: .defaultClient,
            name: HarnessFocusZoom.bridge
        )
        webView.configuration.userContentController.addScriptMessageHandler(
            BrowserCompletionMessageHandler { [weak self] message in
                await self?.receiveCompletionMessage(message) ?? "default"
            },
            contentWorld: .page,
            name: CompletionNotifications.bridge
        )
    }

    var showsWebContent: Bool {
        switch screen {
        case .webLogin, .harness: true
        default: false
        }
    }

    func start() {
        guard !started else { return }
        started = true
        HarnessDownload.removeAbandonedDownloads()
        notifications.openConversation = { [weak self] page in self?.openCompletedConversation(page) }
        notifications.openRemoteConversation = { [weak self] device, session in
            guard let self else { return }
            if let current = self.loadedHarness, self.currentDeviceId == device {
                guard self.notifications.confirmTap(account: self.currentAccountId) else { return }
                var parts = URLComponents(url: current, resolvingAgainstBaseURL: false)
                parts?.path = "/chat/\(session)"
                if let page = parts?.url { self.openCompletedConversation(page) }
            } else if self.loadedHarness != nil {
                self.pendingRemoteReload = (device, session)
                self.notificationReloadNotice = true
            } else {
                self.remotePushTarget = (device, session)
                self.pendingPushTap = true
                self.connect()
            }
        }
        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self, case .idle = destination, case .signIn(nil) = screen else { return }
            if cookies.contains(where: { $0.name == "relay_session" && $0.domain == "go.penguin.ooo" }) {
                connect()
            }
        }
    }

    func connect() {
        sessionConfirmed = false
        notifications.beginProbe()
        load(RemoteWebFlow.landingURL, destination: .devices)
    }

    func signIn() {
        didRetryLogin = false
        startLogin()
    }

    private func startLogin() {
        sessionConfirmed = false
        load(RemoteWebFlow.loginURL, destination: .signIn, timeoutInterval: Self.pageTimeoutSeconds)
        waitForPage(.loginProgress(didRetryLogin ? "retrying_login" : "opening_login"))
    }

    // Start a new OAuth flow. Never replay a form submission or a single-use callback URL.
    private func retryLoginOnce() -> Bool {
        guard case .signIn = destination, !didRetryLogin else { return false }
        didRetryLogin = true
        stop()
        screen = .loginProgress("retrying_login")
        loginRetry = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(800)) } catch { return }
            guard let self, !Task.isCancelled else { return }
            loginRetry = nil
            startLogin()
        }
        return true
    }

    func cancelSignIn() {
        unloadPage()
        screen = .signIn(nil)
    }

    func cancelHarnessConnection() {
        guard case .connectingHarness = screen else { return }
        unloadPage()
        screen = .unavailable(title: "connection_cancelled", detail: nil)
    }

    func dismissHarnessKeyboard() {
        guard activeHarness != nil else { return }
        webView.evaluateJavaScript("document.activeElement?.blur?.()", completionHandler: nil)
        webView.endEditing(true)
    }

    func openConnectionOptions() {
        guard case .harness = screen else { return }
        downloads.cancelTransfer()
        focusZoom.reset()
        screen = .connectionOptions
    }

    func resumeHarness() {
        guard case .connectionOptions = screen else { return }
        screen = .harness
    }

    func goBackOrOpenConnectionOptions() {
        guard case .harness = screen, case .harness(let target) = destination else { return }
        if let previous = webView.backForwardList.backItem?.url, RemoteWebFlow.isSameOrigin(previous, as: target) {
            webView.goBack()
        } else {
            openConnectionOptions()
        }
    }

    private func receiveConnectionMessage(_ message: WKScriptMessage) {
        guard message.name == Self.connectionBridge, (message.body as? String) == "open",
              message.webView === webView, message.frameInfo.isMainFrame,
              case .harness(let target) = destination, let page = webView.url,
              let source = message.frameInfo.request.url,
              RemoteWebFlow.isSameOrigin(source, as: target),
              RemoteWebFlow.isSameOrigin(page, as: target) else { return }
        openConnectionOptions()
    }

    private func receiveFocusMessage(_ message: WKScriptMessage) {
        guard message.webView === webView, message.frameInfo.isMainFrame,
              let target = activeHarness, let source = message.frameInfo.request.url,
              RemoteWebFlow.isSameOrigin(source, as: target) else { return }
        if let scale = message.body as? NSNumber {
            focusZoom.beginEditing(scale: CGFloat(truncating: scale))
        } else if (message.body as? String) == "blur" {
            focusZoom.endEditing()
        }
    }

    private func receiveCompletionMessage(_ message: WKScriptMessage) async -> String {
        let origin = message.frameInfo.securityOrigin
        guard message.webView === webView, message.frameInfo.isMainFrame,
              let target = loadedHarness, let source = message.frameInfo.request.url,
              RemoteWebFlow.isSameOrigin(source, as: target),
              origin.protocol == "https", origin.host.lowercased() == target.host?.lowercased(),
              origin.port == 0 || origin.port == 443,
              let body = message.body as? String else { return "default" }
        let generation = mainFrameGeneration
        return await notifications.receive(body, target: target) {
            self.mainFrameGeneration == generation && self.loadedHarness == target
        }
    }

    private func openCompletedConversation(_ page: URL) {
        pendingRemoteReload = nil
        notificationReloadNotice = false
        pendingNotificationPage = page
        if let target = loadedHarness {
            let sameOrigin = RemoteWebFlow.isSameOrigin(page, as: target)
            if sameOrigin, case .connectionOptions = screen { resumeHarness() }
            dismissHarnessKeyboard()
            let path = sameOrigin ? String(reflecting: page.path) : "null"
            let script = "window.PenguinRemoteOpenConversation?.(\(path)) === true ? 'opened' : " +
                "window.PenguinRemoteCanReload?.() === true ? 'reload' : 'confirm'"
            webView.evaluateJavaScript(script) { [weak self] result, _ in
                guard let self, self.pendingNotificationPage == page, self.loadedHarness == target else { return }
                switch result as? String {
                case "opened":
                    self.pendingNotificationPage = nil
                case "reload":
                    self.pendingNotificationPage = nil
                    self.notificationPage = page
                    self.connect()
                default:
                    self.notificationReloadNotice = true
                }
            }
            return
        }
        pendingNotificationPage = nil
        notificationPage = page
        switch destination {
        case .devices, .signIn: break
        case .idle, .harness: connect()
        }
    }

    func confirmNotificationReload() {
        if let target = pendingRemoteReload {
            cancelNotificationReload()
            remotePushTarget = target
            pendingPushTap = true
            connect()
            return
        }
        guard let page = pendingNotificationPage else { return }
        cancelNotificationReload()
        notificationPage = page
        if let current = loadedHarness, let device = currentDeviceId, RemoteWebFlow.isSameOrigin(page, as: current) {
            remotePushTarget = (device, page.lastPathComponent)
            pendingPushTap = false
        }
        connect()
    }

    func cancelNotificationReload() {
        pendingRemoteReload = nil
        notificationReloadNotice = false
        pendingNotificationPage = nil
    }

    func signOut() {
        sessionConfirmed = false
        remotePushTarget = nil
        currentDeviceId = nil
        currentAccountId = nil
        pendingPushTap = false
        cancelNotificationReload()
        notificationPage = nil
        notifications.signOut()
        unloadPage()
        screen = .loading
        Task {
            await notifications.unregister()
            let dataStore = webView.configuration.websiteDataStore
            let cookies = await dataStore.httpCookieStore.allCookies()
            let savedLanguage = cookies.first(where: RemoteWebFlow.isSavedAuthCenterLanguageCookie)
            await dataStore.removeData(
                ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast
            )
            if let savedLanguage { await dataStore.httpCookieStore.setCookie(savedLanguage) }
            screen = .signIn(nil)
        }
    }

    private func receiveSelectionTheme(_ message: WKScriptMessage) {
        guard message.webView === webView, message.frameInfo.isMainFrame,
              let source = message.frameInfo.request.url, let current = webView.url,
              RemoteWebFlow.isSameOrigin(source, as: current),
              let theme = message.body as? String, theme == "light" || theme == "dark" else { return }
        let tint = theme == "dark" ? Self.darkSelectionTint : Self.lightSelectionTint
        if selectionTint != tint { selectionTint = tint }
        webView.tintColor = tint
    }

    private func stop() {
        harnessRetry?.cancel()
        harnessRetry = nil
        loginRetry?.cancel()
        loginRetry = nil
        cancelNotificationReload()
        downloadBusy = false
        pendingLanguageSync = nil
        mainFrameGeneration &+= 1
        stopWaitingForPage()
        closePopup()
        downloads.stop()
        focusZoom.reset()
        destination = .idle
        pendingNavigation = nil
        gatewaySigningIn = false
        webView.stopLoading()
    }

    private func unloadPage() {
        stop()
        webView.load(URLRequest(url: URL(string: "about:blank")!))
    }

    private func load(_ url: URL, destination: Destination, timeoutInterval: TimeInterval = 20) {
        stop()
        self.destination = destination
        if let selectionScript {
            webView.configuration.userContentController.addUserScript(
                WKUserScript(source: selectionScript, injectionTime: .atDocumentStart,
                             forMainFrameOnly: true, in: .defaultClient)
            )
        }
        if case .harness(let target) = destination {
            if let scheme = target.scheme, let host = target.host {
                let origin = String(reflecting: "\(scheme.lowercased())://\(host.lowercased())")
                let source = "if (location.origin === \(origin)) {\n\(Self.fixedHarnessViewportScript)\n}"
                webView.configuration.userContentController.addUserScript(
                    WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
                )
            }
            downloads.prepare(for: target)
            if let host = target.host, let notificationScript {
                let origin = String(reflecting: "https://\(host.lowercased())")
                let source = "if (location.origin === \(origin)) {\n\(notificationScript)\n}"
                webView.configuration.userContentController.addUserScript(
                    WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
                )
            }
        }
        didOpenHarness = false
        if case .harness = destination {
            waitForPage(.connectingHarness)
        } else {
            screen = .loading
        }
        let request = URLRequest(url: url, timeoutInterval: timeoutInterval)
        switch destination {
        case .devices, .signIn:
            guard let cookie = RemoteWebFlow.authCenterLanguageCookie(String(localized: "auth_center_language")) else {
                pendingNavigation = webView.load(request)
                return
            }
            let sync = UUID()
            pendingLanguageSync = sync
            let store = webView.configuration.websiteDataStore.httpCookieStore
            store.getAllCookies { [weak self] cookies in
                guard let self, pendingLanguageSync == sync else { return }
                if cookies.contains(where: RemoteWebFlow.isSavedAuthCenterLanguageCookie) {
                    finishLanguageSync(sync, request: request)
                } else {
                    store.setCookie(cookie) { [weak self] in
                        self?.finishLanguageSync(sync, request: request)
                    }
                }
            }
        case .idle, .harness:
            pendingNavigation = webView.load(request)
        }
    }

    private func finishLanguageSync(_ sync: UUID, request: URLRequest) {
        guard pendingLanguageSync == sync else { return }
        pendingLanguageSync = nil
        pendingNavigation = webView.load(request)
    }

    private func waitForPage(_ progress: Screen) {
        // Share one deadline across redirects. The current phase determines the error.
        screen = progress
        guard pageTimeout == nil else { return }
        pageTimeout = Task { [weak self] in
            do {
                try await Task.sleep(for: .seconds(Self.pageTimeoutSeconds))
            } catch {
                return
            }
            guard let self, !Task.isCancelled else { return }
            if case .connectingHarness = screen {
                showConnectionFailure()
                return
            }
            if retryLoginOnce() { return }
            showLoginFailure(message: "login_timeout")
        }
    }

    private func stopWaitingForPage() {
        pageTimeout?.cancel()
        pageTimeout = nil
    }

    private func readDevices(for navigation: WKNavigation) async {
        do {
            // Keep Go's HttpOnly cookie in WebKit. The script runs on the Go page in
            // an isolated world and reads only the existing same-origin API.
            let result = try await webView.callAsyncJavaScript(
                """
                if (location.origin !== origin || location.pathname !== '/') return null;
                const controller = new AbortController();
                const timeout = setTimeout(() => controller.abort(), 15000);
                try {
                    const response = await fetch(path, {
                        credentials: 'same-origin',
                        redirect: 'error',
                        cache: 'no-store',
                        signal: controller.signal
                    });
                    const account = response.ok ? await fetch("/api/session", {credentials:"same-origin", redirect:"error", cache:"no-store", signal:controller.signal}).then(r => r.ok ? r.json() : null).then(value => value?.user?.id == null ? null : String(value.user.id)).catch(() => null) : null;
                    return { status: response.status, body: await response.text(), account };
                } finally {
                    clearTimeout(timeout);
                }
                """,
                arguments: ["origin": RemoteWebFlow.goOrigin, "path": RemoteWebFlow.devicesPath],
                in: nil,
                contentWorld: .defaultClient
            )
            guard pendingNavigation === navigation, case .devices = destination else { return }
            guard let response = result as? [String: Any], let status = response["status"] as? Int else {
                return showConnectionFailure()
            }
            switch status {
            case 200:
                let account = response["account"] as? String
                if pendingPushTap && account == nil { return showConnectionFailure() }
                currentAccountId = account
                if pendingPushTap && !notifications.confirmTap(account: account) { remotePushTarget = nil }
                pendingPushTap = false
                guard let body = response["body"] as? String,
                      let data = (body as NSString).data(using: String.Encoding.utf8.rawValue) else {
                    return showConnectionFailure()
                }
                let selection = try RemoteWebFlow.tunnelSelection(from: data, deviceId: remotePushTarget?.0)
                sessionConfirmed = true
                guard let selection else { return showOffline() }
                let tunnel = selection.url
                currentDeviceId = selection.deviceId
                notifications.authenticated(device: selection.deviceId, account: account)
                if let target = remotePushTarget {
                    var parts = URLComponents(url: tunnel, resolvingAgainstBaseURL: false)
                    parts?.path = "/chat/\(target.1)"
                    notificationPage = parts?.url
                    remotePushTarget = nil
                }
                let page = notificationPage.flatMap { RemoteWebFlow.isSameOrigin($0, as: tunnel) ? $0 : nil }
                if page == nil { notificationPage = nil }
                didRetryHarness = false
                load(page ?? tunnel, destination: .harness(tunnel))
            case 401:
                sessionConfirmed = false
                notifications.authLost()
                currentAccountId = nil
                remotePushTarget = nil
                pendingPushTap = false
                unloadPage()
                screen = .signIn(nil)
            case 403:
                // The devices endpoint checks the session before Remote permissions.
                sessionConfirmed = true
                showAccessDenied()
            default:
                showConnectionFailure()
            }
        } catch {
            if pendingNavigation === navigation { showConnectionFailure() }
        }
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        if webView !== self.webView {
            if action.request.url?.absoluteString == "about:blank" {
                decisionHandler(.allow)
            } else {
                decisionHandler(.cancel)
                if webView === popup {
                    closePopup()
                    routeHarnessWindow(action.request)
                }
            }
            return
        }
        if let target = activeHarness, action.sourceFrame.isMainFrame, let url = action.request.url {
            if action.targetFrame == nil {
                // WKUIDelegate handles new windows, including the blank placeholder for authorization.
                decisionHandler(.allow)
                return
            }
            if action.targetFrame?.isMainFrame == true, action.navigationType == .linkActivated,
               action.request.httpMethod == "GET", !RemoteWebFlow.isSameOrigin(url, as: target),
               !RemoteWebFlow.isGatewayLogin(url, for: target), RemoteWebFlow.isBrowserLink(url) {
                decisionHandler(.cancel)
                openSystemBrowser(url)
                return
            }
        }
        let policy = navigationPolicy(for: action)
        if policy == .allow, action.targetFrame == nil {
            decisionHandler(.cancel)
            pendingNavigation = webView.load(action.request)
        } else {
            decisionHandler(policy)
        }
    }

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping @MainActor @Sendable (WKPermissionDecision) -> Void) {
        guard webView === self.webView, type == .microphone, frame.isMainFrame,
              !requestingMicrophonePermission,
              let target = activeHarness, let source = frame.request.url,
              RemoteWebFlow.isSameOrigin(source, as: target), origin.protocol == "https",
              origin.host.lowercased() == target.host?.lowercased(),
              origin.port == 0 || origin.port == 443 else {
            decisionHandler(.deny)
            return
        }
        switch AVAudioApplication.shared.recordPermission {
        case .granted:
            decisionHandler(.grant)
        case .denied:
            decisionHandler(.deny)
        case .undetermined:
            requestingMicrophonePermission = true
            let generation = mainFrameGeneration
            let page = webView.url
            Task { @MainActor [weak self] in
                let allowed = await AVAudioApplication.requestRecordPermission()
                self?.requestingMicrophonePermission = false
                guard let self, allowed, AVAudioApplication.shared.recordPermission == .granted,
                      self.mainFrameGeneration == generation, self.activeHarness == target,
                      self.webView.url == page,
                      RemoteWebFlow.isSameOrigin(source, as: target) else {
                    decisionHandler(.deny)
                    return
                }
                decisionHandler(.grant)
            }
        @unknown default:
            decisionHandler(.deny)
        }
    }

    private var activeHarness: URL? {
        guard case .harness = screen else { return nil }
        return loadedHarness
    }

    private var loadedHarness: URL? {
        guard didOpenHarness, case .harness(let target) = destination, !gatewaySigningIn,
              let page = webView.url, RemoteWebFlow.isSameOrigin(page, as: target) else { return nil }
        return target
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        guard webView === self.webView, activeHarness != nil, action.sourceFrame.isMainFrame,
              let url = action.request.url else { return nil }
        if url.absoluteString != "about:blank" && !url.absoluteString.isEmpty {
            routeHarnessWindow(action.request)
            return nil
        }

        // The opener gets a window immediately, then sets its URL after the server creates the authorization.
        closePopup()
        let child = WKWebView(frame: .zero, configuration: configuration)
        child.navigationDelegate = self
        child.uiDelegate = self
        popup = child
        popupTimeout = Task { [weak self] in
            do {
                try await Task.sleep(for: .seconds(60))
            } catch {
                return
            }
            self?.closePopup()
        }
        return child
    }

    func webViewDidClose(_ webView: WKWebView) {
        if webView === popup { closePopup() }
    }

    private func routeHarnessWindow(_ request: URLRequest) {
        guard let target = activeHarness, request.httpMethod == "GET", let url = request.url else { return }
        if RemoteWebFlow.isSameOrigin(url, as: target) || RemoteWebFlow.isGatewayLogin(url, for: target) {
            pendingNavigation = webView.load(request)
        } else if RemoteWebFlow.isBrowserLink(url) {
            openSystemBrowser(url)
        }
    }

    func openSystemBrowser(_ url: URL) {
        UIApplication.shared.open(url) { [weak self] opened in
            if !opened { self?.browserUnavailable = true }
        }
    }

    private func closePopup() {
        popupTimeout?.cancel()
        popupTimeout = nil
        let child = popup
        popup = nil
        child?.navigationDelegate = nil
        child?.uiDelegate = nil
        child?.stopLoading()
    }

    private func navigationPolicy(for action: WKNavigationAction) -> WKNavigationActionPolicy {
        guard let url = action.request.url else { return .cancel }
        if action.targetFrame?.isMainFrame == false {
            if canShowLogin && url.host?.lowercased() == "accounts.google.com" { return .cancel }
            return .allow
        }

        switch destination {
        case .idle:
            return url.absoluteString == "about:blank" ? .allow : .cancel
        case .devices:
            guard RemoteWebFlow.isLanding(url) else { return .cancel }
        case .signIn:
            if RemoteWebFlow.isLoginFailure(url) {
                showLoginFailure()
                return .cancel
            }
            if RemoteWebFlow.isLanding(url) || RemoteWebFlow.isLoginCallback(url) {
                waitForPage(.loginProgress("finishing_login"))
            } else if RemoteWebFlow.isGo(url), url.path == "/", url.query == nil {
                // Go can return to its home page after a duplicate callback.
                if !retryLoginOnce() { showLoginFailure() }
                return .cancel
            } else if !RemoteWebFlow.isTrustedLoginPage(url) {
                showUnsupportedLogin()
                return .cancel
            }
        case .harness(let target):
            if RemoteWebFlow.isSameOrigin(url, as: target) {
                if gatewaySigningIn && !didOpenHarness && url.query == nil {
                    gatewaySigningIn = false
                    waitForPage(.connectingHarness)
                } else if gatewaySigningIn {
                    waitForPage(.loginProgress("connecting"))
                }
            } else if RemoteWebFlow.isGatewayLogin(url, for: target) {
                if !gatewaySigningIn {
                    gatewaySigningIn = true
                    waitForPage(.loginProgress("connecting"))
                }
            } else if gatewaySigningIn && RemoteWebFlow.isLoginCallback(url) {
                waitForPage(.loginProgress("connecting"))
            } else if gatewaySigningIn && RemoteWebFlow.isGo(url) && url.path == "/remote/access-denied" {
                showAccessDenied()
                return .cancel
            } else if gatewaySigningIn && !RemoteWebFlow.isTrustedLoginPage(url) {
                showUnsupportedLogin()
                return .cancel
            } else if !gatewaySigningIn {
                return .cancel
            }
        }

        return .allow
    }

    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        decisionHandler(webView === self.webView ? responsePolicy(for: response) : .cancel)
    }

    private func responsePolicy(for response: WKNavigationResponse) -> WKNavigationResponsePolicy {
        guard response.isForMainFrame, let http = response.response as? HTTPURLResponse,
              http.statusCode >= 400 else { return .allow }
        // The same origin also handles ?remote_code=... during gateway sign-in.
        if case .harness(let target) = destination, !didOpenHarness,
           let url = http.url, url.query == nil, RemoteWebFlow.isSameOrigin(url, as: target) {
            if !retryHarnessOnce(target, failed: url, response: http) { showConnectionFailure() }
            return .cancel
        }
        if canShowLogin {
            if [408, 500, 502, 503, 504].contains(http.statusCode),
               http.value(forHTTPHeaderField: "Retry-After") == nil, retryLoginOnce() {
                return .cancel
            }
            showLoginFailure()
            return .cancel
        }
        switch destination {
        case .devices:
            showConnectionFailure()
        case .harness where !didOpenHarness:
            showConnectionFailure()
        default:
            return .allow
        }
        return .cancel
    }

    private func retryHarnessOnce(_ target: URL, failed: URL, response: HTTPURLResponse) -> Bool {
        // Only reload the original page, never a redirect URL or one-time code.
        let page = notificationPage ?? target
        guard !didRetryHarness, [502, 503, 504].contains(response.statusCode),
              response.value(forHTTPHeaderField: "Retry-After") == nil,
              RemoteWebFlow.isSameOrigin(page, as: target), page.query == nil, failed.query == nil,
              (page.path.isEmpty ? "/" : page.path) == (failed.path.isEmpty ? "/" : failed.path)
        else { return false }
        didRetryHarness = true
        stop()
        screen = .connectingHarness
        harnessRetry = Task { [weak self] in
            do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
            guard let self, !Task.isCancelled else { return }
            self.harnessRetry = nil
            self.load(page, destination: .harness(target))
        }
        return true
    }

    private var canShowLogin: Bool {
        switch destination {
        case .signIn: true
        case .harness: gatewaySigningIn
        default: false
        }
    }

    @discardableResult
    private func showTrustedLoginPage(_ url: URL) -> Bool {
        guard canShowLogin, !RemoteWebFlow.isGo(url), RemoteWebFlow.isTrustedLoginPage(url) else { return false }
        sessionConfirmed = false
        if case .webLogin = screen { return true }
        stopWaitingForPage()
        screen = .webLogin
        return true
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        if webView === self.webView {
            if pendingNotificationPage != nil { cancelNotificationReload() }
            mainFrameGeneration &+= 1
            selectionTint = Self.lightSelectionTint
            webView.tintColor = selectionTint
        }
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        guard webView === self.webView else { return }
        downloads.cancelTransfer()
        focusZoom.reset()
        if let selectionScript {
            webView.evaluateJavaScript(selectionScript, in: nil, in: .defaultClient, completionHandler: nil)
        }
        if let url = webView.url {
            showTrustedLoginPage(url)
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === self.webView, let url = webView.url, let navigation else { return }
        if let selectionScript {
            webView.evaluateJavaScript(selectionScript, in: nil, in: .defaultClient, completionHandler: nil)
        }
        if showTrustedLoginPage(url) {
            return
        }
        switch destination {
        case .devices, .signIn:
            if RemoteWebFlow.isLanding(url) {
                stopWaitingForPage()
                destination = .devices
                pendingNavigation = navigation
                screen = .loading
                Task { await readDevices(for: navigation) }
            }
        case .harness(let target):
            if RemoteWebFlow.isSameOrigin(url, as: target) {
                stopWaitingForPage()
                gatewaySigningIn = false
                sessionConfirmed = true
                didOpenHarness = true
                if pendingNavigation === navigation, let page = notificationPage,
                   RemoteWebFlow.isSameOrigin(url, as: page), url.path == page.path {
                    notificationPage = nil
                }
                if let connectionMenuScript {
                    webView.evaluateJavaScript(connectionMenuScript, in: nil, in: .defaultClient, completionHandler: nil)
                }
                if case .connectionOptions = screen { return }
                screen = .harness
                if let notificationScript {
                    webView.evaluateJavaScript(notificationScript, in: nil, in: .page, completionHandler: nil)
                    webView.evaluateJavaScript("window.PenguinRemoteRefreshNotifications?.()", completionHandler: nil)
                }
                webView.evaluateJavaScript(HarnessFocusZoom.script, in: nil, in: .defaultClient, completionHandler: nil)
            }
        case .idle:
            break
        }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if webView === self.webView { handleNavigationError(error) }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if webView === self.webView { handleNavigationError(error) }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if webView === popup { closePopup() }
        guard webView === self.webView else { return }
        if case .idle = destination { return }
        if canShowLogin { showLoginFailure() } else { showConnectionFailure() }
    }

    private func handleNavigationError(_ error: Error) {
        if let code = (error as? URLError)?.code {
            if code == .cancelled { return }
            switch code {
            case .timedOut, .networkConnectionLost, .notConnectedToInternet, .cannotConnectToHost,
                 .cannotFindHost, .dnsLookupFailed:
                if retryLoginOnce() { return }
            default:
                break
            }
        }
        if case .idle = destination { return }
        if canShowLogin { showLoginFailure() } else { showConnectionFailure() }
    }

    private func showLoginFailure(message: LocalizedStringKey = "login_failed") {
        unloadPage()
        screen = .signIn(message)
    }

    private func showUnsupportedLogin() {
        if case .loginProgress = screen { showLoginFailure() }
        loginNotice = true
    }

    private func showOffline() {
        unloadPage()
        screen = .unavailable(title: "no_tunnel", detail: "no_tunnel_detail")
    }

    private func showAccessDenied() {
        unloadPage()
        screen = .unavailable(title: "access_denied", detail: "access_denied_detail")
    }

    private func showConnectionFailure() {
        unloadPage()
        screen = .unavailable(title: "connection_failed", detail: "connection_failed_detail")
    }
}

@MainActor
private final class BrowserCompletionMessageHandler: NSObject, WKScriptMessageHandlerWithReply {
    private let receive: (WKScriptMessage) async -> String

    init(receive: @escaping (WKScriptMessage) async -> String) {
        self.receive = receive
    }

    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage) async -> (Any?, String?) {
        (await receive(message), nil)
    }
}

@MainActor
private final class BrowserMessageHandler: NSObject, WKScriptMessageHandler {
    private let receive: (WKScriptMessage) -> Void

    init(receive: @escaping (WKScriptMessage) -> Void) {
        self.receive = receive
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        receive(message)
    }
}

@MainActor
private final class HarnessFocusZoom: NSObject {
    static let bridge = "PenguinRemoteFocus"
    static let script = """
    (() => {
        if (globalThis.penguinRemoteFocusTracking) return;
        const bridge = window.webkit?.messageHandlers?.PenguinRemoteFocus;
        if (!bridge || !window.visualViewport) return;
        globalThis.penguinRemoteFocusTracking = true;
        const textInputTypes = new Set(['text', 'search', 'email', 'url', 'tel', 'password', 'number']);
        let field = null;
        const removal = new MutationObserver(() => {
            // Dismissing a dialog may remove its search field without dispatching focusout.
            if (field && !field.isConnected) syncFocus();
        });
        function syncFocus() {
            const next = document.activeElement;
            const editable = next?.isContentEditable ||
                (next instanceof HTMLTextAreaElement && !next.readOnly) ||
                (next instanceof HTMLInputElement && !next.readOnly && textInputTypes.has(next.type));
            if (editable) {
                if (!field) {
                    bridge.postMessage(window.visualViewport.scale);
                    removal.observe(document.documentElement, { childList: true, subtree: true });
                }
                field = next;
            } else if (field) {
                field = null;
                removal.disconnect();
                bridge.postMessage('blur');
            }
        }
        document.addEventListener('focusin', syncFocus, true);
        document.addEventListener('focusout', () => setTimeout(syncFocus, 0), true);
        syncFocus();
    })();
    """

    private weak var scrollView: UIScrollView?
    private var baseline: CGFloat?
    private var restore: Task<Void, Never>?

    init(scrollView: UIScrollView) {
        self.scrollView = scrollView
        super.init()
        scrollView.pinchGestureRecognizer?.addTarget(self, action: #selector(didPinch(_:)))
    }

    func beginEditing(scale: CGFloat) {
        reset()
        guard scale.isFinite, scale > 0, let scrollView, !scrollView.isZooming else { return }
        baseline = scale
    }

    func endEditing() {
        guard let baseline else { return }
        self.baseline = nil
        restore = Task { [weak self] in
            do {
                // Let the keyboard transition and WebKit's focus animation settle.
                try await Task.sleep(for: .milliseconds(400))
                guard let scrollView = self?.scrollView, scrollView.window != nil else { return }
                for _ in 0..<5 {
                    if !Self.isZoomSettling(scrollView) { break }
                    try await Task.sleep(for: .milliseconds(100))
                }
                try Task.checkCancellation()
                guard !scrollView.isZooming, !Self.isZoomSettling(scrollView) else { return }
                let target = min(max(baseline, scrollView.minimumZoomScale), scrollView.maximumZoomScale)
                if scrollView.zoomScale > target + 0.01 {
                    scrollView.setZoomScale(target, animated: true)
                }
            } catch {
                return
            }
        }
    }

    func reset() {
        baseline = nil
        restore?.cancel()
        restore = nil
    }

    private static func isZoomSettling(_ scrollView: UIScrollView) -> Bool {
        if #available(iOS 17.4, *), scrollView.isZoomAnimating { return true }
        return scrollView.isZoomBouncing
    }

    @objc private func didPinch(_ gesture: UIPinchGestureRecognizer) {
        if gesture.state == .began || gesture.state == .changed { reset() }
    }
}
