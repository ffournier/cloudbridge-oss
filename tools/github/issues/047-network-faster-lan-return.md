---
title: "Networking: return to the direct LAN path faster without a network-change event"
labels: ["android", "networking", "difficulty: advanced", "priority: low"]
milestone: "0.5"
area: Networking
difficulty: advanced
---

## Context

When the phone is on the VPN path and the LAN becomes reachable again without a connectivity event, returning to the
direct path can take up to 5 minutes.

## Acceptance criteria

- [ ] A cheaper re-probe strategy (for example on app foreground and on Wi-Fi SSID/BSSID change where permitted)
      shortens the return without increasing battery use noticeably.
- [ ] Leaving the direct path still requires two failed probes; returning still waits at least 60 s unless the network
      changes.
- [ ] Pinning and certificate checks unchanged; unit tests with fakes for the policy.

## Pointers

- `android/core/network/` (`PathPolicy`, `HubPathSelector`, `PinnedHealthProber`)
