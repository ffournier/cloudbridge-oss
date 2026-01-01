// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import EventKit

// Calendar module (docs/modules/APPLE_MODULES.md §5.1): EventKit, full access, read-only.

/// A calendar as the store gives it. `identifier` stays on the Mac.
public struct RawCalendar: Sendable, Equatable {
    public enum Kind: String, Sendable { case local, caldav, exchange, subscription, birthday, other }
    public var identifier: String
    public var title: String
    public var color: String?       // #RRGGBB
    public var source: String?
    public var kind: Kind
    public var writable: Bool
    public init(identifier: String, title: String, color: String?, source: String?, kind: Kind, writable: Bool) {
        self.identifier = identifier; self.title = title; self.color = color; self.source = source
        self.kind = kind; self.writable = writable
    }
}

/// One event occurrence as the store gives it. Identifiers stay on the Mac.
public struct RawEvent: Sendable, Equatable {
    public var itemIdentifier: String
    public var calendarIdentifier: String
    public var title: String?
    public var location: String?
    public var notes: String?
    public var url: URL?
    public var start: Date
    public var end: Date
    public var allDay: Bool
    public var timeZone: TimeZone?
    public var recurring: Bool
    public var status: String        // none|confirmed|tentative|canceled
    public var availability: String  // not_supported|busy|free|tentative|unavailable
    public var organizer: String?
    public var attendeeCount: Int
    public init(itemIdentifier: String, calendarIdentifier: String, title: String?, location: String? = nil,
                notes: String? = nil, url: URL? = nil, start: Date, end: Date, allDay: Bool = false,
                timeZone: TimeZone? = nil, recurring: Bool = false, status: String = "none",
                availability: String = "not_supported", organizer: String? = nil, attendeeCount: Int = 0) {
        self.itemIdentifier = itemIdentifier; self.calendarIdentifier = calendarIdentifier; self.title = title
        self.location = location; self.notes = notes; self.url = url; self.start = start; self.end = end
        self.allDay = allDay; self.timeZone = timeZone; self.recurring = recurring; self.status = status
        self.availability = availability; self.organizer = organizer; self.attendeeCount = attendeeCount
    }
}

public protocol CalendarSource: Sendable {
    func authorization() -> ModuleAuthorization
    func requestAccess() async -> Bool
    func calendars() -> [RawCalendar]
    func events(from: Date, to: Date, calendarIdentifiers: [String]) -> [RawEvent]
}

/// Wire models (encoded with the hub's snake_case strategy; nil fields are omitted).
public struct CalendarWire: Encodable, Equatable, Sendable {
    public let id: String, title: String, color: String?, source: String?, type: String, writable: Bool
}

public struct EventWire: Encodable, Equatable, Sendable {
    public let id: String, calendarId: String, title: String
    public let location: String?, notes: String?, url: String?
    public let startAt: String, endAt: String, allDay: Bool, timezone: String?, recurring: Bool
    public let status: String, availability: String, organizer: String?, attendeeCount: Int
}

public struct CalendarProvider: AppleModuleProvider {
    public let id = "calendar"
    public let usageDescriptionKey = "NSCalendarsFullAccessUsageDescription"
    public var changeNotification: Notification.Name? { .EKEventStoreChanged }
    public static let pastDays = 90, futureDays = 365

    let source: any CalendarSource
    /// Calendar used to read the date of all-day events (EventKit stores them as local-midnight floating dates).
    let localCalendar: Calendar

    public init(source: any CalendarSource = EventKitCalendarSource(), localCalendar: Calendar = .current) {
        self.source = source; self.localCalendar = localCalendar
    }

    public func authorization() -> ModuleAuthorization { source.authorization() }
    public func requestAccess() async -> Bool { await source.requestAccess() }

    public func window(now: Date) -> (Date, Date) {
        (now.addingTimeInterval(-Double(Self.pastDays) * 86400), now.addingTimeInterval(Double(Self.futureDays) * 86400))
    }

    public func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot {
        let excluded = Set(settings.calendar.excludedCalendars.map { $0.lowercased() })
        let cals = source.calendars().filter { !excluded.contains($0.title.lowercased()) }
        let (from, to) = window(now: now)
        let events = cals.isEmpty ? [] : source.events(from: from, to: to, calendarIdentifiers: cals.map(\.identifier))
        let allowed = Set(cals.map(\.identifier))
        let calWire = cals.map(wire)
        var seen = Set<String>()
        var evWire: [EventWire] = []
        for e in events where allowed.contains(e.calendarIdentifier) {
            let w = wire(e, includeNotes: settings.calendar.includeNotes)
            if seen.insert(w.id).inserted { evWire.append(w) }
        }
        evWire.sort { ($0.startAt, $0.id) < ($1.startAt, $1.id) }
        return ModuleSnapshot(envelope: ["window_start": WireDate.utc(from), "window_end": WireDate.utc(to)],
                              collections: [(key: "calendars", items: calWire), (key: "events", items: evWire)])
    }

    func calID(_ identifier: String) -> String { OpaqueID.make(id, "calendar", identifier) }

    func wire(_ c: RawCalendar) -> CalendarWire {
        CalendarWire(id: calID(c.identifier), title: TextCap.required(c.title, 512, fallback: "Calendar"),
                     color: c.color, source: TextCap.cap(c.source, 128), type: c.kind.rawValue, writable: c.writable)
    }

