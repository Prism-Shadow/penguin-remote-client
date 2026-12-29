import SwiftUI
import UIKit

@main
@MainActor
struct PenguinRemoteApp: App {
    @UIApplicationDelegateAdaptor(CompletionNotifications.self) private var notifications
    @StateObject private var updates = AppUpdateManager()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RemoteHome(notifications: notifications, updates: updates)
                .onChange(of: scenePhase, initial: true) { _, phase in
                    guard phase == .active else { return }
                    Task {
                        await notifications.requestAuthorizationIfNeeded()
                        updates.check()
                    }
                }
        }
    }
}

@MainActor
private struct RemoteHome: View {
    @StateObject private var browser: RemoteBrowser

    @ObservedObject private var updates: AppUpdateManager
    @State private var showingAbout = false
    @State private var dismissingAbout = false

    init(notifications: CompletionNotifications, updates: AppUpdateManager) {
        self.updates = updates
        _browser = StateObject(wrappedValue: RemoteBrowser(notifications: notifications))
    }

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.colorScheme) private var colorScheme
    @ScaledMetric(relativeTo: .largeTitle) private var appTitleSize = 36.0
    @ScaledMetric(relativeTo: .title) private var sectionTitleSize = 28.0
    @ScaledMetric(relativeTo: .body) private var bodySize = 15.0
    @ScaledMetric(relativeTo: .body) private var smallTextSize = 13.0
    private var colors: FrostPalette { colorScheme == .dark ? .dark : .light }

    private static let remoteMark = bundledImage("PenguinRemoteMark")

    private static func bundledImage(_ name: String) -> Image {
        if let path = Bundle.main.path(forResource: name, ofType: "png"),
           let image = UIImage(contentsOfFile: path) {
            return Image(uiImage: image)
        }
        return Image(name)
    }

    var body: some View {
        VStack(spacing: 0) {
            switch browser.screen {
            case .loginProgress, .webLogin:
                progressHeader("sign_in", cancel: browser.cancelSignIn)
            case .connectingHarness:
                progressHeader("app_name", cancel: browser.cancelHarnessConnection)
            default:
                EmptyView()
            }
            ZStack {
                HarnessWebView(webView: browser.webView, selectionTint: browser.selectionTint)
                    .tint(Color(uiColor: browser.selectionTint))
                    .opacity(browser.showsWebContent ? 1 : 0)
                    .allowsHitTesting(browser.showsWebContent)
                    .accessibilityHidden(!browser.showsWebContent)
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 24).onEnded { drag in
                            guard drag.startLocation.x <= 20, drag.translation.width >= 64,
                                  abs(drag.translation.height) < drag.translation.width / 2 else { return }
                            browser.goBackOrOpenConnectionOptions()
                        }
                    )
                overlay
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .ignoresSafeArea(.container, edges: ignoredContainerEdges)
        .background(colors.canvas.ignoresSafeArea())
        .tint(colors.accent)
        .overlay(alignment: .bottom) {
            if browser.downloadBusy {
                Text("download_busy")
                    .font(.footnote)
                    .padding(12)
                    .background(.regularMaterial, in: Capsule())
                    .padding(.bottom, 32)
                    .allowsHitTesting(false)
                    .task {
                        try? await Task.sleep(for: .seconds(2))
                        if !Task.isCancelled { browser.downloadBusy = false }
                    }
            }
        }
        .onAppear { browser.start() }
        .onChange(of: scenePhase) { _, _ in
            browser.dismissHarnessKeyboard()
        }
        .sheet(isPresented: $showingAbout, onDismiss: { dismissingAbout = false }) {
            aboutPanel
        }
        .onChange(of: updates.notice) { _, notice in
            if notice != nil { closeAbout() }
        }
        .onChange(of: canShowAbout) { _, allowed in
            if !allowed { closeAbout() }
        }
        .alert("unsupported_login_title", isPresented: $browser.loginNotice) {
            Button("back") {}
        } message: {
            Text("unsupported_login")
        }
        .alert("notification_reload_title", isPresented: $browser.notificationReloadNotice) {
            Button("notification_reload_open", action: browser.confirmNotificationReload)
            Button("cancel", role: .cancel, action: browser.cancelNotificationReload)
        } message: {
            Text("notification_reload_detail")
        }
        .alert("browser_unavailable", isPresented: $browser.browserUnavailable) {
            Button("ok") {}
        }
        .alert("download_failed", isPresented: $browser.downloadFailed) {
            Button("ok") {}
        }
        .alert(updateTitle, isPresented: updatePresented, presenting: updates.notice) { notice in
            if case .available = notice {
                Button("update_later", role: .cancel) {}
                Button("update_now", action: updates.openStore)
            } else {
                Button("ok") {}
            }
        } message: { notice in
            switch notice {
            case .available(let remote):
                Text(verbatim: String(format: NSLocalizedString("update_detail", comment: ""), updates.version, remote))
            case .message(let text):
                Text(verbatim: text)
            }
        }
    }

    private var updateTitle: LocalizedStringKey {
        if case .available = updates.notice { return "update_found" }
        return "update_check"
    }

    private var updatePresented: Binding<Bool> {
        Binding(get: {
            guard scenePhase == .active, updates.notice != nil, !showingAbout, !dismissingAbout,
                  !browser.loginNotice,
                  !browser.notificationReloadNotice, !browser.browserUnavailable,
                  !browser.downloadActive, !browser.downloadFailed, !browser.downloadBusy else { return false }
            switch browser.screen {
            case .loading, .loginProgress, .webLogin, .connectingHarness: return false
            case .signIn, .connectionOptions, .unavailable, .harness: return true
            }
        }, set: { presented in
            if !presented { updates.dismiss() }
        })
    }

    private var ignoredContainerEdges: Edge.Set {
        if case .harness = browser.screen { return .bottom }
        return []
    }

    private func progressHeader(_ title: LocalizedStringKey, cancel: @escaping () -> Void) -> some View {
        HStack(spacing: 0) {
            Button("cancel", action: cancel)
                .buttonStyle(.plain)
                .frame(minWidth: 72, maxWidth: 72, minHeight: 48)
                .foregroundStyle(colors.muted)
            Text(title)
                .fontWeight(.medium)
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .foregroundStyle(colors.foreground)
            Spacer().frame(width: 72)
        }
        .font(.system(size: bodySize))
        .frame(minHeight: 52)
        .background(colors.surface)
    }

    @ViewBuilder
    private var overlay: some View {
        switch browser.screen {
        case .loading, .connectingHarness:
            progress("connecting")
        case .loginProgress(let message):
            progress(message)
        case .signIn(let message):
            signInPage(message: message)
        case .connectionOptions:
            connectionPage(title: "connection_options", primaryTitle: "resume_harness",
                           primaryAction: browser.resumeHarness, showReconnect: true)
        case .unavailable(let title, let detail):
            connectionPage(title: title, detail: detail, primaryTitle: "retry", primaryAction: browser.connect)
        case .webLogin, .harness:
            EmptyView()
        }
    }

    private func signInPage(message: LocalizedStringKey?) -> some View {
        GeometryReader { geometry in
            let compact = geometry.size.width < 360
            let titleSize = compact ? sectionTitleSize : appTitleSize
            nativePage(minHeight: geometry.size.height) {
                Spacer(minLength: 13.5)
                Self.remoteMark
                    .resizable()
                    .scaledToFit()
                    .frame(width: 104, height: 104)
                    .accessibilityHidden(true)
                    .padding(.bottom, 18)
                heading("app_name", size: titleSize, tracking: -titleSize * (compact ? 0.025 : 0.03))
                description("tagline", size: compact ? smallTextSize : bodySize)
                    .padding(.top, 9)
                if let message {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(colors.danger)
                        .padding(13.5)
                        .frame(maxWidth: .infinity)
                        .background(colors.dangerSurface, in: RoundedRectangle(cornerRadius: 12))
                        .padding(.top, 13.5)
                }
                Button("sign_in", action: browser.signIn)
                    .buttonStyle(FrostButtonStyle(variant: .primary, colors: colors, fontSize: bodySize))
                    .padding(.top, 22.5)
                Spacer(minLength: 27)
                privacyLink
            }
        }
    }

    private func progress(_ title: LocalizedStringKey) -> some View {
        VStack(spacing: 13.5) {
            ProgressView()
                .accessibilityHidden(true)
            description(title)
                .multilineTextAlignment(.center)
        }
        .padding(.horizontal, 27)
    }

    private func nativePage<Content: View>(minHeight: CGFloat, @ViewBuilder content: () -> Content) -> some View {
        ScrollView {
            VStack(spacing: 0, content: content)
                .frame(maxWidth: 420)
                .padding(.horizontal, 27)
                .padding(.top, 13.5)
                .frame(maxWidth: .infinity, minHeight: minHeight)
                .multilineTextAlignment(.center)
        }
        .scrollBounceBehavior(.basedOnSize)
    }

    private func heading(_ title: LocalizedStringKey, size: Double? = nil, tracking: Double? = nil) -> some View {
        let fontSize = size ?? sectionTitleSize
        return Text(title)
            .font(.system(size: fontSize))
            .tracking(tracking ?? -fontSize * 0.025)
            .foregroundStyle(colors.foreground)
            .accessibilityAddTraits(.isHeader)
    }

    private func description(_ text: LocalizedStringKey, size: Double? = nil) -> some View {
        let fontSize = size ?? bodySize
        return Text(text)
            .font(.system(size: fontSize))
            .foregroundStyle(colors.muted)
            .lineSpacing(fontSize * 0.2)
    }

    private enum FooterLabelCenter: AlignmentID {
        static func defaultValue(in context: ViewDimensions) -> CGFloat { context[VerticalAlignment.center] }
    }

    private var privacyLink: some View {
        browserLink("privacy_policy", url: URL(string: "https://go.penguin.ooo/privacy/remote")!, color: colors.muted)
    }

    private var deleteAccountLink: some View {
        browserLink("delete_account", url: URL(string: "https://qying.site/account-deletion")!, color: colors.danger)
    }

    private func browserLink(_ title: LocalizedStringKey, url: URL, color: Color) -> some View {
        Button {
            browser.openSystemBrowser(url)
        } label: {
            Text(title)
                .font(.system(size: bodySize * 14 / 15, weight: .medium))
                .foregroundStyle(color)
                .multilineTextAlignment(.center)
                .alignmentGuide(VerticalAlignment(FooterLabelCenter.self)) { $0[VerticalAlignment.center] }
                .padding(.horizontal, 12)
                // Keep the original 18 pt of total padding and let large labels grow upward.
                .frame(minHeight: 17)
                .padding(.top, 16)
                .padding(.bottom, 2)
                .frame(maxWidth: .infinity, minHeight: 48, alignment: .bottom)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private func connectionPage(title: LocalizedStringKey, detail: LocalizedStringKey? = nil,
                                primaryTitle: LocalizedStringKey, primaryAction: @escaping () -> Void,
                                showReconnect: Bool = false) -> some View {
        let state = showReconnect ? "options" : "failure"
        let theme = colorScheme == .dark ? "dark" : "light"
        return GeometryReader { geometry in
            nativePage(minHeight: geometry.size.height) {
                HStack(spacing: 0) {
                    Color.clear.frame(width: 48, height: 48)
                    HStack(spacing: 9) {
                        Self.remoteMark
                            .resizable()
                            .scaledToFit()
                            .frame(width: 32, height: 32)
                            .accessibilityHidden(true)
                        Text("app_name").font(.system(size: bodySize, weight: .semibold))
                    }
                    .frame(maxWidth: .infinity)
                    .foregroundStyle(colors.foreground)
                    Button(action: { showingAbout = true }) {
                        Image(systemName: "info.circle")
                            .font(.system(size: 20))
                            .foregroundStyle(colors.muted)
                            .frame(width: 48, height: 48)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text("about_app"))
                }
                Spacer(minLength: 13.5)
                Self.bundledImage("connection-\(state)-\(theme)")
                    .renderingMode(.original)
                    .resizable()
                    .aspectRatio(828.0 / 582.0, contentMode: .fit)
                    .frame(maxWidth: 275)
                    .accessibilityHidden(true)
                    .padding(.bottom, 13.5)
                heading(title)
                if let detail {
                    description(detail)
                        .frame(maxWidth: 294)
                        .padding(.top, 9)
                }
                VStack(spacing: 9) {
                    Button(action: primaryAction) {
                        HStack(spacing: showReconnect ? 9 : 4.5) {
                            if !showReconnect {
                                RetryIcon()
                                    .frame(width: bodySize * 13 / 15, height: bodySize * 13 / 15)
                                    .accessibilityHidden(true)
                            }
                            Text(primaryTitle)
                            if showReconnect {
                                Image(systemName: "arrow.right")
                                    .accessibilityHidden(true)
                            }
                        }
                    }
                    .buttonStyle(FrostButtonStyle(variant: .primary, colors: colors, fontSize: bodySize))
                    if showReconnect {
                        Button("reconnect", action: browser.connect)
                            .buttonStyle(FrostButtonStyle(variant: .secondary, colors: colors, fontSize: bodySize))
                    }
                    Button("sign_out", role: .destructive, action: browser.signOut)
                        .buttonStyle(FrostButtonStyle(variant: .ghost, colors: colors, fontSize: bodySize))
                }
                .padding(.top, 27)
                // Keep the former 9 pt gap above the divider even when the spacers collapse.
                Spacer(minLength: 36)
                connectionFooter
            }
        }
    }

    private var canShowAbout: Bool {
        guard !browser.notificationReloadNotice else { return false }
        switch browser.screen {
        case .connectionOptions, .unavailable: return true
        default: return false
        }
    }

    private func closeAbout() {
        guard showingAbout else { return }
        // Let the sheet finish dismissing before presenting the update alert.
        dismissingAbout = true
        showingAbout = false
    }

    private var aboutPanel: some View {
        ScrollView {
            VStack(spacing: 0) {
                Self.remoteMark
                    .resizable()
                    .scaledToFit()
                    .frame(width: 58, height: 58)
                    .accessibilityHidden(true)
                Text("app_name")
                    .font(.system(size: bodySize * 4 / 3, weight: .semibold))
                    .foregroundStyle(colors.foreground)
                    .padding(.top, 13.5)
                Text(verbatim: String(format: NSLocalizedString("update_version", comment: ""), updates.version))
                    .font(.system(size: bodySize * 14 / 15))
                    .foregroundStyle(colors.muted)
                    .padding(.top, 4.5)
                Button(action: { updates.check(manual: true) }) {
                    Text(updates.checking ? LocalizedStringKey("update_checking") : LocalizedStringKey("update_check"))
                }
                .buttonStyle(FrostButtonStyle(variant: .primary, colors: colors, fontSize: bodySize))
                .disabled(updates.checking)
                .padding(.top, 27)
            }
            .multilineTextAlignment(.center)
            .padding(.horizontal, 27)
            .padding(.top, 40)
            .padding(.bottom, 18)
        }
        .scrollBounceBehavior(.basedOnSize)
        .presentationDetents([.height(260), .large])
        .presentationDragIndicator(.visible)
        .presentationBackground(colors.surface)
    }

    private var connectionFooter: some View {
        VStack(spacing: 0) {
            Rectangle().fill(colors.line).frame(height: 1)
            ViewThatFits(in: .horizontal) {
                HStack(alignment: VerticalAlignment(FooterLabelCenter.self), spacing: 9) {
                    privacyLink
                    if browser.sessionConfirmed {
                        Rectangle().fill(colors.line).frame(width: 1, height: 13)
                        deleteAccountLink
                    }
                }
                    .fixedSize(horizontal: true, vertical: false)
                VStack(spacing: 0) {
                    privacyLink
                    if browser.sessionConfirmed { deleteAccountLink }
                }
            }
        }
    }
}

// Penguin UI rotateCcw, on its 24-point grid.
private struct RetryIcon: View {
    var body: some View {
        Canvas { context, size in
            context.scaleBy(x: size.width / 24, y: size.height / 24)
            var path = Path()
            path.addRelativeArc(center: CGPoint(x: 12, y: 12), radius: 9,
                                startAngle: .degrees(180), delta: .degrees(-315))
            path.move(to: CGPoint(x: 3, y: 4))
            path.addLine(to: CGPoint(x: 3, y: 9))
            path.addLine(to: CGPoint(x: 8, y: 9))
            context.stroke(path, with: .foreground,
                           style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round))
        }
    }
}

