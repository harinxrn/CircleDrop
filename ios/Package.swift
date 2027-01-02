// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CircleDrop",
    platforms: [
        .iOS(.v17),
        .macOS(.v14),
    ],
    products: [
        .library(
            name: "CircleDrop",
            targets: ["CircleDrop"]
        ),
        .library(
            name: "CircleDropCore",
            targets: ["CircleDropCore"]
        ),
    ],
    targets: [
        .target(
            name: "CircleDropCore",
            path: "Sources/CircleDropCore"
        ),
        .target(
            name: "CircleDrop",
            dependencies: ["CircleDropCore"],
            path: "Sources/CircleDrop"
        ),
        .testTarget(
            name: "CircleDropCoreTests",
            dependencies: ["CircleDropCore"],
            path: "Tests/CircleDropCoreTests"
        ),
    ]
)
