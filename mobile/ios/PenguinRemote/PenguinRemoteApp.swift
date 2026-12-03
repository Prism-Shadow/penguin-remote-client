import SwiftUI
import UIKit

@main
struct PenguinRemoteApp: App {
    @UIApplicationDelegateAdaptor(CompletionNotifications.self) private var notifications
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RemoteHome(notifications: notifications)
                .onChange(of: scenePhase, initial: true) { _, phase in
                    guard phase == .active else { return }
                    Task { await notifications.requestAuthorizationIfNeeded() }
                }
        }
    }
}

@MainActor
private struct RemoteHome: View {
    @StateObject private var browser: RemoteBrowser

    init(notifications: CompletionNotifications) {
        _browser = StateObject(wrappedValue: RemoteBrowser(notifications: notifications))
    }

    @Environment(\.colorScheme) private var colorScheme
    @ScaledMetric(relativeTo: .largeTitle) private var appTitleSize = 36.0
    @ScaledMetric(relativeTo: .title) private var sectionTitleSize = 28.0
    @ScaledMetric(relativeTo: .body) private var bodySize = 15.0
    private var colors: FrostPalette { colorScheme == .dark ? .dark : .light }

    private static let remoteMark: Image = {
        if let path = Bundle.main.path(forResource: "PenguinRemoteMark", ofType: "png"),
           let image = UIImage(contentsOfFile: path) {
            return Image(uiImage: image)
        }
        return Image("PenguinRemoteMark")
    }()

    var body: some View {
        VStack(spacing: 0) {
            if showsLoginHeader {
                loginHeader
            }
            ZStack {
                HarnessWebView(webView: browser.webView)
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
                Text("已有文件正在下载或保存，请稍后再试。")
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
        .alert("无法在 App 内打开此登录方式", isPresented: $browser.loginNotice) {
            Button("返回") {}
        } message: {
            Text("请使用 Penguin Go 登录页支持的手机号、邮箱或密码登录。")
        }
        .alert("无法下载或保存文件，请重试。", isPresented: $browser.downloadFailed) {
            Button("好") {}
        }
    }

    private var ignoredContainerEdges: Edge.Set {
        if case .harness = browser.screen { return .bottom }
        return []
    }

    private var showsLoginHeader: Bool {
        switch browser.screen {
        case .openingLogin, .webLogin: true
        default: false
        }
    }

    private var loginHeader: some View {
        HStack(spacing: 0) {
            Button("取消", action: browser.cancelSignIn)
                .buttonStyle(.plain)
                .frame(minWidth: 72, maxWidth: 72, minHeight: 48)
                .foregroundStyle(colors.muted)
            Text("登录 Penguin Go")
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
        case .loading:
            progress("正在连接")
        case .openingLogin:
            progress("正在打开登录")
        case .signIn(let message):
            nativePage {
                Self.remoteMark
                    .resizable()
                    .scaledToFit()
                    .frame(width: 64, height: 64)
                    .accessibilityHidden(true)
                    .padding(.bottom, 18)
                heading("Penguin Remote", size: appTitleSize, tracking: -appTitleSize * 0.03)
                description("从手机继续使用你电脑上的 Harness。")
                    .padding(.top, 9)
                if let message {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(colors.danger)
                        .padding(13.5)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(colors.dangerSurface, in: RoundedRectangle(cornerRadius: 12))
                        .padding(.top, 13.5)
                }
                Button("登录 Penguin Go", action: browser.signIn)
                    .buttonStyle(FrostButtonStyle(variant: .primary, colors: colors, fontSize: bodySize))
                    .padding(.top, 22.5)
            }
        case .connectionOptions:
            nativePage {
                heading("连接选项")
                nativeActions(primaryTitle: "继续使用 Harness", primaryAction: browser.resumeHarness,
                              showReconnect: true)
            }
        case .unavailable(let title, let detail):
            nativePage {
                heading(title)
                description(detail).padding(.top, 9)
                nativeActions(primaryTitle: "重试", primaryAction: browser.connect, showReconnect: false)
            }
        case .webLogin, .harness:
            EmptyView()
        }
    }

    private func progress(_ title: String) -> some View {
        VStack(spacing: 13.5) {
            ProgressView()
                .accessibilityHidden(true)
            description(title)
                .multilineTextAlignment(.center)
        }
        .padding(.horizontal, 27)
    }

    private func nativePage<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0, content: content)
                .frame(maxWidth: 420)
                .padding(27)
                .frame(maxWidth: .infinity)
        }
        .defaultScrollAnchor(.center)
    }

    private func heading(_ title: String, size: Double? = nil, tracking: Double? = nil) -> some View {
        let fontSize = size ?? sectionTitleSize
        return Text(title)
            .font(.system(size: fontSize))
            .tracking(tracking ?? -fontSize * 0.025)
            .foregroundStyle(colors.foreground)
            .accessibilityAddTraits(.isHeader)
    }

    private func description(_ text: String) -> some View {
        Text(text)
            .font(.system(size: bodySize))
            .foregroundStyle(colors.muted)
            .lineSpacing(bodySize * 0.2)
    }

    private func nativeActions(primaryTitle: String, primaryAction: @escaping () -> Void,
                               showReconnect: Bool) -> some View {
        VStack(spacing: 9) {
            Button(primaryTitle, action: primaryAction)
                .buttonStyle(FrostButtonStyle(variant: .primary, colors: colors, fontSize: bodySize))
            if showReconnect {
                Button("重新连接", action: browser.connect)
                    .buttonStyle(FrostButtonStyle(variant: .secondary, colors: colors, fontSize: bodySize))
            }
            Button("退出登录", role: .destructive, action: browser.signOut)
                .buttonStyle(FrostButtonStyle(variant: .danger, colors: colors, fontSize: bodySize))
        }
        .padding(.top, 22.5)
    }
}

private struct FrostButtonStyle: ButtonStyle {
    enum Variant {
        case primary, secondary, danger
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
            .background(variant == .primary ? colors.accent : colors.surface, in: Capsule())
            .overlay {
                if variant != .primary {
                    Capsule().strokeBorder(colors.line, lineWidth: 1)
                }
            }
            .contentShape(Capsule())
            .opacity(configuration.isPressed ? 0.86 : 1)
    }

    private var ink: Color {
        switch variant {
        case .primary: colors.accentForeground
        case .secondary: colors.foreground
        case .danger: colors.danger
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
