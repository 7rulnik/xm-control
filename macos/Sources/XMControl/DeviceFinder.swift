import Foundation
import IOBluetooth

/// Over-ear headphones: one battery, a touch panel instead of per-earbud sensors.
func isOverEar(_ name: String?) -> Bool {
    guard let name else { return false }
    return name.hasPrefix("WH-") || name.hasPrefix("ULT WEAR")
}

/// Picks the Sony headphones to talk to: a paired device that exposes the Sony control service
/// (or has a Sony name), preferring one that is connected to this Mac right now.
@MainActor
enum DeviceFinder {
    private static let sonyPrefixes = ["WF-", "WH-", "LinkBuds", "ULT WEAR", "INZONE"]

    /// Paired Sony devices, by name.
    static func candidates() -> [IOBluetoothDevice] {
        let paired = (IOBluetoothDevice.pairedDevices() ?? []).compactMap { $0 as? IOBluetoothDevice }
        return paired.filter(isSony).sorted { displayName($0) < displayName($1) }
    }

    /// The preferred device if it is still paired, else one connected right now, else any.
    static func find(preferred: String?) -> IOBluetoothDevice? {
        let all = candidates()
        if let preferred, let match = all.first(where: { address($0) == preferred }) { return match }
        return all.first { $0.isConnected() } ?? all.first
    }

    static func address(_ device: IOBluetoothDevice) -> String {
        normalize(device.addressString ?? "")
    }

    static func normalize(_ address: String) -> String {
        address.lowercased().replacingOccurrences(of: ":", with: "-")
    }

    static func displayName(_ device: IOBluetoothDevice) -> String {
        device.name ?? device.addressString ?? "Sony headphones"
    }

    private static func isSony(_ device: IOBluetoothDevice) -> Bool {
        if SonyLink.serviceRecord(device) != nil { return true }
        let name = device.name ?? ""
        return sonyPrefixes.contains { name.hasPrefix($0) }
    }
}
