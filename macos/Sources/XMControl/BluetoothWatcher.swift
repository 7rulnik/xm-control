import AppKit
import CoreBluetooth
import IOBluetooth

enum BluetoothAvailability {
    case unknown, on, off, unauthorized
    /// The Bluetooth access prompt hasn't been answered yet.
    case undetermined

    /// IOBluetooth calls block while the access prompt is open, and fail once it is refused.
    var usable: Bool { self == .on || self == .unknown }
}

/// Tells the session when it is worth trying again: Bluetooth turned on or was allowed, a device
/// connected or disconnected, the Mac woke up.
@MainActor
final class BluetoothWatcher: NSObject, CBCentralManagerDelegate {
    var onChange: () -> Void = {}

    private var central: CBCentralManager?
    private var connectNote: IOBluetoothUserNotification?
    private var disconnectNotes: [String: IOBluetoothUserNotification] = [:]
    private var wakeObserver: NSObjectProtocol?

    var availability: BluetoothAvailability {
        switch CBManager.authorization {
        case .denied, .restricted: return .unauthorized
        case .notDetermined: return .undetermined
        default: break
        }
        switch central?.state {
        case .poweredOn: return .on
        case .poweredOff: return .off
        case .unauthorized: return .unauthorized
        default: return .unknown
        }
    }

    func start() {
        // Also asks for Bluetooth access the first time (NSBluetoothAlwaysUsageDescription).
        central = CBCentralManager(delegate: self, queue: nil, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        registerIfAllowed()
        wakeObserver = NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.didWakeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.onChange() }
        }
    }

    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            registerIfAllowed()
            onChange()
        }
    }

    /// Connect notifications are IOBluetooth too: only once access is granted.
    private func registerIfAllowed() {
        guard connectNote == nil, availability.usable else { return }
        connectNote = IOBluetoothDevice.register(forConnectNotifications: self, selector: #selector(deviceConnected(_:device:)))
    }

    @objc private func deviceConnected(_ note: IOBluetoothUserNotification, device: IOBluetoothDevice) {
        let address = DeviceFinder.address(device)
        if disconnectNotes[address] == nil {
            disconnectNotes[address] = device.register(
                forDisconnectNotification: self, selector: #selector(deviceDisconnected(_:device:))
            )
        }
        onChange()
    }

    @objc private func deviceDisconnected(_ note: IOBluetoothUserNotification, device: IOBluetoothDevice) {
        note.unregister()
        disconnectNotes[DeviceFinder.address(device)] = nil
        onChange()
    }
}
