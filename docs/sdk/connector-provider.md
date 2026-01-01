# Connector provider protocol (Swift)

Source of truth: `bridge/Sources/BridgeCore/Modules/ModuleProvider.swift` and
`bridge/Sources/BridgeCore/AppleModules/`. Examples: `LibraryProvider.swift` (Photos extras), `CalendarProvider.swift`,
`RemindersProvider.swift`, `ContactsProvider.swift`.

## `ModuleProvider`

```swift
public protocol ModuleProvider: AnyObject, Sendable {
    var moduleID: String { get }            // [a-z]{2,16}, equal to the hub module id
    var readActions: Set<String> { get }    // only READ actions; nothing else can be routed
    var requiresPhotos: Bool { get }        // default true
    func state() async -> ModuleState       // heartbeat capability
    func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome
}

public struct ModuleState { var available: Bool; var authorized: Bool; var reason: String?; var version: String? }
public struct ModuleTask { let taskId: String; let module: String; let action: String
                           let payload: [String: JSONValue]; let assetIds: [String] }
public enum ModuleTaskOutcome { case content(file: URL, mime: String, sha256: String, result: [String: String]?)
                                case done(result: [String: String]?) }
```

Errors: throw `ModuleTaskFailure(reason:)` with a short fixed category (`not_enabled_on_mac`, `sync_failed`, …), or
`ModuleTaskError` (`unknown_module`, `action_not_allowed`, `invalid_payload`, `module_unavailable`). Never include
paths, identifiers or content in a reason.

## `ModuleHost`

Built in `Connector.swift` with all providers. It:

1. validates task ids (32 lowercase hex) and kinds (`<module>.<action>`) from the long-poll;
2. refuses modules it does not know and actions a provider did not declare;
3. uploads `.content` to `api/v1/connector/tasks/<id>/content` with `X-Content-SHA256`, then completes the task, and
   deletes the temporary file;
4. reports failures as categories only;
5. builds the heartbeat `modules` map with `states(photosAuthorized:)`; providers with `requiresPhotos == true` report
   unavailable while Photos access is missing.

There is deliberately no way to declare a write action. Write-back is disabled (`WriteBack.swift`), and the only
library change the connector makes, the camera-backup import, is journalled before and after.

## Store-style modules: `AppleModuleProvider`

For modules that mirror a store read-only:

```swift
public protocol AppleModuleProvider: Sendable {
    var id: String { get }
    var usageDescriptionKey: String { get }              // Info.plist key macOS requires
    var changeNotification: Notification.Name? { get }   // e.g. EKEventStoreChanged
    func authorization() -> ModuleAuthorization
    func requestAccess() async -> Bool                   // only after the local opt-in
    func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot
}
```

`AppleModuleSync` chunks snapshots to the hub's `/sync` route, debounces change notifications and clears the hub copy
when the user opts out. `AppleModuleAdapter.adapters(for:)` exposes each one to `ModuleHost` with
`requiresPhotos == false`. `capability(optedIn:hasUsageDescription:)` reports `not_enabled_on_mac` or
`usage_description_missing` without touching the store.

## Local opt-in

Personal-data modules must be opted in on the Mac (`AppleModuleSettings`, CLI `cloudbridge-connector module enable
<id>`). The hub can never turn a provider on. Opting out clears the hub copy.

## Identifiers

Apple identifiers never leave the provider. Send opaque ids (for example a keyed hash, as the Apple modules do with
32-hex ids) and content only. Photos asset ids are the 26-character base32 hash used everywhere else.

## Info.plist

Add the usage description for any new privacy-protected store to `bridge/scripts/build-connector-app.sh`, phrased to say
the module must be enabled first and that nothing is changed.