    func wire(_ e: RawEvent, includeNotes: Bool) -> EventWire {
        let start: String, end: String
        if e.allDay {
            // Floating dates. EventKit ends an all-day event at 23:59:59 of its last day (or at the next midnight);
            // the wire uses an exclusive end at the following midnight.
            let cal = localCalendar
            let startDay = cal.startOfDay(for: e.start)
            var endDay = cal.startOfDay(for: e.end)
            if e.end > endDay { endDay = cal.date(byAdding: .day, value: 1, to: endDay) ?? endDay }  // 23:59:59 → next midnight
            endDay = max(endDay, cal.date(byAdding: .day, value: 1, to: startDay) ?? endDay)          // at least one day
            start = WireDate.floating(startDay, calendar: cal)
            end = WireDate.floating(endDay, calendar: cal)
        } else {
            start = WireDate.utc(e.start)
            end = WireDate.utc(max(e.end, e.start))
        }
        let occurrence = OpaqueID.make(id, "event", "\(e.itemIdentifier)|\(WireDate.utc(e.start))")
        return EventWire(id: occurrence, calendarId: calID(e.calendarIdentifier),
                         title: TextCap.required(e.title, 512, fallback: "Untitled"),
                         location: TextCap.cap(e.location, 512), notes: includeNotes ? TextCap.cap(e.notes, 4000) : nil,
                         url: e.url.flatMap { u in u.absoluteString.count <= 2048 ? u.absoluteString : nil },
                         startAt: start, endAt: end, allDay: e.allDay,
                         timezone: TextCap.cap(e.timeZone?.identifier, 64), recurring: e.recurring,
                         status: e.status, availability: e.availability, organizer: TextCap.cap(e.organizer, 256),
                         attendeeCount: max(0, e.attendeeCount))
    }
}

// MARK: - EventKit (the only code that touches the real store; never exercised by tests)

/// Shared EventKit plumbing for Calendar and Reminders. One store per source, created lazily on first real use.
final class EventKitStoreBox: @unchecked Sendable {
    private let lock = NSLock()
    private var _store: EKEventStore?
    var store: EKEventStore {
        lock.withLock {
            if let s = _store { return s }
            let s = EKEventStore()
            _store = s
            return s
        }
    }

    static func authorization(_ type: EKEntityType) -> ModuleAuthorization {
        switch EKEventStore.authorizationStatus(for: type) {
        case .fullAccess: return .authorized
        case .writeOnly: return .writeOnly
        case .notDetermined: return .notDetermined
        case .restricted: return .restricted
        case .denied: return .denied
        @unknown default: return .denied
        }
    }

    static func hex(_ color: CGColor?) -> String? {
        guard let c = color?.converted(to: CGColorSpace(name: CGColorSpace.sRGB)!, intent: .defaultIntent, options: nil),
              let comps = c.components, comps.count >= 3 else { return nil }
        return WireDate.hexColor(red: Double(comps[0]), green: Double(comps[1]), blue: Double(comps[2]))
    }

    static func kind(_ cal: EKCalendar) -> RawCalendar.Kind {
        switch cal.type {
        case .local: return .local
        case .calDAV: return .caldav
        case .exchange: return .exchange
        case .subscription: return .subscription
        case .birthday: return .birthday
        @unknown default: return .other
        }
    }
}

public struct EventKitCalendarSource: CalendarSource {
    let box = EventKitStoreBox()
    public init() {}

    public func authorization() -> ModuleAuthorization { EventKitStoreBox.authorization(.event) }

    public func requestAccess() async -> Bool {
        (try? await box.store.requestFullAccessToEvents()) ?? false
    }

    public func calendars() -> [RawCalendar] {
        guard authorization() == .authorized else { return [] }
        return box.store.calendars(for: .event).map {
            RawCalendar(identifier: $0.calendarIdentifier, title: $0.title, color: EventKitStoreBox.hex($0.cgColor),
                        source: $0.source?.title, kind: EventKitStoreBox.kind($0), writable: $0.allowsContentModifications)
        }
    }

    public func events(from: Date, to: Date, calendarIdentifiers: [String]) -> [RawEvent] {
        guard authorization() == .authorized else { return [] }
        let store = box.store
        let wanted = Set(calendarIdentifiers)
        let cals = store.calendars(for: .event).filter { wanted.contains($0.calendarIdentifier) }
        guard !cals.isEmpty else { return [] }
        let predicate = store.predicateForEvents(withStart: from, end: to, calendars: cals)
        return store.events(matching: predicate).map { e in
            RawEvent(itemIdentifier: e.calendarItemIdentifier, calendarIdentifier: e.calendar.calendarIdentifier,
                     title: e.title, location: e.location, notes: e.notes, url: e.url, start: e.startDate,
                     end: e.endDate, allDay: e.isAllDay, timeZone: e.timeZone, recurring: e.hasRecurrenceRules,
                     status: Self.status(e.status), availability: Self.availability(e.availability),
                     organizer: e.organizer?.name, attendeeCount: e.attendees?.count ?? 0)
        }
    }

    static func status(_ s: EKEventStatus) -> String {
        switch s {
        case .confirmed: return "confirmed"
        case .tentative: return "tentative"
        case .canceled: return "canceled"
        default: return "none"
        }
    }

    static func availability(_ a: EKEventAvailability) -> String {
        switch a {
        case .busy: return "busy"
        case .free: return "free"
        case .tentative: return "tentative"
        case .unavailable: return "unavailable"
        default: return "not_supported"
        }
    }
}
