# Threat model and security invariants

This document states what CloudBridge protects, against whom, which properties the code must always keep (the
invariants), how each one is enforced and tested, and what remains possible. Contributions must keep every invariant;
a change that weakens one is a security bug.

## System and trust boundaries

```
 untrusted: LAN, VPN, foreign Wi-Fi                         trusted: hub host OS, Mac user session, Apple frameworks
 ┌───────────────┐        TLS, pinned CA        ┌────────────────────┐        TLS, pinned CA       ┌───────────────┐
 │ Android app   │ ───────────────────────────► │ Hub container      │ ◄────────────────────────── │ Mac connector │
 │ (other apps   │                              │ (data volume on    │                             │ (other local  │
 │  untrusted)   │                              │  the hub host)     │                             │  processes    │
 └───────────────┘                              └────────────────────┘                             │  untrusted)   │
                                                                                                    └───────────────┘
```

- **Trusted:** the hub host's operating system and its administrator, the macOS user session that runs the
  connector, Apple's documented frameworks, the phone's Android Keystore.
- **Untrusted:** every network between the components (home LAN, VPN, any other Wi-Fi), other apps on the phone,
  other processes on the Mac, anything that answers on the hub's address without the pinned certificate.

## Assets

| Id | Asset | Why it matters |
|---|---|---|
| A1 | Photo and video content, thumbnails, previews, metadata (dates, camera, file names, locations) | Private by nature; locations reveal movements |
| A2 | Which photos are hidden, and their content | The user chose to hide them from casual viewing |
| A3 | Client tokens and the phone's step-up key | Grant access to A1 and the ability to relax A2's policy |
| A4 | The installation CA's private key | Could mint a certificate for the hub's address |
| A5 | Backups in transit and in the hub's queue | Phone photos not yet in the library |
| A6 | Integrity of the Apple Photos library | CloudBridge must never damage or alter it |

## Adversaries

| Id | Adversary | Capability assumed |
|---|---|---|
| T1 | Network attacker (home LAN, VPN path, café or hotel Wi-Fi) | Observe, block, redirect and answer traffic; run a server on the hub's address |
| T2 | Other app on the phone | Ordinary app permissions; can send intents to exported components |
| T3 | Someone holding the phone | Locked or briefly unlocked device |
| T4 | Other process on the Mac | Same user or another user; can connect to loopback ports |
| T5 | A revoked or lost client | Holds an old token |
| T6 | Someone with a copy of the hub's database or data volume | Offline access to the files |
| T7 | Supply-chain attacker | Tampered dependency or build tool |

## Security invariants

Each invariant names where it is enforced and which automated tests cover it.

**I1. The serving and sync path only reads the library and imports new items.** No Apple ID or password is requested
or stored, no private Apple API is used, and the Photos database is never accessed directly; everything goes through
PhotoKit. The serving and sync path never deletes, hides, unhides or modifies existing photos; its only write is the
import of a hash-verified backup, confirmed by fetching the new asset again. Separately, the connector contains opt-in
developer commands (`cloudbridge-connector privacy-test …`) that create and hide only synthetic test assets in a
dedicated test album and never touch other items.
*Enforced in:* `bridge/Sources/BridgeCore` (PhotoKit only), API contract (no write-back routes exist).

**I2. Hidden photos are never served by ordinary routes, under any policy.**
- The connector never indexes or serves hidden assets.
- The hub turns every hidden id into a tombstone and, in the same transaction, deletes the asset, its album
  memberships, thumbnail, cached files, tasks and module rows. SQLite triggers refuse to re-insert a tombstoned id,
  even from an older hub version. Direct requests answer `404`.
- The phone applies the revocation feed and every `404` by deleting database rows, image-cache entries and viewer
  state.
*Tests:* `hub/tests/test_visibility.py`, `hub/tests/test_invariants.py`, Android `RevocationPurgeTest`,
`MediaPurgeRaceTest`, `PhotosVisibilityTest`.

