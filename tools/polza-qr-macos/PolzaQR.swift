import CoreImage
import CoreImage.CIFilterBuiltins
import AppKit

enum KeyQR {
    static func image(for key: String) -> CGImage? {
        guard key.range(of: #"\A[A-Za-z0-9._~-]{12,512}\z"#, options: .regularExpression) != nil else {
            return nil
        }
        let generator = CIFilter.qrCodeGenerator()
        generator.message = Data("lifelogger:polza:v1:\(key)".utf8)
        generator.correctionLevel = "M"
        guard let qr = generator.outputImage else { return nil }
        let padded = qr.extent.insetBy(dx: -4, dy: -4)
        let canvas = qr.composited(over: CIImage(color: .white)).cropped(to: padded)
        return CIContext(options: [.useSoftwareRenderer: true]).createCGImage(canvas, from: padded)
    }
}

@main
@MainActor
final class App: NSObject, NSApplicationDelegate {
    private let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 150),
                                  styleMask: [.titled, .closable], backing: .buffered, defer: false)
    private let field = NSSecureTextField()
    private let hint = NSTextField(wrappingLabelWithString: "")
    private let image = NSView()
    private let button = NSButton()
    private var showing = false

    static func main() {
        let app = NSApplication.shared
        let controller = App()
        app.setActivationPolicy(.regular)
        app.delegate = controller
        withExtendedLifetime(controller) { app.run() }
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        let menu = NSMenu()
        let edit = NSMenu(title: "Правка")
        edit.addItem(withTitle: "Вставить", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: "Выделить всё", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        let editItem = NSMenuItem()
        menu.addItem(editItem)
        editItem.submenu = edit
        NSApp.mainMenu = menu
        window.title = "Lifelogger QR"
        window.sharingType = .none
        field.placeholderString = "API-ключ Polza.ai"
        button.bezelStyle = .rounded
        button.target = self
        button.action = #selector(toggle)
        button.keyEquivalent = "\r"
        field.target = self
        field.action = #selector(toggle)
        image.wantsLayer = true
        image.layer?.magnificationFilter = .nearest
        image.layer?.minificationFilter = .nearest
        for view in [hint, field, image, button] { window.contentView?.addSubview(view) }
        layout()
        window.center()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    private func layout() {
        let height = showing ? 418 : 150
        window.setContentSize(NSSize(width: 400, height: height))
        hint.frame = NSRect(x: 22, y: height - 58, width: 356, height: 38)
        hint.stringValue = showing ? "В Lifelogger откройте Настройки → Распознавание речи → Подключить по QR." : "Введите ключ Polza.ai, чтобы подключить Lifelogger."
        field.frame = NSRect(x: 22, y: 59, width: 356, height: 25)
        field.isHidden = showing
        image.isHidden = !showing
        button.title = showing ? "Скрыть QR-код" : "Показать QR-код"
        button.sizeToFit()
        button.setFrameOrigin(NSPoint(x: 20, y: 14))
        if !showing { window.makeFirstResponder(field) }
    }

    @objc private func toggle() {
        if showing {
            image.layer?.contents = nil
        } else {
            guard let qr = KeyQR.image(for: field.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)) else {
                hint.stringValue = "Проверьте формат ключа Polza.ai."
                return
            }
            field.stringValue = ""
            let side = qr.width * (300 / qr.width)
            image.frame = NSRect(x: (400 - side) / 2, y: 52, width: side, height: side)
            image.layer?.contents = qr
        }
        showing.toggle()
        layout()
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
}
