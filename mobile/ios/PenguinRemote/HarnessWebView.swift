import SwiftUI
import WebKit

struct HarnessWebView: UIViewRepresentable {
    let webView: WKWebView

    func makeUIView(context: Context) -> WKWebView { webView }

    func updateUIView(_ webView: WKWebView, context: Context) {}
}

@MainActor
final class RemoteBrowser: NSObject, ObservableObject, WKNavigationDelegate {
    enum Screen {
        case loading
        case signIn(String?)
        case openingLogin
        case webLogin
        case harness
        case connectionOptions
        case unavailable(title: String, detail: String)
    }

    private enum Destination {
        case idle
        case devices
        case signIn
        case harness(URL)
    }

    let webView: WKWebView
    @Published private(set) var screen: Screen = .signIn(nil)
    @Published var loginNotice = false

    private var destination: Destination = .idle
    private var pendingNavigation: WKNavigation?
    private var loginPageTimeout: Task<Void, Never>?
    private var gatewaySigningIn = false
    private var didOpenHarness = false
    private var started = false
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

    override init() {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default()
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()
        webView.navigationDelegate = self
        webView.underPageBackgroundColor = .systemBackground
        webView.configuration.userContentController.add(
            ConnectionMessageHandler { [weak self] message in self?.receiveConnectionMessage(message) },
            contentWorld: .defaultClient,
            name: Self.connectionBridge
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
        webView.configuration.websiteDataStore.httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self, case .idle = destination, case .signIn(nil) = screen else { return }
            if cookies.contains(where: { $0.name == "relay_session" && $0.domain == "go.penguin.ooo" }) {
                connect()
            }
        }
    }

    func connect() {
        load(RemoteWebFlow.landingURL, destination: .devices)
    }

    func signIn() {
        load(RemoteWebFlow.loginURL, destination: .signIn)
        waitForLoginPage()
    }

    func cancelSignIn() {
        unloadPage()
        screen = .signIn(nil)
    }

    func openConnectionOptions() {
        guard case .harness = screen else { return }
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

    func signOut() {
        unloadPage()
        screen = .loading
        Task {
            await webView.configuration.websiteDataStore.removeData(
                ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast
            )
            screen = .signIn(nil)
        }
    }

    private func stop() {
        stopWaitingForLoginPage()
        destination = .idle
        pendingNavigation = nil
        gatewaySigningIn = false
        webView.stopLoading()
    }

    private func unloadPage() {
        stop()
        webView.load(URLRequest(url: URL(string: "about:blank")!))
    }

    private func load(_ url: URL, destination: Destination) {
        stop()
        self.destination = destination
        didOpenHarness = false
        screen = .loading
        pendingNavigation = webView.load(URLRequest(url: url, timeoutInterval: 20))
    }

    private func waitForLoginPage() {
        guard loginPageTimeout == nil else { return }
        screen = .openingLogin
        loginPageTimeout = Task { [weak self] in
            do {
                try await Task.sleep(for: .seconds(20))
            } catch {
                return
            }
            self?.showLoginFailure(message: "登录页面加载超时，请重试。")
        }
    }

    private func stopWaitingForLoginPage() {
        loginPageTimeout?.cancel()
        loginPageTimeout = nil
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
                    return { status: response.status, body: await response.text() };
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
                guard let body = response["body"] as? String,
                      let tunnel = try RemoteWebFlow.tunnelURL(from: Data(body.utf8)) else {
                    return showOffline()
                }
                load(tunnel, destination: .harness(tunnel))
            case 401:
                unloadPage()
                screen = .signIn(nil)
            case 403:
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
        let policy = navigationPolicy(for: action)
        if policy == .allow, action.targetFrame == nil {
            decisionHandler(.cancel)
            pendingNavigation = webView.load(action.request)
        } else {
            decisionHandler(policy)
        }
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
            if RemoteWebFlow.isLanding(url) {
                waitForLoginPage()
            } else if !RemoteWebFlow.isTrustedLoginPage(url) {
                showUnsupportedLogin()
                return .cancel
            }
        case .harness(let target):
            if RemoteWebFlow.isSameOrigin(url, as: target) {
                if gatewaySigningIn { waitForLoginPage() }
            } else if RemoteWebFlow.isGatewayLogin(url, for: target) {
                if !gatewaySigningIn {
                    gatewaySigningIn = true
                    waitForLoginPage()
                }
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
        decisionHandler(responsePolicy(for: response))
    }

    private func responsePolicy(for response: WKNavigationResponse) -> WKNavigationResponsePolicy {
        guard response.isForMainFrame, let http = response.response as? HTTPURLResponse,
              http.statusCode >= 400 else { return .allow }
        if canShowLogin {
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

    private var canShowLogin: Bool {
        switch destination {
        case .signIn: true
        case .harness: gatewaySigningIn
        default: false
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard let url = webView.url, let navigation else { return }
        if canShowLogin && !RemoteWebFlow.isGo(url) && RemoteWebFlow.isTrustedLoginPage(url) {
            stopWaitingForLoginPage()
            screen = .webLogin
            return
        }
        switch destination {
        case .devices, .signIn:
            if RemoteWebFlow.isLanding(url) {
                stopWaitingForLoginPage()
                destination = .devices
                pendingNavigation = navigation
                screen = .loading
                Task { await readDevices(for: navigation) }
            }
        case .harness(let target):
            if RemoteWebFlow.isSameOrigin(url, as: target) {
                stopWaitingForLoginPage()
                gatewaySigningIn = false
                didOpenHarness = true
                if let connectionMenuScript {
                    webView.evaluateJavaScript(connectionMenuScript, in: nil, in: .defaultClient, completionHandler: nil)
                }
                if case .connectionOptions = screen { return }
                screen = .harness
            }
        case .idle:
            break
        }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        handleNavigationError(error)
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        handleNavigationError(error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if case .idle = destination { return }
        if canShowLogin { showLoginFailure() } else { showConnectionFailure() }
    }

    private func handleNavigationError(_ error: Error) {
        if (error as? URLError)?.code == .cancelled { return }
        if case .idle = destination { return }
        if canShowLogin { showLoginFailure() } else { showConnectionFailure() }
    }

    private func showLoginFailure(message: String = "登录未完成，请重试。") {
        unloadPage()
        screen = .signIn(message)
    }

    private func showUnsupportedLogin() {
        if case .openingLogin = screen { showLoginFailure() }
        loginNotice = true
    }

    private func showOffline() {
        unloadPage()
        screen = .unavailable(title: "没有可用的远程链接", detail: "请在电脑上的 Penguin Remote 打开远程访问，然后重试。")
    }

    private func showAccessDenied() {
        unloadPage()
        screen = .unavailable(title: "暂时无法使用远程访问", detail: "请在 Penguin Go 检查当前账号的 Remote 权限和订阅。")
    }

    private func showConnectionFailure() {
        unloadPage()
        screen = .unavailable(title: "无法连接 Harness", detail: "请检查手机网络和电脑上的远程访问，然后重试。")
    }
}

@MainActor
private final class ConnectionMessageHandler: NSObject, WKScriptMessageHandler {
    private let receive: (WKScriptMessage) -> Void

    init(receive: @escaping (WKScriptMessage) -> Void) {
        self.receive = receive
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        receive(message)
    }
}
