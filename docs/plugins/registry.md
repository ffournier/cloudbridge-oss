# Community module registry: architecture proposal

> **Status: proposal. Not implemented and not part of 0.4.1.** Nothing in CloudBridge downloads, installs or runs
> third-party modules today. Modules are added to the repository through reviewed pull requests. This document exists
> to collect feedback (Discussions → Module proposals) before any work starts.

## Goals and non-goals

Goals:
- Let the community publish modules that live outside the main repository, with a clear trust level.
- Let users see what a module accesses before enabling it, and enable it on their own hub and Mac only.
- Keep the core guarantees: documented Apple frameworks only, no Apple credentials, no telemetry, no content in logs,
  deny by default.

Non-goals:
- No automatic installation or updates of code.
- No remote code execution: a hub, app or connector never fetches and runs code that has not been reviewed and built
  by the user or shipped in a signed CloudBridge release.
- No central server operated by the project that hubs must contact. The registry is static data.

## Components

```mermaid
flowchart LR
  REPO["Registry repository<br/>(separate Git repo,<br/>static signed manifests)"]
  SRC["Module source repos<br/>(authors)"]
  REV["Reviewers<br/>(community / verified)"]
  USER["Hub operator"]
  HUB["Hub"]
  MAC["Mac connector"]
  APP["Android app"]
  SRC -- "pull request adds manifest" --> REPO
  REV -- "review + signature" --> REPO
  USER -- "reads, verifies signature,<br/>builds from source" --> REPO
  USER -- "enables module locally" --> HUB
  USER -- "opts in locally" --> MAC
  HUB -- "status: modules" --> APP
```

1. **Registry repository** (separate from the main repository): one manifest per module version, plus detached
   signatures. Changes arrive as pull requests and follow a review process like the main repository's.
2. **Module source**: lives in the author's repository under a licence compatible with AGPL-3.0-only (modules run inside
   the hub process and the apps, so they form a combined work).
3. **Tooling** (future): a CLI that verifies a manifest's signature, shows its permissions, and checks out and builds
   the pinned source commit for the hub, connector and app. The user decides; the tool never enables anything itself.

## Manifest (draft)

```yaml
schema: cloudbridge-module-manifest/1
id: drive                     # [a-z]{2,16}, unique in the registry, never "photos"
version: 0.1.0                # SemVer of the module
api: ">=1.0 <2.0"             # compatible /api/v1 range, plus required api_features
requires_features: [tasks_v1]
layers:
  hub:       {source: "https://example.com/author/cb-drive", commit: "<40-hex>", path: hub/}
  connector: {source: "https://example.com/author/cb-drive", commit: "<40-hex>", path: bridge/}
  android:   {source: "https://example.com/author/cb-drive", commit: "<40-hex>", path: android/}
permissions:
  macos: [files.user-selected-folder]      # TCC / entitlement-style declarations
  data: [file-names, file-metadata, file-content-on-demand]
  hub_tables: [drive_items, drive_cache]
  asset_ids: false
  network: hub-only
licence: AGPL-3.0-only
review:
  tier: community             # community | verified
  reviewers: ["<handle>"]
  date: "<YYYY-MM-DD>"
signatures:
  - key: "<reviewer or registry key fingerprint>"
    sig: "<detached signature over the canonical manifest>"
```

## Review tiers

| Tier | Meaning | Requirements |
|---|---|---|
| **Community** | Listed; the manifest is signed by the registry maintainers to attest it was not tampered with. The code was **not** audited | Manifest complete, licence compatible, builds, tests pass in CI, declared permissions match a quick scan |
| **Verified** | A reviewed commit of the module meets [../sdk/requirements.md](../sdk/requirements.md) | Two reviewers including one security reviewer, synthetic test run on all layers, invariant tests pass, signed by the reviewers |

Any new commit needs a new review; tiers attach to a commit, not to an author.

## Discovery and enablement (how it would work)

1. The operator reads the registry (a static checkout) and verifies signatures against published keys
   (see [../signing.md](../signing.md) for key custody of project keys).
2. The operator builds the hub image, the connector and the app **from source** with the module included, using the
   pinned commits. There is no runtime plugin loading in the hub or the apps; a module is compiled in.
3. On the hub, the module is off until the operator enables it (as `CB_MODULES_ENABLED` does today).
4. On the Mac, the user opts in; macOS shows its own permission prompt.
5. On the phone, the app shows the module only when the hub reports it available, with a one-time screen listing the
   declared permissions and data.

## Security model

- **No unreviewed code execution:** nothing is fetched at runtime. Builds use pinned commits; manifests are signed.
- **Signatures:** detached signatures over a canonical manifest; keys published in the registry and rotated as in the
  project's signing policy. A compromised key is revoked by a signed revocation entry.
- **Permissions:** declared in the manifest, checked by reviewers, shown to the user; the hub enforces table naming,
  read-only actions, the visibility gate and purge-hook rules at registration, as it does for built-in modules.
- **Isolation:** modules share the hub process today. A registry would need either stronger in-process guards or
  out-of-process modules (a sidecar with a narrow socket API, like the experimental AI sidecar). This is the largest open
  design question.
- **Kill switch:** the operator can disable any module on the hub or Mac; disabling clears its hub data.

## Open questions

- In-process versus sidecar modules on the hub.
- How the Android app would include community modules without users building their own APK (dynamic feature modules
  are tied to app stores; a single "modules" build flavour may be simpler).
- Governance of the registry repository and reviewer selection.
- Whether verified modules should eventually move into the main repository instead.

Feedback: GitHub Discussions → Module proposals.
