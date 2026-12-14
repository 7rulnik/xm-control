// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "XMControl",
    platforms: [.macOS(.v15)],
    targets: [
        // Sony's control protocol: framing, requests, parsing. Foundation only.
        .target(name: "XMProtocol"),
        // The menu bar app: IOBluetooth RFCOMM link, session, SwiftUI.
        .executableTarget(
            name: "XMControl",
            dependencies: ["XMProtocol"],
            linkerSettings: [.linkedFramework("IOBluetooth")]
        ),
        .testTarget(name: "XMProtocolTests", dependencies: ["XMProtocol"]),
    ]
)
