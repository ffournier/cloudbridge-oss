// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos
import BridgeCore

// CloudBridge Connector (runs inside "CloudBridge Connector.app" so macOS attributes the Photos permission to it).
//   cloudbridge-connector pair '<cloudbridge://pair?...>' [--name "Mac"]   pair with the hub (token -> Keychain)
//   cloudbridge-connector run                                              connect and serve (default)
//   cloudbridge-connector status                                           show pairing state (no secrets)
//   cloudbridge-connector unpair                                           forget the token and hub CA
//   cloudbridge-connector write-back enable|disable|status                 local write-back switch (off by default)
//   cloudbridge-connector private-gallery scope off|synthetic|all|status    local Private gallery scope (off by default)
//   cloudbridge-connector journal verify                                  check the Photos change journal's chain
//   cloudbridge-connector module list|enable <id>|disable <id>|calendar …  local switches for Calendar/Reminders/Contacts
//   any command accepts --instance <name>: a separate connector (own pairing, state dir and Keychain item), e.g. beta
// Logs go to stderr and never contain filenames, identifiers of photos, locations or tokens.

func log(_ s: String) {
    FileHandle.standardError.write("\(ISO8601DateFormatter().string(from: Date())) \(s)\n".data(using: .utf8)!)
}

func main() async -> Int32 {
    var args = Array(CommandLine.arguments.dropFirst())
    // Instance first (before any state is read): `--instance <name>`, CB_CONNECTOR_INSTANCE, or the app bundle's own
    // CBConnectorInstance (the beta app). The default instance keeps the production locations unchanged.
    do {
        let flag = try ConnectorInstance.extractFlag(&args)
        let instance = try ConnectorInstance.resolve(
            flag: flag,
            environment: ProcessInfo.processInfo.environment[ConnectorInstance.environmentKey].flatMap { $0.isEmpty ? nil : $0 },
            bundle: Bundle.main.object(forInfoDictionaryKey: ConnectorInstance.infoPlistKey) as? String)
        try ConnectorInstance.select(instance)
    } catch {
        log("error: \(Connector.errorKey(error)) (instance names: [a-z][a-z0-9-]{0,15}; an app bundle runs only its own instance)")
        return 2
    }
    // When launched by LaunchServices without arguments, run.
    let command = args.isEmpty ? "run" : args.removeFirst()
    do {
        switch command {
        case "pair":
            guard let uri = args.first else { log("usage: pair '<cloudbridge://pair?...>' [--name NAME]"); return 2 }
            var name = Host.current().localizedName ?? "Mac"
            if let i = args.firstIndex(of: "--name"), i + 1 < args.count { name = args[i + 1] }
            PrivateScopeSetting.remove()     // a new pairing starts with the Private gallery scope off
            WriteBackSetting.remove()        // ... and with write-back disabled
            let cfg = try await Connector.pair(uri: uri, name: name)
            log("paired with \(cfg.hubURL.absoluteString) as client \(cfg.clientID)")
            return 0
        case "status":
            let which = ConnectorInstance.name.map { "instance \($0)" } ?? "default instance"
            if let (cfg, _, _) = try ConnectorStore.load() {
                log("\(which): paired: hub \(cfg.hubURL.absoluteString), client \(cfg.clientID), CA sha256 \(cfg.caSHA256.prefix(16))…")
            } else { log("\(which): not paired") }
            return 0
        case "thumbdebug":
            _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            let o = LibraryIndexer.visibleOnly()   // diagnostics never touch hidden assets
            o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
            o.fetchLimit = 3
            let media = try MediaWorker()
            let assets = PHAsset.fetchAssets(with: o)
            for i in 0..<assets.count {
                log("thumbdebug[\(i)] \(await media.diagnoseImage(local: assets.object(at: i).localIdentifier, size: 256))")
            }
            return 0
        case "privacy-test":
            // Synthetic-only privacy regression tooling (never touches real assets). Output: opaque ids and counts.
            _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            let sub = args.first ?? "list"
            let idx = args.count > 1 ? Int(args[1]) : nil
            switch sub {
            case "create": let ids = try await PrivacyTestKit.create(count: idx ?? 2); log("created synthetic: \(ids.joined(separator: ","))")
            case "hide": let ids = try await PrivacyTestKit.setHidden(true, index: idx); log("hidden synthetic: \(ids.joined(separator: ","))")
            case "unhide": let ids = try await PrivacyTestKit.setHidden(false, index: idx); log("unhidden synthetic: \(ids.joined(separator: ","))")
            case "list": for (i, t) in PrivacyTestKit.list().enumerated() { log("test[\(i)] \(t.id) hidden=\(t.hidden)") }
            case "fingerprint":
                guard args.count > 1 else { log("usage: privacy-test fingerprint <name>"); return 2 }
                let f = try PrivacyTestKit.fingerprint(name: args[1])
                log("fingerprint: assets=\(f.assets) digest=\(f.digest.prefix(16))…")
            case "compare":
                guard args.count > 2 else { log("usage: privacy-test compare <before-name> <after-name>"); return 2 }
                let d = try PrivacyTestKit.compare(args[1], args[2])
                log("compare: before=\(d.before) after=\(d.after) removed=\(d.removed) added=\(d.added) " +
                    "metadata_changed=\(d.metadataChanged) flags_changed=\(d.flagsChanged) transitions=\(d.transitions) " +
                    "result=\(d.failed ? "FAIL" : "PASS")")
                return d.failed ? 1 : 0
            case "private-create":
                // Synthetic hidden assets for the Private gallery (generated images, optional generated video).
                let n = args.dropFirst().compactMap { Int($0) }.first ?? 3
                let created = try await PrivateTestKit.create(count: n, video: args.contains("--video"))
                log("created and hid \(created.privateIDs.count) synthetic private test asset(s) (\(created.videos) video): " +
                    created.privateIDs.joined(separator: ","))
            case "private-list":
                let items = PrivateTestKit.list()
                log("synthetic private test assets: \(items.count) (hidden: \(items.filter(\.hidden).count))")
                for (i, t) in items.enumerated() { log("private-test[\(i)] \(t.id) hidden=\(t.hidden) video=\(t.video)") }
            case "private-unhide-all":
                log("unhid \(try await PrivateTestKit.unhideAll()) synthetic private test asset(s)")
            case "private-adopt":
                // Reuse another instance's synthetic test assets (never real ones): `--from beta` or `--from default`.
                guard let i = args.firstIndex(of: "--from"), i + 1 < args.count else {
                    log("usage: privacy-test private-adopt --from <instance|default>"); return 2
                }
                let adopted = try PrivateTestKit.adopt(from: args[i + 1])
                // Counts only (private ids stay out of logs; `private-list` shows them on demand).
                log("adopted \(adopted.privateIDs.count) synthetic private test asset(s) (hidden: \(adopted.hidden))")
            case "explain-flags":
                guard args.count > 3 else { log("usage: privacy-test explain-flags <before> <after> <details-name>"); return 2 }
                for e in try PrivacyTestKit.explainFlags(args[1], args[2], detailsName: args[3]) {
                    log("flag change #\(e.index): transition \(e.transition) (identifiers only in the private details file)")
                }
                log("details for verification written (0600) to the private CloudBridge directory: \(args[3])")
            default: log("usage: privacy-test create [n]|hide [i]|unhide [i]|list|fingerprint <f>|compare <a> <b>|explain-flags <a> <b> <out>" +
                         "|private-create [n] [--video]|private-list|private-unhide-all|private-adopt --from <instance|default>"); return 2
            }
            return 0
        case "hidden-audit":
            // Privacy audit: writes the ORDINARY-namespace ids that hidden assets would have if they had leaked into
            // the hub index (opaque hashes only, file 0600), and tests whether lookup-by-identifier returns hidden
            // assets with default options (the incremental-sync path). Prints counts only.
            guard let name = args.first, let outURL = try? PrivacyTestKit.fingerprintURL(name) else {
                log("usage: hidden-audit <file-name> (written 0600 in the private CloudBridge directory)"); return 2
            }
            let out = outURL.path
            _ = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            let o = PHFetchOptions(); o.includeHiddenAssets = true; o.predicate = NSPredicate(format: "isHidden == YES")
            let hidden = PHAsset.fetchAssets(with: o)
            var locals: [String] = []; var ids: [String] = []
            hidden.enumerateObjects { a, _, _ in locals.append(a.localIdentifier); ids.append(AssetID.make(a.localIdentifier)) }
            let byIdDefault = PHAsset.fetchAssets(withLocalIdentifiers: locals, options: nil).count
            let plain = PHFetchOptions(); plain.includeHiddenAssets = false
            let byIdExplicit = PHAsset.fetchAssets(withLocalIdentifiers: locals, options: plain).count
            try ConnectorStore.writePrivate(Data(ids.joined(separator: "\n").utf8), to: URL(fileURLWithPath: out))
            log("hidden assets: \(ids.count); returned by fetchAssets(withLocalIdentifiers:) with nil options: \(byIdDefault); with includeHiddenAssets=false: \(byIdExplicit)")
            return 0
        case "private-gallery":
            // Local owner scope switch for the Private (Hidden) gallery (docs/api-reference.md §5a v2); the hub cannot change it.
            let usage = "usage: private-gallery scope off|synthetic|all [\(PrivateScopeSetting.allAcknowledgement)] | disable | status"
            switch args.first {
            case "scope":
                guard args.count > 1, let scope = PrivateScope(rawValue: args[1]) else { log(usage); return 2 }
                do {
                    try PrivateScopeSetting.set(scope, acknowledged: args.contains(PrivateScopeSetting.allAcknowledgement))
                } catch let f as PrivateScopeSetting.Failure { log("error: \(f.description)"); return 1 }
                log("private gallery scope on this Mac: \(PrivateScopeSetting.current.rawValue)")
            case "disable": try PrivateScopeSetting.set(.off); log("private gallery scope on this Mac: off")
            case "enable":
                log("'enable' was removed: choose a scope with 'private-gallery scope synthetic' (synthetic test assets only)")
                return 2
            case "status", nil: log("private gallery scope on this Mac: \(PrivateScopeSetting.current.rawValue)")
            default: log(usage); return 2
            }
            return 0
        case "write-back":
            // Local switch (docs/api-reference.md §7a). OFF by default; the hub cannot change it. No write-back
            // action exists yet, so enabling it would change nothing today.
            switch args.first {
            case "enable":
                guard WriteBackSetting.availableInThisRelease else {
                    log("write-back is disabled in this release and cannot be enabled"); return 1
                }
                try WriteBackSetting.set(true); log("write-back ENABLED on this Mac (no write action exists yet)")
            case "disable": try WriteBackSetting.set(false); log("write-back disabled on this Mac")
            case "status", nil:
                log("write-back \(WriteBackSetting.isEnabled ? "enabled" : "disabled") on this Mac" +
                    (WriteBackSetting.availableInThisRelease ? "" : " (not available in this release)"))
            default: log("usage: write-back enable|disable|status"); return 2
            }
            return 0
        case "journal":
            // Verifies the hash chain of the Mac-only Photos change journal. Prints counts only.
            guard args.first == "verify" else { log("usage: journal verify"); return 2 }
            do {
                let (n, _) = try Journal.verify(url: Journal.defaultURL)
                log("photos journal: \(n) entries, chain intact"); return 0
            } catch { log("photos journal: \(Connector.errorKey(error))"); return 1 }
        case "module":
            // Local switches for the read-only Apple modules (docs/modules/APPLE_MODULES.md); the hub cannot
            // change them. Turning a module off makes the running connector clear the hub copy within seconds.
            let store = AppleModuleSettings.standard
            let usage = "usage: module list | enable|disable <calendar|contacts|reminders> | " +
                "calendar include-notes on|off | calendar exclude|include <calendar title>"
            switch (args.first, args.dropFirst().first) {
            case ("list", _), (nil, _):
                let st = store.load()
                for id in AppleModuleSettings.moduleIDs { log("\(id): \(st.isEnabled(id) ? "enabled" : "disabled") on this Mac") }
                log("calendar: notes \(st.calendar.includeNotes ? "included" : "excluded"); " +
                    "\(st.calendar.excludedCalendars.count) calendar(s) excluded")
            case ("enable", let id?): try store.setEnabled(id, true); log("\(id) ENABLED on this Mac (macOS will ask for permission)")
            case ("disable", let id?): try store.setEnabled(id, false); log("\(id) disabled on this Mac; the hub copy will be cleared")
            case ("calendar", "include-notes"):
                guard let v = args.dropFirst(2).first, v == "on" || v == "off" else { log(usage); return 2 }
                try store.update { $0.calendar.includeNotes = (v == "on") }
                log("calendar notes \(v == "on" ? "included" : "excluded")")
            case ("calendar", let sub?) where sub == "exclude" || sub == "include":
                let title = args.dropFirst(2).joined(separator: " ")
                guard !title.isEmpty else { log(usage); return 2 }
                try store.update { s in
                    s.calendar.excludedCalendars.removeAll { $0.lowercased() == title.lowercased() }
                    if sub == "exclude" { s.calendar.excludedCalendars.append(title) }
                }
                log("calendar \(sub == "exclude" ? "excluded" : "included") (applies at the next sync)")
            default: log(usage); return 2
            }
            return 0
        case "unpair":
            ConnectorStore.forget(); WriteBackSetting.remove(); log("unpaired"); return 0
        case "run":
            guard let (cfg, ca, token) = try ConnectorStore.load() else { log("not paired; run: pair '<uri>'"); return 1 }
            // Direct LAN when possible, default route (Twingate) otherwise; docs/NETWORKING.md.
            let router = try HubRouter(baseURL: cfg.hubURL, caDER: ca, log: log)
            let hub = try HubClient(baseURL: cfg.hubURL, caDER: ca, token: token, router: router)
            let connector = try Connector(hub: hub, log: log)
            log("connector \(Connector.version) starting (\(ConnectorInstance.name.map { "instance \($0)" } ?? "default instance")); " +
                "hub \(cfg.hubURL.absoluteString)")
            router.start()
            await router.awaitInitialSelection()
            await connector.run()
            return 0
        default:
            log("unknown command \(command)"); return 2
        }
    } catch {
        log("error: \(Connector.errorKey(error))")
        return 1
    }
}

exit(await main())
