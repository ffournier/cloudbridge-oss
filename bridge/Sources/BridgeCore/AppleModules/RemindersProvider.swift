// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import EventKit

// Reminders module (docs/modules/APPLE_MODULES.md §5.2): EventKit reminders, full access, read-only.
// Scope: every incomplete reminder plus those completed in the last 30 days.

public struct RawReminderList: Sendable, Equatable {
    public var identifier: String, title: String, color: String?, source: String?
    public init(identifier: String, title: String, color: String? = nil, source: String? = nil) {
        self.identifier = identifier; self.title = title; self.color = color; self.source = source
    }
}

public struct RawReminder: Sendable, Equatable {
    public var itemIdentifier: String
    public var listIdentifier: String
    public var title: String?
    public var notes: String?
    public var url: URL?
    /// EventKit's due/start date components: a time of day present → timed; absent → all-day (floating date).
    public var due: DateComponents?
    public var start: DateComponents?
    public var priority: Int
    public var completed: Bool
    public var completedAt: Date?
    public var createdAt: Date?
    public var modifiedAt: Date?
    public var recurring: Bool
    public init(itemIdentifier: String, listIdentifier: String, title: String?, notes: String? = nil, url: URL? = nil,
                due: DateComponents? = nil, start: DateComponents? = nil, priority: Int = 0, completed: Bool = false,
                completedAt: Date? = nil, createdAt: Date? = nil, modifiedAt: Date? = nil, recurring: Bool = false) {
        self.itemIdentifier = itemIdentifier; self.listIdentifier = listIdentifier; self.title = title
        self.notes = notes; self.url = url; self.due = due; self.start = start; self.priority = priority
        self.completed = completed; self.completedAt = completedAt; self.createdAt = createdAt
        self.modifiedAt = modifiedAt; self.recurring = recurring
    }
}

public protocol ReminderSource: Sendable {
    func authorization() -> ModuleAuthorization
    func requestAccess() async -> Bool
    func lists() -> [RawReminderList]
    func reminders(completedSince: Date) async -> [RawReminder]
}

public struct ReminderListWire: Encodable, Equatable, Sendable {
    public let id: String, title: String, color: String?, source: String?
}

public struct ReminderWire: Encodable, Equatable, Sendable {
    public let id: String, listId: String, title: String, notes: String?, url: String?
    public let dueAt: String?, dueAllDay: Bool, startAt: String?, priority: Int
    public let completed: Bool, completedAt: String?, createdAt: String?, modifiedAt: String?, recurring: Bool
}

public struct RemindersProvider: AppleModuleProvider {
    public let id = "reminders"
    public let usageDescriptionKey = "NSRemindersFullAccessUsageDescription"
    public var changeNotification: Notification.Name? { .EKEventStoreChanged }
    public static let completedDays = 30

    let source: any ReminderSource
    let localCalendar: Calendar

    public init(source: any ReminderSource = EventKitReminderSource(), localCalendar: Calendar = .current) {
        self.source = source; self.localCalendar = localCalendar
    }

    public func authorization() -> ModuleAuthorization { source.authorization() }
    public func requestAccess() async -> Bool { await source.requestAccess() }

    public func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot {
        let lists = source.lists()
        let known = Set(lists.map(\.identifier))
        let since = now.addingTimeInterval(-Double(Self.completedDays) * 86400)
        var seen = Set<String>()
        var items: [ReminderWire] = []
        for r in await source.reminders(completedSince: since) where known.contains(r.listIdentifier) {
            if r.completed, let done = r.completedAt, done < since { continue }
            let w = wire(r)
            if seen.insert(w.id).inserted { items.append(w) }
        }
        return ModuleSnapshot(collections: [(key: "lists", items: lists.map(wire)), (key: "reminders", items: items)])
    }

    func listID(_ identifier: String) -> String { OpaqueID.make(id, "list", identifier) }

