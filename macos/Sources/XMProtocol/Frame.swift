import Foundation

/// Sony headphones serial protocol framing (RFCOMM).
///
/// Frame: `0x3E | escaped(type, seq, len[4, big-endian], payload, checksum) | 0x3C`,
/// checksum = sum of type..payload bytes, mod 256.
/// Bytes 0x3C/0x3D/0x3E inside a frame are sent as 0x3D followed by (byte & 0xEF).
///
/// Both sides are stop-and-wait: every COMMAND_1/COMMAND_2 frame must be answered with an
/// ACK carrying seq = 1 - receivedSeq, and the sender does not send its next frame until then.
public enum MessageType: UInt8, Sendable, CustomStringConvertible {
    case ack = 0x01
    case command1 = 0x0c
    case command2 = 0x0e

    public var description: String {
        switch self {
        case .ack: "ACK"
        case .command1: "COMMAND_1"
        case .command2: "COMMAND_2"
        }
    }
}

public struct Message: Equatable, Sendable, CustomStringConvertible {
    public let type: MessageType
    public let seq: UInt8
    public let payload: [UInt8]

    public init(type: MessageType, seq: UInt8, payload: [UInt8]) {
        self.type = type
        self.seq = seq
        self.payload = payload
    }

    public var description: String { "\(type) seq=\(seq) \(payload.hex)" }
}

public enum Frame {
    public static let header: UInt8 = 0x3e
    public static let trailer: UInt8 = 0x3c
    public static let escape: UInt8 = 0x3d
    private static let escapeMask: UInt8 = 0xef

    public static func encode(_ message: Message) -> [UInt8] {
        let len = UInt32(message.payload.count)
        var body: [UInt8] = [
            message.type.rawValue,
            message.seq,
            UInt8(truncatingIfNeeded: len >> 24),
            UInt8(truncatingIfNeeded: len >> 16),
            UInt8(truncatingIfNeeded: len >> 8),
            UInt8(truncatingIfNeeded: len),
        ]
        body += message.payload
        body.append(checksum(body[...]))

        var out: [UInt8] = [header]
        out.reserveCapacity(body.count + 4)
        for b in body {
            if b == header || b == trailer || b == escape {
                out.append(escape)
                out.append(b & escapeMask)
            } else {
                out.append(b)
            }
        }
        out.append(trailer)
        return out
    }

    /// Decodes one complete frame (header and trailer included). Returns nil if it is malformed.
    public static func decode(_ frame: [UInt8]) -> Message? {
        guard frame.count >= 2, frame.first == header, frame.last == trailer else { return nil }
        guard let inner = unescape(frame[1..<(frame.count - 1)]) else { return nil }
        // type, seq, len[4], payload, checksum
        guard inner.count >= 7 else { return nil }
        guard checksum(inner[0..<(inner.count - 1)]) == inner.last else { return nil }
        let len = Int(inner[2]) << 24 | Int(inner[3]) << 16 | Int(inner[4]) << 8 | Int(inner[5])
        guard len == inner.count - 7, let type = MessageType(rawValue: inner[0]) else { return nil }
        return Message(type: type, seq: inner[1], payload: Array(inner[6..<(6 + len)]))
    }

    private static func checksum(_ bytes: ArraySlice<UInt8>) -> UInt8 {
        bytes.reduce(0, &+)
    }

    private static func unescape(_ bytes: ArraySlice<UInt8>) -> [UInt8]? {
        var out: [UInt8] = []
        out.reserveCapacity(bytes.count)
        var i = bytes.startIndex
        while i < bytes.endIndex {
            let v = bytes[i]
            if v == escape {
                i += 1
                if i >= bytes.endIndex { return nil }
                out.append(bytes[i] | ~escapeMask)
            } else {
                out.append(v)
            }
            i += 1
        }
        return out
    }
}

/// Splits a byte stream into frames. Header/trailer never appear escaped inside a frame.
public struct FrameReader: Sendable {
    private var buffer: [UInt8] = []
    private var inFrame = false

    public init() {}

    public mutating func feed(_ bytes: some Sequence<UInt8>) -> [[UInt8]] {
        var frames: [[UInt8]] = []
        for v in bytes {
            if v == Frame.header {
                buffer = [v]
                inFrame = true
            } else if inFrame {
                buffer.append(v)
                if v == Frame.trailer {
                    frames.append(buffer)
                    buffer = []
                    inFrame = false
                }
            }
        }
        return frames
    }
}

extension Sequence<UInt8> {
    public var hex: String { map { String(format: "%02x", $0) }.joined() }
}

/// Parses "f6 04", "f604" or "F6:04" into bytes; nil if it isn't whole hex bytes.
public func bytes(hex: String) -> [UInt8]? {
    let clean = hex.lowercased().filter { !" :-_".contains($0) }
    guard !clean.isEmpty, clean.count % 2 == 0, clean.allSatisfy(\.isHexDigit) else { return nil }
    var out: [UInt8] = []
    var i = clean.startIndex
    while i < clean.endIndex {
        let j = clean.index(i, offsetBy: 2)
        guard let b = UInt8(clean[i..<j], radix: 16) else { return nil }
        out.append(b)
        i = j
    }
    return out
}