**I3. Deny by default.** On every hub start and after any database restore the hidden-set confirmation is cleared.
While the confirmation is missing or older than the policy window, every route that returns anything derived from a
photo answers `423`, and the phone renders no cached photo data. Backup uploads are never blocked.
*Tests:* `hub/tests/test_visibility.py`, Android `VisibilityExpiryTest`.

**I4. Relaxing protection requires the user's biometric confirmation.** Tightening the policy is always allowed.
Relaxing it requires an ECDSA signature over a single-use hub nonce, made by a non-exportable Keystore key that
requires user authentication for each use and was registered at pairing. A relaxation clears the confirmation, so
access resumes only after a fresh complete sweep. Policy changes are audited by name only.
*Tests:* `hub/tests/test_visibility.py`, Android `PairingStepUpTest`, `StepUpKeyRingTest`,
`VisibilityPolicyChangerTest`.

**I5. Every place that stores an asset id or asset-derived data is purged on hide.** Each table column named
`asset_id`, `*_asset_id` or `cover_id` must have INSERT and UPDATE tombstone triggers and a purge path. After a hide,
the id must not remain in any text column of any table. A failing or misbehaving module purge hook never blocks
hiding: the core purge still happens and the hook is retried until its rows are verifiably gone.
*Tests:* `hub/tests/test_invariants.py` (schema introspection plus behavioural checks), `hub/tests/test_platform_hooks.py`.

**I6. New photo routes fail closed.** Module device routes are behind the visibility gate unless a module explicitly
declares `visual=False`, and asset ids may appear in module data only in covered columns, never inside payloads.
*Tests:* `hub/tests/test_platform_hooks.py`.

**I7. Transport trust is pinned and narrow.**
- TLS 1.2 or 1.3 only; no plaintext listener; cleartext is disabled in the Android network security configuration.
- Each installation has its own CA with critical name constraints limited to the hub's configured addresses and
  `127.0.0.1`. Its key lives outside the data volume and is never mounted into the running hub.
- Clients use the pinned CA as their only trust anchor and check the hub's address in the certificate on every path,
  including the macOS loopback relay.
*Tests:* `hub/tests/test_tls.py`, Android `CaPinningTest`, `HubPathSelectorTest`, Mac `TrustEvaluationTests`.

**I8. Pairing cannot be hijacked silently.** Codes are single-use, valid 120 s, compared in constant time and
rate-limited per IP and globally. The client accepts the downloaded CA only if it matches the fingerprint in the
pairing link and validates the TLS chain of that same connection. The user confirms the address and types part of
the fingerprint. Addresses outside private, loopback, link-local and carrier-grade NAT ranges need an explicit
override.
*Tests:* `hub/tests/test_auth.py`, Android `PairingUriParserTest`, `HostClassifierAndLimitsTest`, `PairingGateTest`,
`PairingDoubleSubmitTest`, `QrDecodeTest`.

**I9. Tokens are strong, stored safely and revocable.** 32 random bytes; the hub stores only SHA-256. On Android the
token is encrypted with a non-exportable Keystore AES-GCM key and Android backup and device transfer are disabled; on
the Mac it lives in the Keychain. Tokens are never sent to unauthenticated endpoints. Revocation takes effect on the
next request and also cancels the client's pending uploads, imports and tasks.
*Tests:* `hub/tests/test_auth.py`, `hub/tests/test_security.py`, Android `SecurityTest`.

**I10. No exposure beyond the LAN.** Run outside a container, the hub refuses public and wildcard listen addresses.
In Docker the hub listens on all addresses of its own container namespace, so exposure is decided by the host publish
address: `deploy/compose.yaml` publishes only the configured private LAN address (`CB_LAN_IP`), and
`deploy/check-host.sh --preflight` and `doctor` check it. A plain `docker run -p` of the image publishes on all host
interfaces; use the compose file. The Mac connector opens no network port: its relay listens on loopback only,
accepts only loopback IP peers, and connects only to the configured hub address.
*Tests:* Mac `NetworkPathTests`.

**I11. Logs carry no personal data.** Hub and connector logs contain no file names, locations, EXIF data or tokens.
Hub audit lines use an allow-list of keys.
*Tests:* `hub/tests/test_auth.py` (audit-log field check).

