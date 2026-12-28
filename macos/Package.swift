// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "Nearlane",
    platforms: [.macOS(.v14)],
    products: [
        .executable(name: "Nearlane", targets: ["Nearlane"]),
        .executable(name: "NearlaneCameraExtension", targets: ["NearlaneCameraExtension"]),
    ],
    targets: [
        // Protocol, crypto, trust and networking. No UI.
        .target(name: "NearlaneCore"),
        // The phone's camera as a webcam for other apps: the virtual camera, and what the app needs to feed it.
        .target(name: "NearlaneCamera"),
        // The system extension macOS runs for that camera.
        .executableTarget(name: "NearlaneCameraExtension", dependencies: ["NearlaneCamera"]),
        // The menu bar app.
        .executableTarget(name: "Nearlane", dependencies: ["NearlaneCore", "NearlaneCamera"]),
        // Headless host driven over stdin/stdout by the Mac <-> Android interop test. Never shipped.
        .executableTarget(name: "NearlaneTestHost", dependencies: ["NearlaneCore"]),
        .testTarget(name: "NearlaneCoreTests", dependencies: ["NearlaneCore", "NearlaneCamera"]),
    ]
)
