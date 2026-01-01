// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// Exposes one read-only Apple module (calendar, reminders, contacts) to the platform `ModuleHost`
/// (docs/modules/APPLE_MODULES.md §9, docs/MODULES.md). `AppleModuleSync` keeps owning the timer, change notifications,
/// chunked upload and clear-on-opt-out; the adapter only reports its heartbeat state and serves `<id>.refresh`.
///
/// Apple modules do not read Apple Photos, so they are exempt from the Photos-authorization gate
/// (`requiresPhotos == false`): their availability is the local opt-in plus their own macOS permission.
public final class AppleModuleAdapter: ModuleProvider, @unchecked Sendable {
    public let moduleID: String
    public let readActions: Set<String> = ["refresh"]
    public var requiresPhotos: Bool { false }
    let sync: AppleModuleSync

    public init(moduleID: String, sync: AppleModuleSync) {
        self.moduleID = moduleID
        self.sync = sync
    }

    /// One adapter per module the sync engine runs, in its order.
    public static func adapters(for sync: AppleModuleSync) -> [AppleModuleAdapter] {
        sync.order.map { AppleModuleAdapter(moduleID: $0, sync: sync) }
    }

    public func state() async -> ModuleState {
        let s = await sync.heartbeatStates()[moduleID]
            ?? AppleModuleState(available: false, authorized: false, reason: "not_enabled_on_mac")
        return ModuleState(available: s.available, authorized: s.authorized, reason: s.reason, version: s.version)
    }

    /// `<id>.refresh`: sync now. The task result carries a count only; a refusal is reported as a short category.
    public func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome {
        switch await sync.tick(module: moduleID, force: true) {
        case .synced(let n): return .done(result: ["items": String(n)])
        case .skipped(let reason), .failed(let reason): throw ModuleTaskFailure(reason: reason)
        }
    }
}
