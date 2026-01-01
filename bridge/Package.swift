// swift-tools-version:5.9
// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import PackageDescription

let package = Package(
    name: "CloudBridgeBridge",
    platforms: [.macOS(.v14)],
    products: [
        .library(name: "BridgeCore", targets: ["BridgeCore"]),
        .executable(name: "cloudbridge-probe", targets: ["CloudBridgeProbe"]),
        .executable(name: "cloudbridge-connector", targets: ["CloudBridgeConnector"]),
    ],
    targets: [
        .target(name: "BridgeCore", path: "Sources/BridgeCore"),
        .executableTarget(name: "CloudBridgeProbe", dependencies: ["BridgeCore"], path: "Sources/CloudBridgeProbe"),
        .executableTarget(name: "CloudBridgeConnector", dependencies: ["BridgeCore"], path: "Sources/CloudBridgeConnector"),
        .testTarget(name: "BridgeCoreTests", dependencies: ["BridgeCore"], path: "Tests/BridgeCoreTests"),
    ]
)
