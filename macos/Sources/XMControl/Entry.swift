import AppKit
import SwiftUI

@main
struct Entry {
    @MainActor
    static func main() {
        let args = Array(CommandLine.arguments.dropFirst())
        switch args.first {
        case "--dump":
            dump(query: args.dropFirst().first)
        case "--snapshot" where args.count >= 2:
            Snapshot.run(dir: args[1], query: args.dropFirst(2).first)
        case "--raw", "--device":
            postDebugCommands(args)
        case "--help", "-h":
            print(usage)
        default:
            XMControlApp.main()
        }
    }

    private static let usage = """
        XM Control: menu bar app for Sony 1000XM headphones.

          XMControl                     run the app
          XMControl --dump [device]     connect once, print battery and settings, disconnect
          XMControl --raw <hex>         debug: send a raw payload through the running app
                                        ("2:" prefix for COMMAND_2); needs
                                        `defaults write app.xmcontrol debug -bool true`
          XMControl --device <name>     debug: make the running app switch device
          XMControl --snapshot <dir> [device]
                                        read like --dump, render the panel and settings to PNGs
        """

    /// Connects once, reads, prints and exits. Runs the main run loop, where IOBluetooth delivers.
    @MainActor
    private static func dump(query: String?) -> Never {
        Task { @MainActor in
            let session = DeviceSession(settings: AppSettings())
            exit(await session.dump(query: query))
        }
        RunLoop.main.run()
        exit(0)
    }

    @MainActor
    private static func postDebugCommands(_ args: [String]) {
        let center = DistributedNotificationCenter.default()
        func value(after flag: String) -> String? {
            guard let i = args.firstIndex(of: flag), i + 1 < args.count else { return nil }
            return args[i + 1]
        }
        if let device = value(after: "--device") {
            center.postNotificationName(.xmDevice, object: device, userInfo: nil, deliverImmediately: true)
        }
        if let hex = value(after: "--raw") {
            center.postNotificationName(.xmRaw, object: hex, userInfo: nil, deliverImmediately: true)
        }
        print("Sent to the running app. Replies: log stream --predicate 'subsystem == \"app.xmcontrol\"' --level debug")
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    let session = DeviceSession(settings: AppSettings())

    func applicationDidFinishLaunching(_ notification: Notification) {
        session.start()
    }

    /// Closing the panel or Settings must not quit a menu bar app. SwiftUI would: with a `Window`
    /// scene and a `MenuBarExtra(isInserted:)`, it answers true here.
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }
}

struct XMControlApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        // Read here, not in a Binding getter, so the scene is re-evaluated when it changes.
        let visible = appDelegate.session.state.showsInMenuBar
        MenuBarExtra(isInserted: .constant(visible)) {
            MenuView(session: appDelegate.session)
        } label: {
            MenuBarLabel(session: appDelegate.session)
        }
        .menuBarExtraStyle(.window)

        Window("XM Control Settings", id: "settings") {
            SettingsView(session: appDelegate.session)
        }
        .windowResizability(.contentSize)
        .defaultLaunchBehavior(.suppressed)
    }
}
