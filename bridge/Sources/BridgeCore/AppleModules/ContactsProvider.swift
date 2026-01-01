// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Contacts

// Contacts module (docs/modules/APPLE_MODULES.md §5.3): Contacts.framework, read-only.
// Never fetched: notes (restricted entitlement), images, relations, social profiles, IM handles.

public struct RawLabeled: Sendable, Equatable {
    public var label: String?, value: String
    public init(label: String?, value: String) { self.label = label; self.value = value }
}

public struct RawAddress: Sendable, Equatable {
    public var label: String?, street: String?, city: String?, region: String?, postalCode: String?, country: String?
    public init(label: String? = nil, street: String? = nil, city: String? = nil, region: String? = nil,
                postalCode: String? = nil, country: String? = nil) {
        self.label = label; self.street = street; self.city = city; self.region = region
        self.postalCode = postalCode; self.country = country
    }
}

public struct RawContact: Sendable, Equatable {
    public var identifier: String
    public var isOrganization: Bool
    public var givenName: String?, middleName: String?, familyName: String?, nickname: String?
    public var organization: String?, department: String?, jobTitle: String?
    public var phones: [RawLabeled], emails: [RawLabeled], addresses: [RawAddress], urls: [RawLabeled]
    public var birthday: DateComponents?
    public init(identifier: String, isOrganization: Bool = false, givenName: String? = nil, middleName: String? = nil,
                familyName: String? = nil, nickname: String? = nil, organization: String? = nil,
                department: String? = nil, jobTitle: String? = nil, phones: [RawLabeled] = [],
                emails: [RawLabeled] = [], addresses: [RawAddress] = [], urls: [RawLabeled] = [],
                birthday: DateComponents? = nil) {
        self.identifier = identifier; self.isOrganization = isOrganization; self.givenName = givenName
        self.middleName = middleName; self.familyName = familyName; self.nickname = nickname
        self.organization = organization; self.department = department; self.jobTitle = jobTitle
        self.phones = phones; self.emails = emails; self.addresses = addresses; self.urls = urls
        self.birthday = birthday
    }
}

public struct RawGroup: Sendable, Equatable {
    public var identifier: String, name: String, memberIdentifiers: [String]
    public init(identifier: String, name: String, memberIdentifiers: [String]) {
        self.identifier = identifier; self.name = name; self.memberIdentifiers = memberIdentifiers
    }
}

public protocol ContactSource: Sendable {
    func authorization() -> ModuleAuthorization
    func requestAccess() async -> Bool
    func contacts() throws -> [RawContact]
    func groups() throws -> [RawGroup]
}

public struct LabeledWire: Encodable, Equatable, Sendable { public let label: String?, value: String }
public struct AddressWire: Encodable, Equatable, Sendable {
    public let label: String?, street: String?, city: String?, region: String?, postalCode: String?, country: String?
}
public struct GroupWire: Encodable, Equatable, Sendable { public let id: String, name: String }
public struct ContactWire: Encodable, Equatable, Sendable {
    public let id: String, kind: String
    public let givenName: String?, middleName: String?, familyName: String?, nickname: String?
    public let organization: String?, department: String?, jobTitle: String?
    public let phones: [LabeledWire], emails: [LabeledWire], addresses: [AddressWire], urls: [LabeledWire]
    public let birthday: String?
    public let groupIds: [String]
}

public struct ContactsProvider: AppleModuleProvider {
    public let id = "contacts"
    public let usageDescriptionKey = "NSContactsUsageDescription"
    public var changeNotification: Notification.Name? { .CNContactStoreDidChange }
    static let maxEntries = 10, maxGroups = 50, cap = 256

    let source: any ContactSource
    public init(source: any ContactSource = ContactsFrameworkSource()) { self.source = source }

    public func authorization() -> ModuleAuthorization { source.authorization() }
    public func requestAccess() async -> Bool { await source.requestAccess() }

    public func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot {
        let groups = try source.groups()
        var membership: [String: [String]] = [:]
        for g in groups.sorted(by: { $0.name < $1.name }) {
            for m in g.memberIdentifiers { membership[m, default: []].append(groupID(g.identifier)) }
        }
        var seen = Set<String>()
        var people: [ContactWire] = []
        for c in try source.contacts() {
            let w = wire(c, groupIDs: membership[c.identifier] ?? [])
            if seen.insert(w.id).inserted { people.append(w) }
        }
        let groupWire = groups.map { GroupWire(id: groupID($0.identifier), name: TextCap.required($0.name, Self.cap, fallback: "Group")) }
        return ModuleSnapshot(collections: [(key: "groups", items: groupWire), (key: "contacts", items: people)])
    }

    func groupID(_ identifier: String) -> String { OpaqueID.make(id, "group", identifier) }

    func labeled(_ xs: [RawLabeled]) -> [LabeledWire] {
        xs.compactMap { x in TextCap.cap(x.value, Self.cap).map { LabeledWire(label: TextCap.cap(x.label, Self.cap), value: $0) } }
            .prefix(Self.maxEntries).map { $0 }
    }

