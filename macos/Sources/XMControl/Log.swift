import Foundation
import os

/// Logs to the unified log (`log stream --predicate 'subsystem == "app.xmcontrol"' --level debug`),
/// and to stdout in `--dump` mode.
@MainActor
enum Log {
    private static let logger = Logger(subsystem: "app.xmcontrol", category: "XmControl")
    static var echo = false

    static func debug(_ message: String) {
        logger.debug("\(message, privacy: .public)")
        if echo { print(message) }
    }

    static func info(_ message: String) {
        logger.info("\(message, privacy: .public)")
        if echo { print(message) }
    }
}
