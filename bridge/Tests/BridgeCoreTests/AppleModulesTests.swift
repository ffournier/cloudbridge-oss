// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
@testable import BridgeCore

// Apple modules (docs/modules/APPLE_MODULES.md). Synthetic data and protocol fakes only: these tests never touch
// EventKit, Contacts.framework, TCC or any real user's stores.

// MARK: - Fakes

final class Box<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T
    init(_ v: T) { value = v }
    var get: T { lock.withLock { value } }
    func set(_ f: (inout T) -> Void) { lock.withLock { f(&value) } }
}

struct FakeCalendarSource: CalendarSource {
    var auth: ModuleAuthorization = .authorized
    var cals: [RawCalendar] = []
    var evs: [RawEvent] = []
    let queried = Box<[[String]]>([])
    func authorization() -> ModuleAuthorization { auth }
    func requestAccess() async -> Bool { true }
    func calendars() -> [RawCalendar] { cals }
    func events(from: Date, to: Date, calendarIdentifiers: [String]) -> [RawEvent] {
        queried.set { $0.append(calendarIdentifiers) }
        return evs.filter { calendarIdentifiers.contains($0.calendarIdentifier) && $0.start < to && $0.end >= from }
    }
}

struct FakeReminderSource: ReminderSource {
    var ls: [RawReminderList] = []
    var rs: [RawReminder] = []
    func authorization() -> ModuleAuthorization { .authorized }
    func requestAccess() async -> Bool { true }
    func lists() -> [RawReminderList] { ls }
    func reminders(completedSince: Date) async -> [RawReminder] { rs }
}

struct FakeContactSource: ContactSource {
    var cs: [RawContact] = []
    var gs: [RawGroup] = []
    func authorization() -> ModuleAuthorization { .authorized }
    func requestAccess() async -> Bool { true }
    func contacts() throws -> [RawContact] { cs }
    func groups() throws -> [RawGroup] { gs }
}

/// A provider whose authorization, prompt and snapshot are scripted.
struct FakeProvider: AppleModuleProvider {
    let id: String
    let usageDescriptionKey = "NSFakeUsageDescription"
    var changeNotification: Notification.Name? { nil }
    let auth: Box<ModuleAuthorization>
    let requests = Box(0)
    let snapshots = Box(0)
    let items: Box<Int>
    init(id: String, auth: ModuleAuthorization = .authorized, items: Int = 3) {
        self.id = id; self.auth = Box(auth); self.items = Box(items)
    }
    func authorization() -> ModuleAuthorization { auth.get }
    func requestAccess() async -> Bool { requests.set { $0 += 1 }; auth.set { $0 = .authorized }; return true }
    func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot {
        snapshots.set { $0 += 1 }
        let xs: [any Encodable & Sendable] = (0..<items.get).map { LabeledWire(label: nil, value: "item-\($0)") }
        return ModuleSnapshot(collections: [(key: "things", items: xs)])
    }
}

actor FakeTransport: ModuleTransport {
    var posts: [(module: String, syncID: String, seq: Int, final: Bool, count: Int)] = []
    var clears: [String] = []
    var failNext: [ModuleTransportError] = []
    func failNextPost(_ e: ModuleTransportError) { failNext.append(e) }
    func postSync(module: String, chunk: SyncChunk) async throws {
        if !failNext.isEmpty { throw failNext.removeFirst() }
        posts.append((module, chunk.syncID, chunk.seq, chunk.final, chunk.counts.values.reduce(0, +)))
    }
    func clear(module: String) async throws { clears.append(module) }
}

func utc(_ s: String) -> Date { ISO8601DateFormatter().date(from: s)! }

func json(_ v: some Encodable) throws -> [String: Any] {
    try JSONSerialization.jsonObject(with: JSONEncoder.hub.encode(v)) as! [String: Any]
}

