---
title: "Docs: remote access through a VPN (WireGuard and overlay networks)"
labels: ["documentation", "networking", "help wanted", "difficulty: beginner", "priority: medium"]
milestone: "0.5"
area: Networking
difficulty: beginner
---

## Context

The hub must never be exposed to the internet; remote access uses a VPN. Both clients pick the direct LAN path when it
works and the default route otherwise. Users need practical, vendor-neutral guidance.

## Acceptance criteria

- [ ] `docs/networking.md`: how path selection works, what the VPN must route (the hub's LAN address), split
      tunnelling and "allow bypass" on Android, and a plain WireGuard example.
- [ ] Notes for overlay networks that assign their own addresses (pairing with that address, CA name constraints:
      choose names before `init-tls`).
- [ ] An explicit "never" list: port forwarding, public reverse proxies, funnel-style sharing.

## Pointers

- `android/core/network/` (path selection), `bridge/Sources/BridgeCore/NetworkPath.swift`, `DirectRelay.swift`
