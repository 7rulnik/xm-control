import AppKit
import SwiftUI

/// `--snapshot <dir> [device]`: reads the device like `--dump`, then renders the menu panel and the
/// settings window to PNGs (for checking layouts and for README screenshots).
@MainActor
enum Snapshot {
    static func run(dir: String, query: String?) -> Never {
        Task { @MainActor in
            let session = DeviceSession(settings: AppSettings())
            let code = await session.dump(query: query)
            if code != 0 {
                // No device (or the running app holds its channel): lay out a typical over-ear state.
                print("Using a sample WH-1000XM6 state")
                session.overrideStateForSnapshot { s in
                    s.status = .connected
                    s.overEar = true
                    s.deviceName = "WH-1000XM6"
                    s.battery = Battery(level: 98, charging: false)
                    s.noise = .init(mode: .noiseCancelling, focusOnVoice: false, ambientLevel: 20)
                    s.eqCaps = .init(type: 0x04, bands: 10, steps: 13, presets: [0x00, 0x30, 0x31, 0x32, 0x33, 0x20, 0xa0, 0xa1, 0xa2])
                    s.eq = .init(type: 0x04, preset: 0x00, bands: Array(repeating: 6, count: 10))
                    s.eqHz = [31, 63, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
                    s.panelEnabled = true
                    s.assistant = 0x30
                    s.voiceGuidance = true
                    s.promptVolume = 0
                }
            }
            NSApplication.shared.setActivationPolicy(.prohibited)
            for dark in [false, true] {
                let suffix = dark ? "-dark" : ""
                render(MenuView(session: session), dark: dark, to: "\(dir)/menu\(suffix).png")
                render(SettingsView(session: session), dark: dark, to: "\(dir)/settings\(suffix).png")
            }
            // Earbuds layout (touch controls, three batteries, ambient), whatever is connected.
            session.overrideStateForSnapshot { s in
                s.overEar = false
                s.deviceName = "WF-1000XM5"
                s.battery = nil
                s.left = Battery(level: 80, charging: false)
                s.right = Battery(level: 75, charging: true)
                s.caseBattery = Battery(level: 60, charging: false)
                s.noise = .init(mode: .ambient, focusOnVoice: true, ambientLevel: 14)
                s.touch = .init(leftCode: 0xff, rightCode: 0x20)
                s.assistant = 0xff
                s.lastGesture = "Left double tap → Volume down"
                s.devices = [
                    DeviceInfo(address: "a", name: "WF-1000XM5", connected: true),
                    DeviceInfo(address: "b", name: "WH-1000XM6 with a rather long name", connected: true),
                ]
            }
            UserDefaults.standard.set(true, forKey: "showEqBands")
            render(MenuView(session: session), dark: false, to: "\(dir)/menu-earbuds.png")
            render(SettingsView(session: session), dark: false, to: "\(dir)/settings-earbuds.png")
            UserDefaults.standard.removeObject(forKey: "showEqBands")
            exit(0)
        }
        RunLoop.main.run()
        exit(0)
    }

    private static func render(_ view: some View, dark: Bool, to path: String) {
        let host = NSHostingView(rootView: view.background(Color(nsColor: .windowBackgroundColor)))
        host.appearance = NSAppearance(named: dark ? .darkAqua : .aqua)
        host.setFrameSize(host.fittingSize)
        let window = NSWindow(contentRect: host.frame, styleMask: [.borderless], backing: .buffered, defer: false)
        window.appearance = host.appearance
        window.contentView = host
        host.layoutSubtreeIfNeeded()
        guard let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds) else { return }
        host.cacheDisplay(in: host.bounds, to: rep)
        do {
            try rep.representation(using: .png, properties: [:])?.write(to: URL(fileURLWithPath: path))
            print("Wrote \(path)")
        } catch {
            print("Couldn't write \(path): \(error.localizedDescription)")
        }
    }
}
