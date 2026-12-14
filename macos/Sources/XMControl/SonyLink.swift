import Foundation
import IOBluetooth
import XMProtocol

enum LinkError: LocalizedError {
    case notConnected
    case noService
    case sdp(IOReturn)
    case open(IOReturn)
    case write(IOReturn)
    case noAck(String)
    case closed
    case noInitReply

    var errorDescription: String? {
        switch self {
        case .notConnected: "The headphones aren't connected to this Mac"
        case .noService: "The headphones don't offer Sony's control service"
        case .sdp(let r): "Service lookup failed (\(ioStatus(r)))"
        case .open(let r): "Couldn't open the control channel (\(ioStatus(r)))"
        case .write(let r): "Couldn't write to the headphones (\(ioStatus(r)))"
        case .noAck(let label): "The headphones did not acknowledge \(label)"
        case .closed: "Connection closed"
        case .noInitReply: "The headphones didn't answer the handshake"
        }
    }
}

func ioStatus(_ r: IOReturn) -> String { String(format: "0x%08x", UInt32(bitPattern: r)) }

enum CloseReason: Sendable {
    case byUs
    case lost(String)
}

enum SonyUUID {
    static var v2: IOBluetoothSDPUUID { sdpUUID(SonyService.uuidV2) }
    static var v1: IOBluetoothSDPUUID { sdpUUID(SonyService.uuidV1) }

    private static func sdpUUID(_ uuid: UUID) -> IOBluetoothSDPUUID {
        var raw = uuid.uuid
        return withUnsafeBytes(of: &raw) { IOBluetoothSDPUUID(bytes: $0.baseAddress, length: 16) }
    }
}

/// One RFCOMM session with the headphones' control service.
///
/// Every incoming command is ACKed straight away, including unsolicited ones (the earbuds send a
/// "connected devices" list right after connecting and will not send anything else until it is
/// ACKed). Outgoing requests are sent one at a time, each waiting for its ACK.
@MainActor
final class SonyLink: NSObject, IOBluetoothRFCOMMChannelDelegate {
    private static let ackTimeout: Duration = .milliseconds(1500)
    private static let sendAttempts = 3

    let device: IOBluetoothDevice
    /// True when the device only offers the old protocol (WH-1000XM3 and earlier).
    private(set) var oldProtocol = false
    /// Set when the link ends: closed by us, or lost.
    let closed = Expectation<CloseReason>()

    private var channel: IOBluetoothRFCOMMChannel?
    private var reader = FrameReader()
    private var seq: UInt8 = 0
    private var pendingAck: Expectation<UInt8>?
    private let sendLock = AsyncMutex()
    private var listeners: [Int: (Event) -> Void] = [:]
    private var nextListener = 0
    private var opening: Expectation<IOReturn>?
    private var sdpDone: Expectation<IOReturn>?

    init(device: IOBluetoothDevice) {
        self.device = device
    }

    /// The control service record, from the cached SDP records.
    static func serviceRecord(_ device: IOBluetoothDevice) -> (record: IOBluetoothSDPServiceRecord, old: Bool)? {
        if let r = device.getServiceRecord(for: SonyUUID.v2) { return (r, false) }
        if let r = device.getServiceRecord(for: SonyUUID.v1) { return (r, true) }
        return nil
    }

    func open() async throws {
        // Opening RFCOMM to a device that isn't connected would page it and pull it away from
        // the phone; only talk to headphones that are already connected to this Mac.
        guard device.isConnected() else { throw LinkError.notConnected }
        var found = Self.serviceRecord(device)
        if found == nil {
            let done = Expectation<IOReturn>()
            sdpDone = done
            let r = device.performSDPQuery(self, uuids: [SonyUUID.v2, SonyUUID.v1])
            guard r == kIOReturnSuccess else { throw LinkError.sdp(r) }
            _ = await done.wait(timeout: .seconds(10))
            found = Self.serviceRecord(device)
        }
        guard let found else { throw LinkError.noService }
        oldProtocol = found.old

        var channelID: BluetoothRFCOMMChannelID = 0
        let idStatus = found.record.getRFCOMMChannelID(&channelID)
        guard idStatus == kIOReturnSuccess else { throw LinkError.sdp(idStatus) }

        let opened = Expectation<IOReturn>()
        opening = opened
        var ch: IOBluetoothRFCOMMChannel?
        let r = device.openRFCOMMChannelAsync(&ch, withChannelID: channelID, delegate: self)
        guard r == kIOReturnSuccess, let ch else { throw LinkError.open(r) }
        channel = ch
        Log.info("rfcomm channel \(channelID) opening (\(oldProtocol ? "v1" : "v2"))")
        let status = await opened.wait(timeout: .seconds(10))
        guard let status, status == kIOReturnSuccess else {
            close()
            throw LinkError.open(status ?? kIOReturnTimeout)
        }
        try await handshake()
    }