final class AppleModulesTests: XCTestCase {
    var tmp: URL!
    let pairing = ConnectorConfig(hubURL: URL(string: "https://192.0.2.10:8640")!, caSHA256: String(repeating: "ab", count: 32),
                                  clientID: "client-1")

    override func setUpWithError() throws {
        tmp = FileManager.default.temporaryDirectory.appendingPathComponent("cb-modules-\(UUID().uuidString)")
    }

    override func tearDownWithError() throws { try? FileManager.default.removeItem(at: tmp) }

    func settings(pairing p: ConnectorConfig?? = nil) -> AppleModuleSettings {
        let cfg: ConnectorConfig? = p ?? pairing
        return AppleModuleSettings(url: tmp.appendingPathComponent("modules.json"), pairing: { cfg })
    }

    var rome: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = TimeZone(identifier: "Europe/Rome")!
        return c
    }

    // MARK: ids, caps, capability

    func testOpaqueIDsAreStableNamespacedAndNeverPhotoShaped() {
        let a = OpaqueID.make("calendar", "event", "ABC-123")
        XCTAssertEqual(a.count, 32)
        XCTAssertTrue(a.allSatisfy { "0123456789abcdef".contains($0) })
        XCTAssertEqual(a, OpaqueID.make("calendar", "event", "ABC-123"))
        XCTAssertNotEqual(a, OpaqueID.make("calendar", "calendar", "ABC-123"))
        XCTAssertNotEqual(a, OpaqueID.make("reminders", "event", "ABC-123"))
        XCTAssertFalse(a.contains("ABC"))
        XCTAssertNotEqual(a.count, AssetID.make("ABC-123").count)
    }

    func testTextCaps() {
        XCTAssertNil(TextCap.cap("   ", 10))
        XCTAssertNil(TextCap.cap(nil, 10))
        XCTAssertEqual(TextCap.cap("  hello  ", 10), "hello")
        XCTAssertEqual(TextCap.cap("ééééé", 3), "ééé")
        XCTAssertEqual(TextCap.required(nil, 5, fallback: "x"), "x")
        XCTAssertEqual(WireDate.hexColor(red: 1, green: 0.5, blue: 0), "#FF8000")
    }

    func testCapabilityMatrix() {
        let p = FakeProvider(id: "calendar")
        XCTAssertEqual(p.capability(optedIn: false, hasUsageDescription: true).reason, "not_enabled_on_mac")
        XCTAssertEqual(p.capability(optedIn: true, hasUsageDescription: false).reason, "usage_description_missing")
        XCTAssertEqual(p.capability(optedIn: true, hasUsageDescription: true),
                       AppleModuleState(available: true, authorized: true, reason: nil))
        for (a, r) in [(ModuleAuthorization.denied, "permission_denied"), (.restricted, "permission_restricted"),
                       (.writeOnly, "permission_write_only"), (.notDetermined, "permission_not_requested")] {
            p.auth.set { $0 = a }
            let s = p.capability(optedIn: true, hasUsageDescription: true)
            XCTAssertFalse(s.available); XCTAssertEqual(s.reason, r)
        }
    }

    // MARK: settings

    func testSettingsAreOffByDefaultAndBoundToThePairing() throws {
        let s = settings()
        XCTAssertEqual(s.load(), AppleModuleSettings.State())
        try s.setEnabled("calendar", true)
        try s.setEnabled("contacts", true)
        try s.setEnabled("calendar", true)
        XCTAssertEqual(s.load().enabled, ["calendar", "contacts"])
        let mode = try FileManager.default.attributesOfItem(atPath: tmp.appendingPathComponent("modules.json").path)[.posixPermissions] as? Int
        XCTAssertEqual(mode, 0o600)
        try s.setEnabled("calendar", false)
        XCTAssertEqual(s.load().enabled, ["contacts"])
        // Another pairing (re-pair, other hub) voids the opt-in.
        let other = ConnectorConfig(hubURL: pairing.hubURL, caSHA256: pairing.caSHA256, clientID: "client-2")
        XCTAssertEqual(settings(pairing: .some(other)).load().enabled, [])
        XCTAssertThrowsError(try s.setEnabled("photos", true))
        XCTAssertThrowsError(try settings(pairing: .some(nil)).setEnabled("calendar", true))  // not paired
    }

    // MARK: calendar

    func testCalendarSnapshotMapsTimedAndAllDayEventsAndHonoursOptions() async throws {
        let work = RawCalendar(identifier: "cal-work", title: "Work", color: "#112233", source: "iCloud", kind: .caldav, writable: true)
        let priv = RawCalendar(identifier: "cal-private", title: "Private", color: nil, source: nil, kind: .local, writable: true)
        let midnight = rome.date(from: DateComponents(year: 2026, month: 12, day: 3))!
        let evs = [
            RawEvent(itemIdentifier: "e1", calendarIdentifier: "cal-work", title: "Standup", notes: "secret notes",
                     start: utc("2026-12-01T09:00:00Z"), end: utc("2026-12-01T09:15:00Z"), timeZone: TimeZone(identifier: "Europe/Rome"),
                     status: "confirmed", availability: "busy", organizer: "Alex", attendeeCount: 4),
            // all-day, EventKit style end 23:59:59 of the same local day
            RawEvent(itemIdentifier: "e2", calendarIdentifier: "cal-work", title: nil, start: midnight,
                     end: midnight.addingTimeInterval(86399), allDay: true),
            // all-day, two days, end at the next local midnight
            RawEvent(itemIdentifier: "e3", calendarIdentifier: "cal-work", title: "Trip", start: midnight,
                     end: midnight.addingTimeInterval(2 * 86400), allDay: true),
            // recurring: two occurrences of the same item get different ids
            RawEvent(itemIdentifier: "e4", calendarIdentifier: "cal-work", title: "Weekly", start: utc("2026-12-07T08:00:00Z"),
                     end: utc("2026-12-07T09:00:00Z"), recurring: true),
            RawEvent(itemIdentifier: "e4", calendarIdentifier: "cal-work", title: "Weekly", start: utc("2026-12-14T08:00:00Z"),
                     end: utc("2026-12-14T09:00:00Z"), recurring: true),
            RawEvent(itemIdentifier: "p1", calendarIdentifier: "cal-private", title: "Hidden appointment",
                     start: utc("2026-12-02T09:00:00Z"), end: utc("2026-12-02T10:00:00Z")),
        ]
        let source = FakeCalendarSource(cals: [work, priv], evs: evs)
        let provider = CalendarProvider(source: source, localCalendar: rome)
        var st = AppleModuleSettings.State(enabled: ["calendar"])
        st.calendar.excludedCalendars = ["private"]           // case-insensitive title match
        let snap = try await provider.snapshot(settings: st, now: utc("2026-11-27T12:00:00Z"))
        XCTAssertEqual(source.queried.get, [["cal-work"]])    // the excluded calendar is never even queried
        XCTAssertEqual(snap.envelope["window_start"], "2026-08-29T12:00:00Z")
        XCTAssertEqual(snap.envelope["window_end"], "2027-11-27T12:00:00Z")
        let cals = snap.collections[0].items as! [CalendarWire]
        let events = snap.collections[1].items as! [EventWire]
        XCTAssertEqual(cals.map(\.title), ["Work"])
        XCTAssertEqual(events.count, 5)
        XCTAssertFalse(events.contains { $0.title == "Hidden appointment" })
        let standup = events.first { $0.title == "Standup" }!
        XCTAssertEqual(standup.startAt, "2026-12-01T09:00:00Z")
        XCTAssertEqual(standup.endAt, "2026-12-01T09:15:00Z")
        XCTAssertNil(standup.notes)                            // notes are opt-in
        XCTAssertEqual(standup.calendarId, cals[0].id)
        XCTAssertEqual(standup.timezone, "Europe/Rome")
        XCTAssertEqual(standup.organizer, "Alex")
        XCTAssertEqual(standup.attendeeCount, 4)
        let oneDay = events.first { $0.title == "Untitled" }!
        XCTAssertEqual([oneDay.startAt, oneDay.endAt], ["2026-12-03T00:00:00Z", "2026-12-04T00:00:00Z"])
        let trip = events.first { $0.title == "Trip" }!
        XCTAssertEqual([trip.startAt, trip.endAt], ["2026-12-03T00:00:00Z", "2026-12-05T00:00:00Z"])
        let weekly = events.filter { $0.title == "Weekly" }
        XCTAssertEqual(Set(weekly.map(\.id)).count, 2)
        XCTAssertEqual(events.map(\.startAt), events.map(\.startAt).sorted())
        // Nothing Apple-identifying is in the wire form.
        let encoded = String(decoding: try JSONEncoder.hub.encode(events), as: UTF8.self)
        for raw in ["cal-work", "\"e1\"", "\"e4\"", "cal-private"] { XCTAssertFalse(encoded.contains(raw), raw) }

        st.calendar.includeNotes = true
        let withNotes = try await provider.snapshot(settings: st, now: utc("2026-11-27T12:00:00Z"))
        XCTAssertEqual((withNotes.collections[1].items as! [EventWire]).first { $0.title == "Standup" }?.notes, "secret notes")
    }

    func testEventWireKeysAndCaps() throws {
        let p = CalendarProvider(source: FakeCalendarSource(), localCalendar: rome)
        let e = RawEvent(itemIdentifier: "x", calendarIdentifier: "c", title: String(repeating: "t", count: 600),
                         location: String(repeating: "l", count: 600), notes: String(repeating: "n", count: 5000),
                         url: URL(string: "https://example.org/" + String(repeating: "u", count: 3000)),
                         start: utc("2026-12-01T10:00:00Z"), end: utc("2026-12-01T09:00:00Z"))
        let w = p.wire(e, includeNotes: true)
        XCTAssertEqual(w.title.count, 512); XCTAssertEqual(w.location?.count, 512); XCTAssertEqual(w.notes?.count, 4000)
        XCTAssertNil(w.url)                                     // too long: dropped rather than truncated
        XCTAssertEqual(w.endAt, w.startAt)                      // never ends before it starts
        let obj = try json(w)
        for k in ["calendar_id", "start_at", "end_at", "all_day", "attendee_count"] { XCTAssertNotNil(obj[k], k) }
        XCTAssertNil(obj["organizer"])                          // nil fields are omitted
    }

    // MARK: reminders

    func testRemindersSnapshot() async throws {
        let now = utc("2026-11-27T12:00:00Z")
        let source = FakeReminderSource(
            ls: [RawReminderList(identifier: "L1", title: "Groceries", color: "#FF0000", source: "iCloud")],
            rs: [
                RawReminder(itemIdentifier: "r1", listIdentifier: "L1", title: "Milk",
                            due: DateComponents(year: 2026, month: 12, day: 3), priority: 12),
                RawReminder(itemIdentifier: "r2", listIdentifier: "L1", title: "Call",
                            due: DateComponents(timeZone: TimeZone(identifier: "Europe/Rome"), year: 2026, month: 12, day: 3,
                                                hour: 10, minute: 30), priority: 1),
                RawReminder(itemIdentifier: "r3", listIdentifier: "L1", title: "Old", completed: true,
                            completedAt: utc("2026-10-01T10:00:00Z")),
                RawReminder(itemIdentifier: "r4", listIdentifier: "L1", title: "Done", completed: true,
                            completedAt: utc("2026-11-26T10:00:00Z")),
                RawReminder(itemIdentifier: "r5", listIdentifier: "unknown-list", title: "Orphan"),
            ])
        let snap = try await RemindersProvider(source: source, localCalendar: rome).snapshot(settings: .init(), now: now)
        let lists = snap.collections[0].items as! [ReminderListWire]
        let items = snap.collections[1].items as! [ReminderWire]
        XCTAssertEqual(lists.first?.color, "#FF0000")
        XCTAssertEqual(items.map(\.title), ["Milk", "Call", "Done"])
        let milk = items[0], call = items[1], done = items[2]
        XCTAssertEqual(milk.dueAt, "2026-12-03T00:00:00Z"); XCTAssertTrue(milk.dueAllDay); XCTAssertEqual(milk.priority, 9)
        XCTAssertEqual(call.dueAt, "2026-12-03T09:30:00Z"); XCTAssertFalse(call.dueAllDay)
        XCTAssertEqual(done.completedAt, "2026-11-26T10:00:00Z")
        XCTAssertEqual(milk.listId, lists[0].id)
        XCTAssertNotNil(try json(call)["due_all_day"])
    }

    // MARK: contacts

    func testContactsSnapshot() async throws {
        let many = (0..<15).map { RawLabeled(label: "other", value: "+39 000 \($0)") }
        let source = FakeContactSource(
            cs: [
                RawContact(identifier: "C1", givenName: "Ada", familyName: "Lovelace", phones: many,
                           emails: [RawLabeled(label: "work", value: " ada@example.org ")],
                           addresses: [RawAddress(label: "home", city: "Testville"), RawAddress(label: "empty")],
                           birthday: DateComponents(year: 1815, month: 12, day: 10)),
                RawContact(identifier: "C2", isOrganization: true, organization: "Acme Synthetic",
                           birthday: DateComponents(month: 4, day: 1)),
                RawContact(identifier: "C3", givenName: String(repeating: "x", count: 300),
                           birthday: DateComponents(year: 2000, month: 13, day: 1)),
            ],
            gs: [RawGroup(identifier: "G1", name: "Family", memberIdentifiers: ["C1", "C1", "C2"]),
                 RawGroup(identifier: "G2", name: "Work", memberIdentifiers: ["C1"])])
        let snap = try await ContactsProvider(source: source).snapshot(settings: .init(), now: Date())
        let groups = snap.collections[0].items as! [GroupWire]
        let people = snap.collections[1].items as! [ContactWire]
        XCTAssertEqual(snap.collections.map(\.key), ["groups", "contacts"])  // groups before members
        let ada = people[0], acme = people[1], long = people[2]
        XCTAssertEqual(ada.phones.count, 10)
        XCTAssertEqual(ada.emails, [LabeledWire(label: "work", value: "ada@example.org")])
        XCTAssertEqual(ada.addresses.count, 1)                              // empty address dropped
        XCTAssertEqual(ada.birthday, "1815-12-10")
        XCTAssertEqual(Set(ada.groupIds), Set(groups.map(\.id)))
        XCTAssertEqual(ada.groupIds.count, 2)                               // duplicates removed
        XCTAssertEqual(acme.kind, "organization"); XCTAssertEqual(acme.birthday, "--04-01")
        XCTAssertEqual(long.givenName?.count, 256); XCTAssertNil(long.birthday)
        let obj = try json(ada)
        for k in ["given_name", "family_name", "group_ids"] { XCTAssertNotNil(obj[k], k) }
        XCTAssertFalse(String(decoding: try JSONEncoder.hub.encode(people), as: UTF8.self).contains("\"C1\""))
    }

    // MARK: chunker

    func testChunkerRespectsItemAndByteLimitsAndOrder() throws {
        let things: [any Encodable & Sendable] = (0..<1200).map { LabeledWire(label: "l", value: String(repeating: "v", count: 40) + "\($0)") }
        let parents: [any Encodable & Sendable] = (0..<3).map { GroupWire(id: OpaqueID.make("t", "g", "\($0)"), name: "G\($0)") }
        let snap = ModuleSnapshot(envelope: ["window_start": "2026-01-01T00:00:00Z"],
                                  collections: [(key: "groups", items: parents), (key: "things", items: things)])
        let (chunks, dropped) = try SyncChunker.chunks(snap, syncID: "f" + String(repeating: "0", count: 31), maxBytes: 16 * 1024,
                                                       maxItems: 500)
        XCTAssertEqual(dropped, 0)
        XCTAssertGreaterThan(chunks.count, 3)
        XCTAssertEqual(chunks.map(\.seq), Array(0..<chunks.count))
        XCTAssertEqual(chunks.map(\.final), Array(repeating: false, count: chunks.count - 1) + [true])
        XCTAssertEqual(chunks.reduce(0) { $0 + ($1.counts["things"] ?? 0) }, 1200)
        XCTAssertEqual(chunks[0].collections.first?.key, "groups")
        for c in chunks {
            let data = try JSONEncoder.hub.encode(c)
            XCTAssertLessThanOrEqual(data.count, 16 * 1024)
            let obj = try JSONSerialization.jsonObject(with: data) as! [String: Any]
            XCTAssertEqual(obj["sync_id"] as? String, c.syncID)
            XCTAssertEqual(obj["window_start"] as? String, "2026-01-01T00:00:00Z")
            XCTAssertLessThanOrEqual(c.counts.values.max() ?? 0, 500)
        }
        // item cap alone
        let small = ModuleSnapshot(collections: [(key: "things", items: Array(things.prefix(1001)))])
        let byCount = try SyncChunker.chunks(small, syncID: "a", maxBytes: 10_000_000, maxItems: 500).chunks
        XCTAssertEqual(byCount.map { $0.counts["things"] ?? 0 }, [500, 500, 1])
    }

    func testChunkerEmptySnapshotStillFinalisesAndDropsOversize() throws {
        let empty = try SyncChunker.chunks(ModuleSnapshot(collections: [(key: "events", items: [])]), syncID: "a")
        XCTAssertEqual(empty.chunks.count, 1)
        XCTAssertTrue(empty.chunks[0].final)
        let huge: [any Encodable & Sendable] = [LabeledWire(label: nil, value: String(repeating: "x", count: 5000)),
                                               LabeledWire(label: nil, value: "ok")]
        let r = try SyncChunker.chunks(ModuleSnapshot(collections: [(key: "things", items: huge)]), syncID: "a", maxBytes: 2048)
        XCTAssertEqual(r.dropped, 1)
        XCTAssertEqual(r.chunks.first?.counts["things"], 1)
        XCTAssertEqual(SyncChunker.newSyncID().count, 32)
    }

    // MARK: engine

    func engine(_ providers: [any AppleModuleProvider], transport: FakeTransport, clock: Box<Date>,
                plist: Bool = true) -> AppleModuleSync {
        AppleModuleSync(providers: providers, settings: settings(), transport: transport,
                        hasUsageDescription: { _ in plist }, log: { _ in }, clock: { clock.get })
    }

    func testEngineDoesNothingButClearUntilTheOwnerOptsIn() async throws {
        let p = FakeProvider(id: "calendar", auth: .notDetermined)
        let t = FakeTransport()
        let e = engine([p], transport: t, clock: Box(Date()))
        let states = await e.heartbeatStates()
        XCTAssertEqual(states["calendar"]?.reason, "not_enabled_on_mac")
        XCTAssertEqual(states["calendar"]?.available, false)
        for _ in 0..<3 { await e.tick(module: "calendar") }
        let clears = await t.clears
        XCTAssertEqual(clears, ["calendar"])           // the hub copy is cleared once, not on every tick
        XCTAssertEqual(p.requests.get, 0)               // never prompts without the local opt-in
        XCTAssertEqual(p.snapshots.get, 0)              // never reads the store
        let posts = await t.posts
        XCTAssertTrue(posts.isEmpty)
    }

    func testEngineRequestsPermissionAfterOptInThenSyncsWhenDue() async throws {
        let p = FakeProvider(id: "reminders", auth: .notDetermined, items: 3)
        let t = FakeTransport()
        let clock = Box(utc("2026-11-27T12:00:00Z"))
        let e = engine([p], transport: t, clock: clock)
        try settings().setEnabled("reminders", true)
        let r1 = await e.tick(module: "reminders")
        XCTAssertEqual(r1, .synced(3))
        XCTAssertEqual(p.requests.get, 1)
        let states = await e.heartbeatStates()
        XCTAssertEqual(states["reminders"], AppleModuleState(available: true, authorized: true, reason: nil))
        let r2 = await e.tick(module: "reminders")
        XCTAssertEqual(r2, .skipped("not_due"))
        // a store change syncs after the debounce
        await e.markDirty("reminders")
        let r3 = await e.tick(module: "reminders")
        XCTAssertEqual(r3, .skipped("not_due"))
        clock.set { $0 = $0.addingTimeInterval(6) }
        let r4 = await e.tick(module: "reminders")
        XCTAssertEqual(r4, .synced(3))
        // and on the timer
        clock.set { $0 = $0.addingTimeInterval(AppleModuleSync.syncInterval) }
        let r5 = await e.tick(module: "reminders")
        XCTAssertEqual(r5, .synced(3))
        XCTAssertEqual(p.snapshots.get, 3)
        let posts = await t.posts
        XCTAssertEqual(posts.count, 3)
        XCTAssertTrue(posts.allSatisfy { $0.final && $0.seq == 0 && $0.count == 3 })
        XCTAssertEqual(Set(posts.map(\.syncID)).count, 3)
    }

    func testEngineClearsWhenTheOwnerOptsOutOrPermissionIsRevoked() async throws {
        let p = FakeProvider(id: "contacts")
        let t = FakeTransport()
        let e = engine([p], transport: t, clock: Box(Date()))
        try settings().setEnabled("contacts", true)
        _ = await e.tick(module: "contacts")
        try settings().setEnabled("contacts", false)
        _ = await e.tick(module: "contacts")
        var clears = await t.clears
        XCTAssertEqual(clears, ["contacts"])
        try settings().setEnabled("contacts", true)
        _ = await e.tick(module: "contacts", force: true)
        p.auth.set { $0 = .denied }
        let r = await e.tick(module: "contacts")
        XCTAssertEqual(r, .skipped("permission_denied"))
        clears = await t.clears
        XCTAssertEqual(clears, ["contacts", "contacts"])
    }

    func testEngineReportsMissingUsageDescriptionWithoutPrompting() async {
        let p = FakeProvider(id: "calendar", auth: .notDetermined)
        let e = engine([p], transport: FakeTransport(), clock: Box(Date()), plist: false)
        try? settings().setEnabled("calendar", true)
        let r = await e.tick(module: "calendar")
        XCTAssertEqual(r, .skipped("usage_description_missing"))
        XCTAssertEqual(p.requests.get, 0)
    }

    func testEngineRetriesOnceOnOutOfOrderAndBacksOffWhenDisabledOnHub() async throws {
        let p = FakeProvider(id: "calendar", items: 2)
        let t = FakeTransport()
        let clock = Box(Date())
        let e = engine([p], transport: t, clock: clock)
        try settings().setEnabled("calendar", true)
        await t.failNextPost(.outOfOrder)
        let r1 = await e.tick(module: "calendar")
        XCTAssertEqual(r1, .synced(2))
        await t.failNextPost(.disabledOnHub)
        let r2 = await e.tick(module: "calendar", force: true)
        XCTAssertEqual(r2, .skipped("disabled_on_hub"))
        let st = await e.heartbeatStates()["calendar"]
        XCTAssertEqual(st?.reason, "disabled_on_hub")
        XCTAssertEqual(st?.available, false)
        let r3 = await e.tick(module: "calendar")
        XCTAssertEqual(r3, .skipped("disabled_on_hub"))   // backing off
        clock.set { $0 = $0.addingTimeInterval(AppleModuleSync.disabledOnHubBackoff + 1) }
        let r4 = await e.tick(module: "calendar")
        XCTAssertEqual(r4, .synced(2))
    }

    func testRefreshTaskSyncsAndCompletesWithCountsOnly() async throws {
        let p = FakeProvider(id: "calendar", items: 4)
        let t = FakeTransport()
        let e = engine([p, FakeProvider(id: "contacts")], transport: t, clock: Box(Date()))
        // Routed through the platform ModuleHost (APPLE_MODULES.md §9 adapter): only `refresh` is served.
        let host = ModuleHost(AppleModuleAdapter.adapters(for: e))
        XCTAssertEqual(Set(host.providers.keys), ["calendar", "contacts"])
        let tid = String(repeating: "a", count: 32)
        XCTAssertNoThrow(try host.route(ModuleTask(taskId: tid, module: "calendar", action: "refresh")))
        XCTAssertThrowsError(try host.route(ModuleTask(taskId: tid, module: "calendar", action: "upsert_event"))) {
            XCTAssertEqual($0 as? ModuleTaskError, .actionNotAllowed)
        }
        XCTAssertThrowsError(try host.route(ModuleTask(taskId: tid, module: "drive", action: "refresh"))) {
            XCTAssertEqual($0 as? ModuleTaskError, .unknownModule)
        }
        let cal = try host.route(ModuleTask(taskId: tid, module: "calendar", action: "refresh"))
        do {                                                             // not opted in yet: refused with a category
            _ = try await cal.handle(ModuleTask(taskId: tid, module: "calendar", action: "refresh"))
            XCTFail("expected a refusal")
        } catch {
            XCTAssertEqual(Connector.errorKey(error), "not_enabled_on_mac")
        }
        try settings().setEnabled("calendar", true)
        guard case let .done(result) = try await cal.handle(ModuleTask(taskId: tid, module: "calendar", action: "refresh")) else {
            return XCTFail("expected done")
        }
        XCTAssertEqual(result, ["items": "4"])                           // counts only
        let posted = await t.posts
        XCTAssertEqual(posted.map(\.count).reduce(0, +), 4)
    }

    func testAppleModulesAreExemptFromThePhotosGate() async throws {
        let t = FakeTransport()
        let e = engine([FakeProvider(id: "reminders", items: 1)], transport: t, clock: Box(Date()))
        try settings().setEnabled("reminders", true)
        _ = await e.tick(module: "reminders")
        let host = ModuleHost(AppleModuleAdapter.adapters(for: e))
        let states = await host.states(photosAuthorized: false)
        XCTAssertEqual(states["reminders"], ModuleState(available: true, authorized: true, reason: nil, version: "1"))
    }

    func testHeartbeatCarriesModuleStates() throws {
        let hb = Heartbeat(version: "t", photosAuthorized: true, libraryAvailable: true,
                           modules: ["calendar": ModuleState(available: false, authorized: false, reason: "not_enabled_on_mac",
                                                             version: "1")])
        let obj = try json(hb)
        let cal = (obj["modules"] as? [String: Any])?["calendar"] as? [String: Any]
        XCTAssertEqual(cal?["reason"] as? String, "not_enabled_on_mac")
        XCTAssertEqual(cal?["version"] as? String, "1")
        XCTAssertNil(try json(Heartbeat(version: "t", photosAuthorized: true, libraryAvailable: true))["modules"])
    }

    func testTransportMapsHubErrors() {
        XCTAssertEqual(HubModuleTransport.map(HubError.http(409, #"{"error":{"code":"sync_out_of_order"}}"#)) as? ModuleTransportError, .outOfOrder)
        XCTAssertEqual(HubModuleTransport.map(HubError.http(409, #"{"error":{"code":"module_disabled"}}"#)) as? ModuleTransportError, .disabledOnHub)
        XCTAssertEqual(HubModuleTransport.map(HubError.http(404, "")) as? ModuleTransportError, .disabledOnHub)
        XCTAssertNil(HubModuleTransport.map(HubError.http(500, "")) as? ModuleTransportError)
    }
}
