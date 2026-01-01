// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

// Connector side of the module platform (docs/MODULES.md §1–4, docs/api-reference.md §5c).
//
// A provider serves the connector tasks of one hub module (`<module>.<action>`). It declares the READ actions it
// serves; the host refuses everything else. There is deliberately no way to declare a write action: write-back to
// Apple Photos is disabled in this release (docs/api-reference.md §7a). When it is approved it will add a separate, gated path that requires
// `WriteBackSetting` and journals every change in `Journal`; until then no task can change the library.

/// Per-module capability reported in the heartbeat (docs/MODULES.md §3).
public struct ModuleState: Codable, Equatable, Sendable {
    public var available: Bool
    public var authorized: Bool
    public var reason: String?
    public var version: String?
    public init(available: Bool, authorized: Bool, reason: String? = nil, version: String? = nil) {
        self.available = available; self.authorized = authorized; self.reason = reason; self.version = version
    }
}

/// One task handed out by the hub's long-poll.
public struct ModuleTask: Sendable, Equatable {
    public let taskId: String
    public let module: String
    public let action: String
    public let payload: [String: JSONValue]
    public let assetIds: [String]

    /// Builds a task from a long-poll entry; nil when it is not a well-formed module task (then it is not ours).
    public init?(job: Job) {
        guard let tid = job.taskId, tid == job.jobId, Self.isValidTaskID(tid), let module = job.module else { return nil }
        let parts = job.kind.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 2, String(parts[0]) == module else { return nil }
        self.taskId = tid
        self.module = module
        self.action = String(parts[1])
        self.payload = job.payload ?? [:]
        self.assetIds = job.assetIds ?? []
    }

    public init(taskId: String, module: String, action: String, payload: [String: JSONValue] = [:], assetIds: [String] = []) {
        self.taskId = taskId; self.module = module; self.action = action; self.payload = payload; self.assetIds = assetIds
    }

    /// Hub task ids are 32 lowercase hex characters (they become URL path segments).
    public static func isValidTaskID(_ s: String) -> Bool {
        s.count == 32 && s.allSatisfy { ("0"..."9").contains($0) || ("a"..."f").contains($0) }
    }
}

/// What a provider produced for a task.
public enum ModuleTaskOutcome {
    /// A file to upload as the task's content (deleted by the host afterwards), plus an optional small result.
    case content(file: URL, mime: String, sha256: String, result: [String: String]?)
    /// Finished without content.
    case done(result: [String: String]?)
}

public enum ModuleTaskError: Error, CustomStringConvertible, Equatable {
    case unknownModule, actionNotAllowed, invalidPayload, unavailable
    public var description: String {
        switch self {
        case .unknownModule: return "unknown_module"
        case .actionNotAllowed: return "action_not_allowed"
        case .invalidPayload: return "invalid_payload"
        case .unavailable: return "module_unavailable"
        }
    }
}

/// A provider's refusal with a short, fixed category (e.g. `not_enabled_on_mac`, `disabled_on_hub`, `sync_failed`),
/// reported to the hub as the task error. Never carries content, paths or identifiers.
public struct ModuleTaskFailure: Error, Equatable, CustomStringConvertible {
    public let reason: String
    public init(reason: String) { self.reason = reason }
    public var description: String { reason }
}

public protocol ModuleProvider: AnyObject, Sendable {
    /// The hub module id, `[a-z]{2,16}`.
    var moduleID: String { get }
    /// Actions this provider serves. They must only READ from Apple frameworks; never create, change or delete.
    var readActions: Set<String> { get }
    /// Whether the module reads Apple Photos. Only those report unavailable while Photos is not authorized; modules
    /// over other stores (Calendar, Reminders, Contacts) carry their own authorization in `state()`.
    var requiresPhotos: Bool { get }
    func state() async -> ModuleState
    func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome
}

extension ModuleProvider {
    public var requiresPhotos: Bool { true }
}

/// Routes module tasks to providers and reports their capability.
public final class ModuleHost: @unchecked Sendable {
    public let providers: [String: ModuleProvider]

    public init(_ providers: [ModuleProvider]) {
        var map: [String: ModuleProvider] = [:]
        for p in providers {
            precondition(p.moduleID.range(of: "^[a-z]{2,16}$", options: .regularExpression) != nil, "bad module id")
            precondition(map[p.moduleID] == nil, "duplicate module id")
            map[p.moduleID] = p
        }
        self.providers = map
    }

    /// The heartbeat `modules` map. When Photos is not authorized every provider that reads Photos reports unavailable;
    /// providers with `requiresPhotos == false` are exempt (their own `state()` decides).
    public func states(photosAuthorized: Bool) async -> [String: ModuleState] {
        var out: [String: ModuleState] = [:]
        for (id, p) in providers {
            var s = await p.state()
            if !photosAuthorized && p.requiresPhotos { s.available = false; s.reason = s.reason ?? "photos_not_authorized" }
            out[id] = s
        }
        return out
    }

    /// The provider and the checked task, or the reason the task must be refused.
    public func route(_ task: ModuleTask) throws -> ModuleProvider {
        guard let p = providers[task.module] else { throw ModuleTaskError.unknownModule }
        guard p.readActions.contains(task.action) else { throw ModuleTaskError.actionNotAllowed }
        return p
    }

    /// Runs one task end to end against the hub: content upload (if any), then completion. Errors are reported to the
    /// hub as short categories only (never paths, identifiers or library details).
    public func run(_ task: ModuleTask, hub: HubClient, log: (String) -> Void) async {
        let base = "api/v1/connector/tasks/\(task.taskId)"
        do {
            let provider = try route(task)
            switch try await provider.handle(task) {
            case let .content(file, mime, sha256, result):
                defer { try? FileManager.default.removeItem(at: file) }
                try await hub.putFile("\(base)/content", file: file, contentType: mime, headers: ["X-Content-SHA256": sha256])
                try await complete(base, result: result, hub: hub)
            case let .done(result):
                try await complete(base, result: result, hub: hub)
            }
        } catch {
            let key = Connector.errorKey(error)
            log("task \(task.module).\(task.action) failed: \(key)")
            _ = try? await hub.json(Ack.self, "\(base)/complete", method: "POST",
                                    body: TaskCompletion(ok: false, result: nil, error: key))
        }
    }

    /// The hub refuses (422) a result that happens to contain an asset-id-shaped token (for example a 26-letter
    /// filename); the result is optional, so complete without it rather than fail the task.
    func complete(_ base: String, result: [String: String]?, hub: HubClient) async throws {
        do {
            _ = try await hub.json(Ack.self, "\(base)/complete", method: "POST",
                                   body: TaskCompletion(ok: true, result: result, error: nil))
        } catch HubError.http(422, _) where result != nil {
            _ = try await hub.json(Ack.self, "\(base)/complete", method: "POST",
                                   body: TaskCompletion(ok: true, result: nil, error: nil))
        }
    }
}
