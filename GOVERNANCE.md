# Governance

CloudBridge is a young, founder-led project. This document says who decides what, how to gain more responsibility,
and the extra rules for security-sensitive changes. It will be revisited when the project has several active
maintainers.

## Roles

| Role | Who | Can do |
|---|---|---|
| **Contributor** | Anyone who opens an issue, a discussion or a pull request | Propose changes, review and comment |
| **Triager** | Contributors trusted with the issue tracker | Label, deduplicate and close issues; move items on the project board; request information; mark `good first issue` |
| **Maintainer** | Triagers trusted with an area of the code (hub, Android, connector, deployment, documentation) | Review and merge pull requests in their area; cut releases when delegated; listed in `.github/CODEOWNERS` |
| **Project lead** | The founder (Francesco Tripepi, [@francescotripepi](https://github.com/francescotripepi), see [AUTHORS.md](AUTHORS.md)) | Final say on scope, architecture, security policy and releases; appoints and removes triagers and maintainers |

The project lead acts as a "benevolent dictator for life" (BDFL) during the early phase. The goal is to share that
responsibility as soon as there are maintainers who can carry it.

## Path to maintainer

**Contributor → Triager.** Any of the following, over at least two months:
- several useful issue reports or reviews, including reproductions with synthetic data;
- consistent, respectful participation in line with the [Code of Conduct](CODE_OF_CONDUCT.md);
- willingness to spend a little time each week on triage.

**Triager → Maintainer** of an area. All of the following:
- a track record of merged, tested pull requests in that area (as a guide, at least five non-trivial ones);
- reviews that caught real problems, and an understanding of the [threat model](docs/threat-model.md) for that area;
- two-factor authentication on GitHub and signed commits;
- agreement to the review rules below, including never approving their own pull requests.

Nominations are made by any maintainer or by the person themselves in a private message to the project lead. The
project lead decides, after asking existing maintainers of that area. Roles are recorded in
[CONTRIBUTORS.md](CONTRIBUTORS.md) and `.github/CODEOWNERS`.

**Stepping down and inactivity.** Anyone can step down at any time. A triager or maintainer who has been inactive for
six months is moved to emeritus status after a friendly check-in; they can return by asking. Access may be removed at
once for Code of Conduct violations or a security concern (for example a compromised account).

## How decisions are made

1. **Everyday changes** (bug fixes, tests, documentation, small features inside an existing module): lazy consensus on
   the pull request. If a maintainer of the area approves and nobody objects with a reason, it can be merged.
2. **Significant changes** (new module, new dependency, contract change in `/api/v1`, new configuration that affects
   exposure, change to the release or security process): an issue or a *Module proposal* first, open for comments for
   at least seven days. Maintainers try to reach consensus; if they cannot, the project lead decides and writes down
   why in the issue.
3. **Scope.** CloudBridge stays self-hosted, uses only documented Apple frameworks, never requires Apple credentials,
   and sends nothing to third parties. Proposals that conflict with this are declined, however useful they are.
4. **Appeals.** Anyone can ask the project lead to reconsider a decision by replying in the original issue with new
   information. The project lead's answer is final for that release cycle.

## Security-sensitive merge rules

The paths listed under *Review rules* in [CONTRIBUTING.md](CONTRIBUTING.md) are security-sensitive. For them:

- **Two reviews:** a technical review by a maintainer of the area, and a security review by a maintainer who is not the
  author. One person may do both only when they are not the author and the project has fewer than two maintainers.
- **Single-maintainer period:** a security-sensitive pull request by the only maintainer stays open for at least 72
  hours, is labelled `security`, and its description lists the invariants it affects.
- **Branch protection follows the number of maintainers.** `tools/github/bootstrap.sh` protects `main` with one
  approving review, code-owner review and every required check. While there is a single maintainer it leaves
  "require approval of the most recent push" and "include administrators" off, because a lone maintainer could
  otherwise never merge. Once a second maintainer is onboarded, the project lead re-runs it with
  `--strict-two-maintainers` to turn both on.
- **No weakening without a proposal.** Changes that relax a security invariant (for example the visibility gate, the
  CA name constraints, the biometric-only Hidden album key, the write-back block, or "no content in logs") need a
  significant-change issue first and the project lead's explicit agreement in that issue.
- **Embargoed fixes** for reported vulnerabilities are developed in a private GitHub security advisory and merged at
  disclosure time, following [SECURITY.md](SECURITY.md).
- **Release artefacts** are built and signed only by maintainers holding release duty, as described in
  [docs/release-process.md](docs/release-process.md).

## Changes to this document

Changes to governance follow the significant-change process and need the project lead's approval.
