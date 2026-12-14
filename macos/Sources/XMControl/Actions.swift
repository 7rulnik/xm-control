import AppKit
import AVFoundation
import XMProtocol

/// What a custom gesture does on the Mac.
@MainActor
enum GestureActions {
    static func perform(_ action: GestureAction, session: DeviceSession) {
        switch action {
        case .nothing: break
        case .volumeUp: MediaKeys.press(.soundUp)
        case .volumeDown: MediaKeys.press(.soundDown)
        case .playPause: MediaKeys.press(.play)
        case .nextTrack: MediaKeys.press(.next)
        case .previousTrack: MediaKeys.press(.previous)
        case .noiseAmbientToggle:
            session.changeNoise { $0 == .noiseCancelling ? .ambient : .noiseCancelling }
        case .noiseCycle:
            session.changeNoise { mode in
                switch mode {
                case .noiseCancelling: .ambient
                case .ambient: .off
                case .off: .noiseCancelling
                }
            }
        case .voiceAssistant: openSiri()
        }
    }

    private static func openSiri() {
        let siri = URL(fileURLWithPath: "/System/Applications/Siri.app")
        NSWorkspace.shared.openApplication(at: siri, configuration: NSWorkspace.OpenConfiguration())
    }
}

/// Media keys as the keyboard sends them (NX_SYSDEFINED, subtype 8). Posting them needs the
/// Accessibility permission; the system then routes them to the Now Playing app and shows the HUD.
@MainActor
enum MediaKeys {
    enum Key: Int {
        case soundUp = 0 // NX_KEYTYPE_SOUND_UP
        case soundDown = 1 // NX_KEYTYPE_SOUND_DOWN
        case play = 16 // NX_KEYTYPE_PLAY
        case next = 17 // NX_KEYTYPE_NEXT
        case previous = 18 // NX_KEYTYPE_PREVIOUS
    }

    static var allowed: Bool { CGPreflightPostEventAccess() }

    /// Shows the system prompt and adds the app to Privacy & Security › Accessibility.
    static func requestAccess() { _ = CGRequestPostEventAccess() }

    static func openAccessibilitySettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility") {
            NSWorkspace.shared.open(url)
        }
    }

    static func press(_ key: Key) {
        if !allowed {
            Log.info("media key \(key) not sent: no Accessibility permission")
            return
        }
        for down in [true, false] {
            let flags = down ? 0xa00 : 0xb00
            let event = NSEvent.otherEvent(
                with: .systemDefined,
                location: .zero,
                modifierFlags: NSEvent.ModifierFlags(rawValue: UInt(flags)),
                timestamp: 0,
                windowNumber: 0,
                context: nil,
                subtype: 8,
                data1: (key.rawValue << 16) | flags,
                data2: -1
            )
            event?.cgEvent?.post(tap: .cghidEventTap)
        }
    }
}

/// Spoken confirmations through the headphones, standing in for Sony's own voice prompt, which the
/// headphones only play when the change comes from their own touch sensor.
@MainActor
final class Announcer {
    private var synthesizer: AVSpeechSynthesizer?

    /// Starts the speech engine ahead of time so the first announcement isn't delayed.
    func warmUp() {
        if synthesizer == nil { synthesizer = AVSpeechSynthesizer() }
    }

    func say(_ text: String) {
        warmUp()
        guard let synthesizer else { return }
        synthesizer.stopSpeaking(at: .immediate)
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = AVSpeechSynthesisVoice(language: "en-US")
        synthesizer.speak(utterance)
    }
}
