import AppKit
import SwiftUI

struct SectionTitle: View {
    let text: String

    init(_ text: String) { self.text = text }

    var body: some View {
        Text(text).font(.headline)
    }
}

struct Caption: View {
    let text: String

    init(_ text: String) { self.text = text }

    var body: some View {
        Text(text)
            .font(.caption)
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// Title (and an optional line under it) on the left, a switch on the right.
struct SwitchRow: View {
    let title: String
    let subtitle: String?
    @Binding var isOn: Bool
    let disabled: Bool

    init(_ title: String, subtitle: String? = nil, isOn: Binding<Bool>, disabled: Bool = false) {
        self.title = title
        self.subtitle = subtitle
        _isOn = isOn
        self.disabled = disabled
    }

    var body: some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 1) {
                Text(title)
                if let subtitle { Caption(subtitle) }
            }
            Spacer()
            Toggle(title, isOn: $isOn)
                .toggleStyle(.switch)
                .labelsHidden()
                .controlSize(.small)
                .disabled(disabled)
        }
    }
}

/// A whole-number slider that reports only when released, so the device gets one write per move.
struct StepSlider: View {
    let title: String
    let value: Int
    let range: ClosedRange<Int>
    let format: (Int) -> String
    let onCommit: (Int) -> Void
    @State private var draft: Double?

    init(
        _ title: String,
        value: Int,
        range: ClosedRange<Int>,
        format: @escaping (Int) -> String = { "\($0)" },
        onCommit: @escaping (Int) -> Void
    ) {
        self.title = title
        self.value = value
        self.range = range
        self.format = format
        self.onCommit = onCommit
    }

    var body: some View {
        let current = draft.map { Int($0.rounded()) } ?? value
        VStack(alignment: .leading, spacing: 2) {
            HStack {
                Text(title)
                Spacer()
                Text(format(current)).monospacedDigit().foregroundStyle(.secondary)
            }
            Slider(
                value: Binding(get: { draft ?? Double(value) }, set: { draft = $0 }),
                in: Double(range.lowerBound)...Double(range.upperBound),
                step: 1
            ) { editing in
                guard !editing, let d = draft else { return }
                draft = nil
                let v = Int(d.rounded())
                if v != value { onCommit(v) }
            }
            .controlSize(.small)
        }
    }
}

/// A menu bar panel grows with its content but never shrinks back: SwiftUI keeps the taller window
/// and centers the content in it, leaving a gap under the menu bar (e.g. after collapsing the EQ
/// bands, or leaving Ambient). This keeps the window fitted to the content, top edge in place.
struct FitWindowToContent: ViewModifier {
    @State private var window: NSWindow?
    @State private var size: CGSize = .zero

    func body(content: Content) -> some View {
        content
            .background(WindowReader { newWindow in
                window = newWindow
                Self.fit(newWindow, to: size)
            })
            .onGeometryChange(for: CGSize.self) { $0.size } action: { newSize in
                size = newSize
                Self.fit(window, to: newSize)
            }
    }

    private static func fit(_ window: NSWindow?, to size: CGSize) {
        guard let window, size.height > 0 else { return }
        let current = window.contentRect(forFrameRect: window.frame)
        guard abs(current.height - size.height) > 0.5 else { return }
        let fitted = NSRect(x: current.minX, y: current.maxY - size.height, width: current.width, height: size.height)
        window.setFrame(window.frameRect(forContentRect: fitted), display: true)
    }
}

/// Reports the window a SwiftUI view ends up in.
private struct WindowReader: NSViewRepresentable {
    let onWindow: (NSWindow?) -> Void

    func makeNSView(context: Context) -> ReportingView {
        let view = ReportingView()
        view.onWindow = onWindow
        return view
    }

    func updateNSView(_ view: ReportingView, context: Context) {
        view.onWindow = onWindow
    }

    final class ReportingView: NSView {
        var onWindow: ((NSWindow?) -> Void)?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            // Not in the middle of a SwiftUI update.
            DispatchQueue.main.async { [weak self] in self?.onWindow?(self?.window) }
        }
    }
}
