// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "PlayerCore",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [.library(name: "PlayerCore", targets: ["PlayerCore"])],
    targets: [
        .target(name: "PlayerCore", linkerSettings: [.linkedLibrary("z")]),
        .testTarget(name: "PlayerCoreTests", dependencies: ["PlayerCore"])
    ]
)