    /// `YYYY-MM-DD`, or `--MM-DD` when the year is unknown; nil when incomplete or invalid.
    static func birthday(_ c: DateComponents?) -> String? {
        guard let c, let m = c.month, let d = c.day, (1...12).contains(m), (1...31).contains(d) else { return nil }
        if let y = c.year, y != NSDateComponentUndefined, (1...9999).contains(y) {
            return String(format: "%04d-%02d-%02d", y, m, d)
        }
        return String(format: "--%02d-%02d", m, d)
    }

    func wire(_ c: RawContact, groupIDs: [String]) -> ContactWire {
        let cap = { (s: String?) in TextCap.cap(s, Self.cap) }
        let addresses = c.addresses.compactMap { a -> AddressWire? in
            let w = AddressWire(label: cap(a.label), street: cap(a.street), city: cap(a.city), region: cap(a.region),
                                postalCode: cap(a.postalCode), country: cap(a.country))
            return [w.street, w.city, w.region, w.postalCode, w.country].allSatisfy({ $0 == nil }) ? nil : w
        }
        return ContactWire(id: OpaqueID.make(id, "contact", c.identifier),
                           kind: c.isOrganization ? "organization" : "person",
                           givenName: cap(c.givenName), middleName: cap(c.middleName), familyName: cap(c.familyName),
                           nickname: cap(c.nickname), organization: cap(c.organization),
                           department: cap(c.department), jobTitle: cap(c.jobTitle),
                           phones: labeled(c.phones), emails: labeled(c.emails),
                           addresses: Array(addresses.prefix(Self.maxEntries)), urls: labeled(c.urls),
                           birthday: Self.birthday(c.birthday),
                           groupIds: Array(Self.unique(groupIDs).prefix(Self.maxGroups)))
    }

    static func unique(_ xs: [String]) -> [String] {
        var seen = Set<String>()
        return xs.filter { seen.insert($0).inserted }
    }
}

// MARK: - Contacts.framework (never exercised by tests)

public struct ContactsFrameworkSource: ContactSource {
    public init() {}

    static let keys: [CNKeyDescriptor] = [
        CNContactTypeKey, CNContactGivenNameKey, CNContactMiddleNameKey, CNContactFamilyNameKey, CNContactNicknameKey,
        CNContactOrganizationNameKey, CNContactDepartmentNameKey, CNContactJobTitleKey, CNContactPhoneNumbersKey,
        CNContactEmailAddressesKey, CNContactPostalAddressesKey, CNContactUrlAddressesKey, CNContactBirthdayKey,
    ].map { $0 as CNKeyDescriptor }

    public func authorization() -> ModuleAuthorization {
        switch CNContactStore.authorizationStatus(for: .contacts) {
        case .authorized: return .authorized
        case .notDetermined: return .notDetermined
        case .restricted: return .restricted
        case .denied: return .denied
        @unknown default: return .denied   // includes `limited` on newer systems: not a full read grant
        }
    }

    public func requestAccess() async -> Bool {
        (try? await CNContactStore().requestAccess(for: .contacts)) ?? false
    }

    static func label(_ raw: String?) -> String? {
        raw.map { CNLabeledValue<NSString>.localizedString(forLabel: $0) }
    }

    public func contacts() throws -> [RawContact] {
        guard authorization() == .authorized else { return [] }
        let store = CNContactStore()
        let request = CNContactFetchRequest(keysToFetch: Self.keys)
        request.unifyResults = true
        var out: [RawContact] = []
        try store.enumerateContacts(with: request) { c, _ in
            out.append(RawContact(
                identifier: c.identifier, isOrganization: c.contactType == .organization,
                givenName: c.givenName, middleName: c.middleName, familyName: c.familyName, nickname: c.nickname,
                organization: c.organizationName, department: c.departmentName, jobTitle: c.jobTitle,
                phones: c.phoneNumbers.map { RawLabeled(label: Self.label($0.label), value: $0.value.stringValue) },
                emails: c.emailAddresses.map { RawLabeled(label: Self.label($0.label), value: $0.value as String) },
                addresses: c.postalAddresses.map {
                    RawAddress(label: Self.label($0.label), street: $0.value.street, city: $0.value.city,
                               region: $0.value.state, postalCode: $0.value.postalCode, country: $0.value.country)
                },
                urls: c.urlAddresses.map { RawLabeled(label: Self.label($0.label), value: $0.value as String) },
                birthday: c.birthday))
        }
        return out
    }

    public func groups() throws -> [RawGroup] {
        guard authorization() == .authorized else { return [] }
        let store = CNContactStore()
        return try store.groups(matching: nil).map { g in
            let members = try store.unifiedContacts(matching: CNContact.predicateForContactsInGroup(withIdentifier: g.identifier),
                                                    keysToFetch: [CNContactIdentifierKey as CNKeyDescriptor])
            return RawGroup(identifier: g.identifier, name: g.name, memberIdentifiers: members.map(\.identifier))
        }
    }
}
