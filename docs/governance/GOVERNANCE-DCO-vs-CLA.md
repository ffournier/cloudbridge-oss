# Contribution terms: DCO or CLA

**Recommendation: use the Developer Certificate of Origin (DCO 1.1) with `Signed-off-by` lines. Do not require a
Contributor Licence Agreement.** This is what [CONTRIBUTING.md](../../CONTRIBUTING.md) implements.

## The two options

| | DCO (Developer Certificate of Origin) | CLA (Contributor Licence Agreement) |
|---|---|---|
| What the contributor does | Adds `Signed-off-by: Name <email>` to each commit (`git commit -s`) | Signs a legal agreement once, usually through a web form or bot |
| What it says | "I wrote this, or have the right to submit it under the project's licence" | Grants the project (or a legal entity) a licence, sometimes copyright assignment, often with the right to relicense |
| Licence of contributions | Inbound = outbound: contributions come in under AGPL-3.0-only, like the project | Inbound can be broader than outbound, for example permission to also release under proprietary terms |
| Relicensing later | Needs the agreement of all copyright holders (or removal of their code) | Possible for the CLA holder without asking contributors again |
| Friction for contributors | Very low; one flag per commit | Higher: legal text, employer approval for many people, account linking |
| Tooling | A DCO check on pull requests (GitHub App or a simple CI check) | A CLA bot plus a record of signatures that must be kept |
| Trust signal | Symmetric: everyone, including the founder, is bound by the same licence | Asymmetric: one party keeps rights others do not have; some contributors avoid such projects |
| Typical users | Linux kernel, Git, GitLab, many CNCF projects | Projects with a commercial dual-licence model |

## Why DCO fits CloudBridge

1. **The licence already protects the project.** AGPL-3.0-only requires anyone who distributes CloudBridge, or runs a
   modified hub for others over a network, to share their source. A CLA adds nothing to that protection for users.
2. **Lower barrier for a young community.** The project needs translators, testers and people with different devices.
   A one-flag sign-off keeps their first contribution easy.
3. **Symmetry builds trust.** CloudBridge asks people to trust it with private photos. Contribution terms where the
   founder keeps the same rights as everyone else are consistent with that.
4. **Provenance is still recorded.** Every commit carries a sign-off with a name and contact, which is what matters if
   the origin of code is ever questioned.

## What we give up

- **Dual licensing.** Without a CLA, the project cannot later sell the same code under proprietary terms without the
  agreement of every contributor whose code is included. If such a model is ever wanted, it must be decided **before**
  outside contributions are accepted, and stated openly.
- **Easy relicensing.** Moving to another licence (for example to `AGPL-3.0-or-later`) would need agreement from the
  copyright holders. The licence choice should therefore be final before the first outside contribution.

## Practical rules

- Every commit in a pull request must have a `Signed-off-by` line matching the commit author. A DCO check blocks merging
  otherwise.
- Real names or consistent, identifiable pseudonyms are accepted. Anonymous sign-offs are not.
- Maintainers do not add sign-offs on behalf of contributors. When squashing, the merge commit keeps every contributor's
  `Signed-off-by` (and `Co-authored-by` where relevant).
- Code copied from other projects must be compatible with AGPL-3.0-only, keep its original copyright and licence
  headers, and be mentioned in the pull request.

## Decision record

| Item | Value |
|---|---|
| Decision | DCO 1.1, no CLA |
| Status | Recommended; to be confirmed by the project lead before the repository accepts outside contributions |
| Revisit when | A dual-licence or relicensing need is proposed |
