<!--
SPDX-FileCopyrightText: 2026 CloudBridge contributors
SPDX-License-Identifier: AGPL-3.0-only
-->

# Labels and triage

How issues and pull requests are labelled, and how triagers keep the tracker useful without discouraging anyone.

## Labels

Each issue normally has **one type**, **one or more areas**, **one difficulty**, and at most one **status**.

| Group | Labels | Meaning |
|---|---|---|
| Type | `bug`, `enhancement`, `documentation`, `translation`, `question`, `module-proposal`, `dependencies` | What kind of work it is |
| Area | `android`, `backend`, `macos`, `ci`, `self-hosting`, `networking`, `foldable`, `accessibility`, `privacy`, `security`, `ai` | Where the work happens. `security` and `privacy` also mean the change needs a security review as well as a technical one (see CONTRIBUTING.md) |
| Difficulty | `difficulty: beginner`, `difficulty: intermediate`, `difficulty: advanced` | How much of the codebase you need to know |
| Entry points | `good first issue`, `help wanted`, `mentorship` | `good first issue`: small and well described. `help wanted`: outside help is especially welcome. `mentorship`: a maintainer has offered to guide the first contributor through it, with review help and pointers. The maintainer who adds `mentorship` names themselves in a comment |
| Status | `status: needs triage`, `status: needs info`, `status: needs design`, `status: blocked`, `status: in progress`, `status: stale` | Where the item stands |
| Priority | `priority: high`, `priority: medium`, `priority: low` | Set by maintainers for the current milestone |
| Resolution | `duplicate`, `invalid`, `wontfix` | Why an item was closed |
| Automation | `automerge: eligible` | Set only by the Dependabot policy workflow (docs/governance/dependency-policy.md) |

## Claiming work

Comment on the issue that you are taking it. A triager sets `status: in progress` and, if you ask, assigns you. If
there is no update for **14 days**, a triager asks whether you are still on it. If there is no reply after another
**7 days**, the issue is free again. Nobody loses credit for work they already shared.

## Response targets

Maintainers aim for a first response to new issues and pull requests within **48 hours**. This is a best-effort
target, not a guarantee.

## Inactive items

- Nothing is closed automatically. There is no stale bot.
- After **60 days** without activity, a triager adds `status: stale` and leaves a friendly comment asking whether the
  item is still relevant.
- A pull request from an outside contributor is never closed only for being inactive. A maintainer first offers to
  finish it, with credit (`Co-authored-by`), or asks the author.
- Duplicates are closed with `duplicate` and a link to the issue that stays open. Any useful detail is copied there.

## Security reports

Vulnerabilities are never triaged in public. If one is reported as an issue, a maintainer hides the details and
points the reporter to private vulnerability reporting on the Security tab (SECURITY.md).
