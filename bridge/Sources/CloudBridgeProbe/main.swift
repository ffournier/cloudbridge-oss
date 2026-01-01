// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import BridgeCore

// Library probe. Usage (from the .app bundle so macOS attributes the Photos permission to CloudBridge):
//   CloudBridgeProbe.app/Contents/MacOS/cloudbridge-probe [--no-cloud] [--import]
// Writes a JSON report to ~/Library/Application Support/CloudBridge/phase0-report.json and stdout.
// No filenames, existing asset identifiers, locations or image bytes are ever recorded.


struct Report: Encodable {
    let generatedAt: String
    let counts: PhotoLibraryProbe.LibraryCounts
    let pagination: PhotoLibraryProbe.PaginationTiming
    let retrieval: PhotoLibraryProbe.RetrievalSample
    let syntheticImport: PhotoLibraryProbe.ImportResult?
}

func run() async -> Int32 {
    let args = Set(CommandLine.arguments.dropFirst())
    let probe = PhotoLibraryProbe()
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
    do {
        try await probe.authorize()
        if args.contains("--albums") {
            let data = try encoder.encode(AlbumDiagnostics.run())
            try ConnectorStore.writePrivate(data, to: ConnectorStore.directory.appendingPathComponent("album-diagnostics.json"))
            print(String(decoding: data, as: UTF8.self))
            return 0
        }
        let counts = probe.counts()
        let pagination = probe.paginate()
        let retrieval = await probe.retrievalSample(limit: 20, fetchCloud: !args.contains("--no-cloud"))
        let imported = args.contains("--import") ? try await probe.importSyntheticPhoto() : nil
        let report = Report(generatedAt: ISO8601DateFormatter().string(from: Date()), counts: counts,
                            pagination: pagination, retrieval: retrieval, syntheticImport: imported)
        let data = try encoder.encode(report)
        let fm = FileManager.default
        let dir = fm.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/CloudBridge")
        try fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path)
        let target = dir.appendingPathComponent("phase0-report.json")
        if let type = try? fm.attributesOfItem(atPath: target.path)[.type] as? FileAttributeType, type == .typeSymbolicLink {
            throw CocoaError(.fileWriteNoPermission, userInfo: [NSLocalizedDescriptionKey: "report path is a symlink; refusing to write"])
        }
        try data.write(to: target, options: .atomic)
        try fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: target.path)
        print(String(decoding: data, as: UTF8.self))
        return 0
    } catch {
        FileHandle.standardError.write("cloudbridge-probe: \(error)\n".data(using: .utf8)!)
        return 1
    }
}

let code = await run()
exit(code)