**I12. Backups are verified end to end.** Each chunk and the whole file are SHA-256 verified; uploads are idempotent
on the hash; the hub deletes its copy only after the import is confirmed.
*Tests:* `hub/tests/test_uploads.py`, Android `UploadEngineTest`, `InitialBackupTest`.

**I13. Inputs and resources are bounded.** Per-route body limits, identifier validation, rate limits per IP and per
client, a free-disk floor, a connection cap and idle timeout on the macOS relay, and container limits on memory (no
swap), CPU and processes.
*Tests:* `hub/tests/test_security.py`, `hub/tests/test_review_fixes.py`, Android `HostClassifierAndLimitsTest`,
`FetchLeakTest`, Mac `NetworkPathTests`.

**I14. The hub runs with least privilege and pinned dependencies.** Read-only root file system, all capabilities
dropped, `no-new-privileges`, non-root user; every Python dependency pinned by version and hash and installed without
resolution; no telemetry (the OpenTelemetry API that FastAPI depends on is the no-op API, and its SDK is disabled).

## Threats and mitigations

| Threat | Adversary | Mitigation (invariants) |
|---|---|---|
| Impersonate the hub, intercept tokens or photos | T1 | Pinned name-constrained CA, address check on every path (I7); pairing verification (I8) |
| Steal a pairing code | T1 | 120 s single use, rate limits, fingerprint confirmation (I8) |
| Read photos through a hidden-but-not-yet-detected window | T1–T3 | Disclosed window, strict default, deny by default (I2, I3) |
| Relax the policy on someone else's phone | T3 | Biometric-bound step-up signature (I4) |
| Use an old token | T5 | Immediate revocation (I9) |
| Read photos from a hub database copy | T6 | Tombstoned data is deleted with `secure_delete`; the remaining index and caches are plaintext on the hub host, see residual risks |
| Abuse the Mac relay from another process | T4 | Loopback-only, single upstream, TLS end to end; grants nothing a local process could not do directly (I10) |
| Crash or exhaust the hub | T1, T5 | Bounds and rate limits (I13) |
| Send intents to the app | T2 | The only exported components are the launcher activity (its single extra is validated against a fixed set) and WorkManager components protected by system permissions |
| Tamper with dependencies | T7 | Hash-pinned Python wheels, pinned Gradle wrapper with checksum, base image pinned by digest (I14) |

## Residual risks

- **Detection window.** A photo hidden on another Apple device stays visible until the Mac reports the change: at most
  the policy window (15 minutes by default). This is disclosed in the app.
- **The hub host is trusted.** Anyone who controls the hub host or its data volume can read the index, thumbnails and
  cached previews and originals. Use full-disk encryption and restrict access to the host.
- **Deleted is not erased on flash.** SQLite `secure_delete` and file deletion do not defeat wear-levelling on SSDs or
  phone storage; device and disk encryption are the backstop. Decoded images in the phone's memory are released to the
  garbage collector, not zeroed.
- **Direct-path probe on foreign networks.** On any Wi-Fi, both clients try a TLS connection to the hub's LAN
  address. No token or request is sent and a foreign host fails the certificate check, but an observer learns that a
  connection to that address was attempted.
- **Clock rollback on the phone.** Offline expiry uses monotonic time within a boot and a persisted high-water mark
  across reboots; a rollback of up to about one minute plus a five-minute tolerance is possible before the first
  evaluation after a reboot.
- **VPNs without bypass.** If the phone's VPN does not allow per-socket bypass, traffic stays on the VPN at home.
- **Hidden album.** The optional Hidden album ([api-reference.md](api-reference.md#5a-hidden-album)) is off by default on the hub and on
  the Mac. It is a separate surface with its own review and is not detailed in this document; nothing in it relaxes
  invariants I2 and I3 for the ordinary routes.

## Out of scope

- Compromise of the Mac user account, the Apple account, or Apple's own sync between devices.
- An attacker with full control of an unlocked phone or a logged-in Mac.
- The security of the VPN used for remote access.

## Reporting

See [SECURITY.md](../SECURITY.md).