private struct FrostButtonStyle: ButtonStyle {
    enum Variant {
        case primary, secondary, ghost
    }

    let variant: Variant
    let colors: FrostPalette
    let fontSize: Double

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: fontSize, weight: .medium))
            .multilineTextAlignment(.center)
            .foregroundStyle(ink)
            .padding(.horizontal, 18)
            .padding(.vertical, 9)
            .frame(maxWidth: .infinity, minHeight: 48)
            .background(fill, in: Capsule())
            .overlay {
                if variant == .secondary {
                    Capsule().strokeBorder(colors.line, lineWidth: 1)
                }
            }
            .contentShape(Capsule())
            .opacity(configuration.isPressed ? 0.86 : 1)
    }

    private var fill: Color {
        switch variant {
        case .primary: colors.accent
        case .secondary: colors.surface
        case .ghost: .clear
        }
    }

    private var ink: Color {
        switch variant {
        case .primary: colors.accentForeground
        case .secondary: colors.foreground
        case .ghost: colors.muted
        }
    }
}

// Penguin UI 0.2.16 Frost surface, text, accent and danger tokens.
private struct FrostPalette {
    let canvas, surface, foreground, muted, accent, accentForeground, line, danger, dangerSurface: Color

    static let light = FrostPalette(
        canvas: rgb(0xFAFAFA), surface: rgb(0xFFFFFF), foreground: rgb(0x232527), muted: rgb(0x686C71),
        accent: rgb(0x232527), accentForeground: rgb(0xFFFFFF), line: rgb(0xD0D3D6),
        danger: rgb(0xC72D06), dangerSurface: rgb(0xFCEBE8)
    )

    static let dark = FrostPalette(
        canvas: rgb(0x1B1C1E), surface: rgb(0x232426), foreground: rgb(0xE4E4E5), muted: rgb(0xADAEB0),
        accent: rgb(0xF5F5F6), accentForeground: rgb(0x111214), line: Color.white.opacity(0.16),
        danger: rgb(0xF0765A), dangerSurface: rgb(0xE94E2A).opacity(0.16)
    )

    private static func rgb(_ hex: UInt32) -> Color {
        Color(red: Double((hex >> 16) & 0xff) / 255,
              green: Double((hex >> 8) & 0xff) / 255,
              blue: Double(hex & 0xff) / 255)
    }
}
