import UIKit
import WebKit

@MainActor
final class HarnessDownload: NSObject, WKScriptMessageHandlerWithReply, UIDocumentPickerDelegate {
    private struct Transfer {
        let id: String
        let file: URL
        let sink: FileHandle
    }

    private static let bridge = "PenguinRemoteDownload"
    private static let maxBase64 = 87_384 // Base64 length of 64 KiB
    private static let stagingDirectory = FileManager.default.temporaryDirectory
        .appendingPathComponent("HarnessDownloads", isDirectory: true)
    private static let cleanedAbandonedDownloads: Void = {
        try? FileManager.default.removeItem(at: stagingDirectory)
    }()
    private weak var webView: WKWebView?
    private let activeHarness: () -> URL?
    private let showFailure: () -> Void
    private let showBusy: () -> Void
    private var receiving: Transfer?
    private var exporting: URL?

    private lazy var script: String? = {
        #if SWIFT_PACKAGE
        let bundle = Bundle.module
        #else
        let bundle = Bundle.main
        #endif
        guard let url = bundle.url(forResource: "harness-download", withExtension: "js") else { return nil }
        return try? String(contentsOf: url, encoding: .utf8)
    }()

    init(webView: WKWebView, activeHarness: @escaping () -> URL?, showFailure: @escaping () -> Void,
         showBusy: @escaping () -> Void) {
        self.webView = webView
        self.activeHarness = activeHarness
        self.showFailure = showFailure
        self.showBusy = showBusy
        super.init()
        webView.configuration.userContentController.addScriptMessageHandler(self, contentWorld: .page, name: Self.bridge)
    }

    static func removeAbandonedDownloads() {
        _ = cleanedAbandonedDownloads
    }

    func prepare(for target: URL) {
        guard let host = target.host, let script else { return }
        // During gateway authentication only the selected tunnel installs the page-world hook.
        let source = "if (location.origin === \(String(reflecting: "https://\(host.lowercased())"))) {\n\(script)\n}"
        webView?.configuration.userContentController.addUserScript(
            WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        )
    }

    func stop() {
        cancelTransfer()
        webView?.configuration.userContentController.removeAllUserScripts()
    }

    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage,
                               replyHandler: @escaping (Any?, String?) -> Void) {
        guard let webView, message.webView === webView, message.frameInfo.isMainFrame,
              let target = activeHarness(), let source = message.frameInfo.request.url,
              RemoteWebFlow.isSameOrigin(source, as: target),
              message.frameInfo.securityOrigin.protocol == "https",
              message.frameInfo.securityOrigin.host.lowercased() == target.host?.lowercased(),
              let data = message.body as? [String: String], let operation = data["op"] else {
            replyHandler("error", nil)
            return
        }
        if operation == "busy" {
            showBusy()
            replyHandler("ok", nil)
            return
        }
        guard let id = data["id"], UUID(uuidString: id) != nil else {
            replyHandler("error", nil)
            return
        }
        do {
            replyHandler(try receive(operation, id: id, data: data), nil)
        } catch {
            cancelTransfer()
            replyHandler("error", nil)
        }
    }

    private func receive(_ operation: String, id: String, data: [String: String]) throws -> String {
        switch operation {
        case "begin":
            guard receiving == nil, exporting == nil else {
                showBusy()
                return "busy"
            }
            let name = (data["name"] ?? "").components(separatedBy: CharacterSet(charactersIn: "/\\")).last ?? ""
            let cleaned = name.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }
            let filename = String(String.UnicodeScalarView(cleaned)).trimmingCharacters(in: .whitespacesAndNewlines)
            let directory = Self.stagingDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let file = directory.appendingPathComponent(["", ".", ".."].contains(filename) ? "download" : filename)
            do {
                try Data().write(to: file)
                receiving = Transfer(id: id, file: file, sink: try FileHandle(forWritingTo: file))
            } catch {
                remove(file)
                throw error
            }
        case "chunk":
            guard let transfer = receiving, transfer.id == id,
                  let encoded = data["data"], encoded.utf8.count <= Self.maxBase64,
                  let bytes = Data(base64Encoded: encoded) else { return "error" }
            try transfer.sink.write(contentsOf: bytes)
        case "finish":
            guard let transfer = receiving, transfer.id == id else { return "error" }
            try transfer.sink.close()
            guard let presenter = webView?.window?.rootViewController, presenter.presentedViewController == nil
            else { return "error" }
            receiving = nil
            exporting = transfer.file
            let picker = UIDocumentPickerViewController(forExporting: [transfer.file], asCopy: true)
            picker.delegate = self
            presenter.present(picker, animated: true)
        case "error":
            if receiving == nil || receiving?.id == id {
                cancelTransfer()
                showFailure()
            }
        default:
            return "error"
        }
        return "ok"
    }

    func cancelTransfer() {
        guard let transfer = receiving else { return }
        receiving = nil
        try? transfer.sink.close()
        remove(transfer.file)
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        finishExport()
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        finishExport()
    }

    private func finishExport() {
        if let exporting { remove(exporting) }
        exporting = nil
    }

    private func remove(_ file: URL) {
        try? FileManager.default.removeItem(at: file.deletingLastPathComponent())
    }
}
