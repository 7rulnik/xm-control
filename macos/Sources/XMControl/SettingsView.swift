import SwiftUI
import XMProtocol

/// The settings window: startup, headphone sounds, gesture mapping, permissions.
struct SettingsView: View {
    let session: DeviceSession
    @State private var mediaKeysAllowed = MediaKeys.allowed
    @State private var loginError: String?

    var body: some View {
        let s = session.state
        let settings = session.settings
        Form {
            Section("General") {
                Toggle("Open at login", isOn: Binding(
                    get: { settings.launchAtLogin },
                    set: { enabled in
                        do {
                            try settings.setLaunchAtLogin(enabled)
                            loginError = nil
                        } catch {
                            loginError = error.localizedDescription
                        }
                    }
                ))
                if let loginError {
                    Text(loginError).font(.caption).foregroundStyle(.red)
                }
                Toggle(isOn: Binding(get: { settings.announce }, set: { settings.setAnnounce($0) })) {
                    Text("Announce noise control")
                    Text("Says the new mode in the headphones when a gesture changes it.")
                }
            }

            if s.status == .connected && (s.promptVolume != nil || s.voiceGuidance != nil) {
                Section("Headphone sounds") {
                    if let volume = s.promptVolume {
                        StepSlider(
                            "Tap and notification sound volume",
                            value: volume,
                            range: -2...2,
                            format: { $0 > 0 ? "+\($0)" : "\($0)" }
                        ) { session.setPromptVolume($0) }
                        Caption("Also sets the voice guidance volume. −2 is the lowest the headphones accept; taps can't be fully silenced.")
                    }
                    if let guidance = s.voiceGuidance {
                        Toggle(isOn: Binding(get: { guidance }, set: { session.setVoiceGuidance($0) })) {
                            Text("Voice guidance")
                            Text("The headphones' own voice prompts (battery, connection, mode names).")
                        }
                    }
                }
            }

            Section("Custom gestures") {
                GestureSettings(session: session)
            }

            Section("Media keys") {
                LabeledContent("Accessibility permission") {
                    Text(mediaKeysAllowed ? "Allowed" : "Not allowed")
                        .foregroundStyle(mediaKeysAllowed ? Color.secondary : Color.red)
                }
                Caption("Volume and playback gestures press media keys, which macOS allows only for apps with Accessibility permission.")
                if !mediaKeysAllowed {
                    HStack {
                        Button("Allow…") { MediaKeys.requestAccess() }
                        Button("Open Accessibility Settings") { MediaKeys.openAccessibilitySettings() }
                    }
                }
            }
        }
        .formStyle(.grouped)
        .frame(width: 500)
        .frame(minHeight: 480)
        .task {
            // Permission changes happen in System Settings; keep the row current.
            while !Task.isCancelled {
                mediaKeysAllowed = MediaKeys.allowed
                try? await Task.sleep(for: .seconds(2))
            }
        }
    }
}

private struct GestureSettings: View {
    let session: DeviceSession

    var body: some View {
        let s = session.state
        if s.overEar {
            Caption("Swipes and double tap stay with the headphones; touch and hold is yours while the headphones' own assistant is off.")
            ActionPicker(title: "Touch and hold", side: .right, gesture: .hold, settings: session.settings)
            if let assistant = s.assistant, assistant != DeviceSession.assistantOff {
                Caption("The headphones' assistant uses touch and hold right now; turn it off in Sony's app to use this.")
            }
        } else if let touch = s.touch {
            Caption("An earbud set to Custom runs these actions instead of Sony's. Both can be Custom; the app then turns off touch-and-hold assistant.")
            let sides = Side.allCases.filter { (($0 == .left) ? touch.left : touch.right) == .unassigned }
            if sides.isEmpty {
                Caption("Set an earbud to Custom in the menu bar panel to use these.")
            }
            ForEach(sides, id: \.self) { side in
                Text(side == .left ? "Left earbud" : "Right earbud").font(.headline)
                ForEach(XMProtocol.Gesture.allCases, id: \.self) { gesture in
                    ActionPicker(title: name(gesture), side: side, gesture: gesture, settings: session.settings)
                }
            }
        } else {
            Caption("Connect the headphones to see which gestures are free.")
        }
        if let last = s.lastGesture {
            LabeledContent("Last gesture", value: last)
        }
    }

    private func name(_ gesture: XMProtocol.Gesture) -> String {
        switch gesture {
        case .tap: "Tap"
        case .doubleTap: "Double tap"
        case .tripleTap: "Triple tap"
        case .hold: "Touch and hold"
        }
    }
}

private struct ActionPicker: View {
    let title: String
    let side: Side
    let gesture: XMProtocol.Gesture
    let settings: AppSettings

    var body: some View {
        Picker(title, selection: Binding(
            get: { settings.action(side, gesture) },
            set: { settings.setAction(side, gesture, $0) }
        )) {
            ForEach(GestureAction.allCases) { action in
                Text(action.label).tag(action)
            }
        }
    }
}
