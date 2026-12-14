import Foundation

// Small main-actor primitives standing in for the coroutine tools the Android app uses.
// Everything here runs on the main thread, where IOBluetooth delivers its callbacks.

/// A one-shot value someone can wait for, with an optional timeout. nil = timed out or cancelled.
@MainActor
final class Expectation<T: Sendable> {
    private var result: T??
    private var waiters: [CheckedContinuation<T?, Never>] = []
    /// Called once, when the value is set (or the wait gave up).
    var onDone: (() -> Void)?

    var isDone: Bool { result != nil }

    func fulfill(_ value: T?) {
        guard result == nil else { return }
        result = .some(value)
        let pending = waiters
        waiters = []
        for c in pending { c.resume(returning: value) }
        onDone?()
        onDone = nil
    }

    func cancel() { fulfill(nil) }

    func wait(timeout: Duration? = nil) async -> T? {
        if let result { return result }
        let timer = timeout.map { t in
            Task { [weak self] in
                try? await Task.sleep(for: t)
                if !Task.isCancelled { self?.fulfill(nil) }
            }
        }
        defer { timer?.cancel() }
        return await withTaskCancellationHandler {
            await withCheckedContinuation { c in
                if let result { c.resume(returning: result) } else { waiters.append(c) }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.fulfill(nil) }
        }
    }
}

/// Serializes async sections (one request in flight at a time).
@MainActor
final class AsyncMutex {
    private var locked = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func lock() async {
        if !locked {
            locked = true
            return
        }
        await withCheckedContinuation { waiters.append($0) }
    }

    func unlock() {
        if waiters.isEmpty { locked = false } else { waiters.removeFirst().resume() }
    }
}

/// A conflated wake-up: pokes while nobody waits are remembered (once) until [reset].
@MainActor
final class WakeSignal {
    private var pending = false
    private var waiter: CheckedContinuation<Void, Never>?
    private var generation = 0

    func poke() {
        if let w = waiter {
            waiter = nil
            w.resume()
        } else {
            pending = true
        }
    }

    /// Drops a stale poke.
    func reset() { pending = false }

    func wait(timeout: Duration) async {
        if pending {
            pending = false
            return
        }
        generation += 1
        let gen = generation
        let timer = Task { [weak self] in
            try? await Task.sleep(for: timeout)
            self?.resume(gen)
        }
        defer { timer.cancel() }
        await withTaskCancellationHandler {
            await withCheckedContinuation { waiter = $0 }
        } onCancel: {
            Task { @MainActor [weak self] in self?.resume(gen) }
        }
    }

    private func resume(_ gen: Int) {
        guard gen == generation, let w = waiter else { return }
        waiter = nil
        w.resume()
    }
}