    func wire(_ l: RawReminderList) -> ReminderListWire {
        ReminderListWire(id: listID(l.identifier), title: TextCap.required(l.title, 512, fallback: "Reminders"),
                         color: l.color, source: TextCap.cap(l.source, 128))
    }

    /// (timestamp, isAllDay) for EventKit date components.
    func date(_ comps: DateComponents?) -> (String?, Bool) {
        guard let comps, let y = comps.year, let m = comps.month, let d = comps.day else { return (nil, false) }
        if comps.hour == nil {
            return (WireDate.floating(year: y, month: m, day: d), true)
        }
        var cal = comps.calendar ?? localCalendar
        if let tz = comps.timeZone { cal.timeZone = tz }
        guard let date = cal.date(from: comps) else { return (nil, false) }
        return (WireDate.utc(date), false)
    }

    func wire(_ r: RawReminder) -> ReminderWire {
        let (due, allDay) = date(r.due)
        let (start, _) = date(r.start)
        return ReminderWire(id: OpaqueID.make(id, "reminder", r.itemIdentifier), listId: listID(r.listIdentifier),
                            title: TextCap.required(r.title, 1024, fallback: "Untitled"),
                            notes: TextCap.cap(r.notes, 4000),
                            url: r.url.flatMap { $0.absoluteString.count <= 2048 ? $0.absoluteString : nil },
                            dueAt: due, dueAllDay: due != nil && allDay, startAt: start,
                            priority: min(max(r.priority, 0), 9), completed: r.completed,
                            completedAt: r.completed ? r.completedAt.map(WireDate.utc) : nil,
                            createdAt: r.createdAt.map(WireDate.utc), modifiedAt: r.modifiedAt.map(WireDate.utc),
                            recurring: r.recurring)
    }
}

// MARK: - EventKit (never exercised by tests)

public struct EventKitReminderSource: ReminderSource {
    let box = EventKitStoreBox()
    public init() {}

    public func authorization() -> ModuleAuthorization { EventKitStoreBox.authorization(.reminder) }

    public func requestAccess() async -> Bool {
        (try? await box.store.requestFullAccessToReminders()) ?? false
    }

    public func lists() -> [RawReminderList] {
        guard authorization() == .authorized else { return [] }
        return box.store.calendars(for: .reminder).map {
            RawReminderList(identifier: $0.calendarIdentifier, title: $0.title,
                            color: EventKitStoreBox.hex($0.cgColor), source: $0.source?.title)
        }
    }

    public func reminders(completedSince: Date) async -> [RawReminder] {
        guard authorization() == .authorized else { return [] }
        let store = box.store
        let cals = store.calendars(for: .reminder)
        guard !cals.isEmpty else { return [] }
        let open = store.predicateForIncompleteReminders(withDueDateStarting: nil, ending: nil, calendars: cals)
        let done = store.predicateForCompletedReminders(withCompletionDateStarting: completedSince, ending: Date(),
                                                        calendars: cals)
        return await fetch(store, open) + fetch(store, done)
    }

    private func fetch(_ store: EKEventStore, _ predicate: NSPredicate) async -> [RawReminder] {
        await withCheckedContinuation { (cont: CheckedContinuation<[RawReminder], Never>) in
            let once = ResumeOnce(cont)
            store.fetchReminders(matching: predicate) { reminders in
                let out = (reminders ?? []).map { r in
                    RawReminder(itemIdentifier: r.calendarItemIdentifier, listIdentifier: r.calendar.calendarIdentifier,
                                title: r.title, notes: r.notes, url: r.url, due: r.dueDateComponents,
                                start: r.startDateComponents, priority: r.priority, completed: r.isCompleted,
                                completedAt: r.completionDate, createdAt: r.creationDate,
                                modifiedAt: r.lastModifiedDate, recurring: r.hasRecurrenceRules)
                }
                once.resume(out)
            }
        }
    }
}
