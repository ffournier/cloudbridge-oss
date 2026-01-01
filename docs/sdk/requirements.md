# Permissions and privacy requirements for modules

A module is merged only when it meets every item below. Reviewers use this list; the security review covers the items
marked (S).

## Apple data and permissions

- [ ] Uses only documented, public Apple frameworks. No private APIs, no reading of app databases, no Apple credentials
      (passwords, app-specific passwords, tokens). (S)
- [ ] Read-only toward Apple data. Declares only read actions; write verbs cannot be registered. (S)
- [ ] Requests the macOS permission (TCC) only after the user opts in on the Mac, with a clear Info.plist usage
      description that says nothing is changed.
- [ ] Off by default on the hub (an `is_enabled` switch) when it handles personal data, and needs the local opt-in on
      the Mac. The hub cannot enable it remotely. (S)
- [ ] Opting out or disabling clears the hub copy (tables emptied, task content deleted).

## Data minimisation

- [ ] Syncs the minimum needed for the screens it ships. Sensitive fields (notes, attachments, photos of people) are
      excluded or separately opt-in.
- [ ] Apple identifiers never leave the Mac; only opaque ids. (S)
- [ ] Bounded: size limits on every field and request, and a storage limit on the hub.
- [ ] Nothing derived from hidden photos, locked notes or private calendars is exported. (S)

## Hub storage and purge

- [ ] Tables are named `<id>_*` and created by the module's migration only.
- [ ] Asset ids only in `asset_id` / `<name>_asset_id` columns, never in JSON or other columns. (S)
- [ ] Every such table has INSERT and UPDATE tombstone triggers and a `PurgeHook`; `tests/test_invariants.py` passes. (S)
- [ ] Routes deriving anything from photos are `visual` (behind the `423` gate) and use `get_asset` / `not_tombstoned`. (S)

## Logging, network and telemetry

- [ ] No content in logs, metrics or error messages: audit lines carry module id, action and status only. (S)
- [ ] No outbound network access from any layer except to the hub; no third-party services or SDKs. (S)

## Android

- [ ] Uses the pinned client through `:core:modulekit`; no other HTTP client or trust manager. (S)
- [ ] Module content in memory only, unless a reviewed design adds persistence with purge on unpair and revocation.
- [ ] Accessible (labels, font scaling) and adaptive (folded, unfolded, tablet).

## Documentation

- [ ] `docs/modules.md` status table, the API reference, and the threat model updated when new data is handled.
- [ ] Tests described in [test-kit.md](test-kit.md) present for all three layers.
