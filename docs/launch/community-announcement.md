<!-- Posted only with the project owner's approval. -->

# CloudBridge 0.4.1, a self-hosted bridge between Apple Photos and Android, is now open source

Many of us keep years of photos in Apple Photos on a Mac and carry an Android phone. If you would rather not move
your library to another cloud service, browsing it from Android has meant workarounds; CloudBridge is a self-hosted
option built for exactly this.

CloudBridge takes a different route. A small connector on your Mac reads the library through Apple's documented
PhotoKit framework. A hub you run in Docker on your own Linux machine keeps an index, thumbnails and caches. The
Android app talks only to that hub, over HTTPS pinned to a private certificate authority your hub creates. There is no
Apple ID on the phone, CloudBridge adds no cloud service (remote access uses your own VPN), and there is no telemetry.

## What 0.4.1 does

- Browse your Apple Photos library on Android: albums, folders, smart albums, timeline, search by camera, place (with
  optional offline place data), album or year, Live Photos and video. Layouts are designed for foldables and large screens.
- Back up your phone's camera roll into Apple Photos, with resumable, hash-verified uploads.
- Edit photos and trim videos on the phone and save the result as a new file; your library is never modified.
- Keep hidden photos hidden: hidden items are never indexed, and the hub stops serving photos if it cannot confirm
  the hidden set.
- Optionally open the Hidden album with a strong biometric, with nothing stored on the hub or phone.
- Optionally view Calendar, Contacts and Reminders, read-only.

## What it does not do

- It does not write to your Apple Photos library beyond importing your own backups into an album named "CloudBridge
  Imports", which the connector creates.
- The Mac must be on to fetch photos the hub has not cached, to import backups and to confirm the hidden set.
- It is not an iCloud client and does not use iCloud.com.
- Drive, Notes and Mail are not implemented (see the public roadmap).
- amd64 hubs are not yet verified on native hardware (under QEMU emulation 647 of 653 hub tests pass; the other 6 are
  latency benchmarks and heartbeat-window tests that the ~15x slower emulation exceeds); please report results from real amd64 hosts.

This is a **Public Beta**. It has been tested mainly by its author on a small set of devices, so expect rough edges.

## Get involved

- Source, install guide and threat model: `https://github.com/ft-dev-org/cloudbridge-oss`
- Questions and ideas: GitHub Discussions.
- Good first issues: translations, documentation, accessibility, testing on your own hardware.
- Security reports: privately through the repository's Security tab.

CloudBridge is licensed under AGPL-3.0-only. "CloudBridge" is a working name and may change before 1.0. CloudBridge is
not affiliated with or endorsed by Apple or Google. Apple, Apple Photos, iCloud, Mac and macOS are trademarks of Apple
Inc.; Android is a trademark of Google LLC.