    private func handshake() async throws {
        let reply = expect { if case .initReply = $0 { true } else { nil } }
        try await send(Requests.initialize())
        guard await reply.wait(timeout: .seconds(3)) != nil else { throw LinkError.noInitReply }
    }

    func send(_ request: Request) async throws {
        await sendLock.lock()
        defer { sendLock.unlock() }
        for attempt in 0..<Self.sendAttempts {
            guard channel != nil else { throw LinkError.closed }
            let ack = Expectation<UInt8>()
            pendingAck = ack
            Log.debug("-> \(request) seq=\(seq)\(attempt > 0 ? " (retry \(attempt))" : "")")
            try write(Frame.encode(Message(type: request.type, seq: seq, payload: request.payload)))
            if let next = await ack.wait(timeout: Self.ackTimeout) {
                seq = next
                return
            }
        }
        throw LinkError.noAck(request.label)
    }

    /// Closes the control channel only; the audio connection stays.
    func close() {
        let ch = channel
        channel = nil
        if let ch {
            ch.setDelegate(nil)
            ch.close()
        }
        pendingAck?.cancel()
        opening?.cancel()
        closed.fulfill(.byUs)
    }

    // MARK: Events

    @discardableResult
    func addListener(_ listener: @escaping (Event) -> Void) -> Int {
        nextListener += 1
        listeners[nextListener] = listener
        return nextListener
    }

    func removeListener(_ id: Int) {
        listeners[id] = nil
    }

    /// Starts listening before a request is sent, so its answer can't be missed.
    func expect<T: Sendable>(_ match: @escaping (Event) -> T?) -> Expectation<T> {
        let e = Expectation<T>()
        let id = addListener { [weak e] event in
            if let value = match(event) { e?.fulfill(value) }
        }
        e.onDone = { [weak self] in self?.removeListener(id) }
        return e
    }

    // MARK: IOBluetooth callbacks (main thread)

    nonisolated func rfcommChannelOpenComplete(_ rfcommChannel: IOBluetoothRFCOMMChannel!, status error: IOReturn) {
        MainActor.assumeIsolated {
            opening?.fulfill(error)
        }
    }

    nonisolated func rfcommChannelData(_ rfcommChannel: IOBluetoothRFCOMMChannel!, data dataPointer: UnsafeMutableRawPointer!, length dataLength: Int) {
        let data = [UInt8](UnsafeRawBufferPointer(start: dataPointer, count: dataLength))
        MainActor.assumeIsolated {
            for frame in reader.feed(data) { handleFrame(frame) }
        }
    }

    nonisolated func rfcommChannelClosed(_ rfcommChannel: IOBluetoothRFCOMMChannel!) {
        MainActor.assumeIsolated {
            guard channel != nil else { return }
            channel = nil
            pendingAck?.cancel()
            opening?.fulfill(kIOReturnNotOpen)
            closed.fulfill(.lost("Connection closed by the headphones"))
        }
    }

    @objc nonisolated func sdpQueryComplete(_ device: IOBluetoothDevice!, status: IOReturn) {
        MainActor.assumeIsolated {
            sdpDone?.fulfill(status)
        }
    }

    private func handleFrame(_ frame: [UInt8]) {
        guard let message = Frame.decode(frame) else {
            Log.info("<- malformed frame \(frame.hex)")
            return
        }
        switch message.type {
        case .ack:
            pendingAck?.fulfill(message.seq)
        case .command1, .command2:
            try? write(Frame.encode(Message(type: .ack, seq: 1 &- message.seq, payload: [])))
            let event = Parser.parse(message)
            Log.debug("<- \(message) => \(event)")
            for listener in Array(listeners.values) { listener(event) }
        }
    }

    private func write(_ bytes: [UInt8]) throws {
        guard let channel else { throw LinkError.closed }
        let mtu = max(Int(channel.getMTU()), 32)
        var offset = 0
        while offset < bytes.count {
            let n = min(mtu, bytes.count - offset)
            var chunk = Array(bytes[offset..<(offset + n)])
            let r = chunk.withUnsafeMutableBytes { channel.writeSync($0.baseAddress, length: UInt16(n)) }
            guard r == kIOReturnSuccess else { throw LinkError.write(r) }
            offset += n
        }
    }
}
