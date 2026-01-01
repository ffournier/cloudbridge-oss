# Maintainer onboarding and offboarding

This complements [GOVERNANCE.md](../../GOVERNANCE.md), which defines the roles and the criteria for moving between them.

## Path

Contributor → Triager → Maintainer (of an area: hub, Android, connector, deployment, documentation) → optionally
release duty. Each step is proposed by a maintainer or the person, and decided by the project lead after asking the
maintainers of the area.

## Permissions at each level

| Level | GitHub role | Can | Cannot |
|---|---|---|---|
| Contributor | none (fork) | Open issues, discussions and pull requests; review | Label, merge |
| Triager | **Triage** | Label, assign, close/reopen issues and PRs, manage Discussions, edit the project board | Push, merge, change settings |
| Maintainer | **Write** (merge via protected branches only) | Approve and merge PRs in their area, create `release/x.y` branches with the project lead | Push to `main`, force-push, change branch protection, access security advisories unless added |
| Maintainer on security duty | Write + added to private security advisories | Triage vulnerability reports, collaborate on private forks for fixes | Publish advisories without the project lead |
| Release duty | Write + access to release procedures; project key custody as defined in [../signing.md](../signing.md) | Tag releases, sign artefacts | Delegate key access informally |
| Project lead | **Admin** | Settings, branch protection, role changes | Bypass reviews on security-sensitive changes |

Admin is limited to the project lead (and a designated backup once there is one). Nobody holds Admin for convenience.

## Onboarding checklist (new maintainer)

- [ ] Two-factor authentication enabled on GitHub (required), preferably with a hardware key or passkey.
- [ ] Commit signing set up (SSH or GPG) and verified on GitHub.
- [ ] Added to `.github/CODEOWNERS` for their area and to the maintainers table in `CONTRIBUTORS.md`.
- [ ] Read: `CONTRIBUTING.md` (review rules), `GOVERNANCE.md`, `docs/threat-model.md`, `docs/sdk/requirements.md`,
      `SECURITY.md`, `docs/release-process.md`.
- [ ] Walked through the security-sensitive paths of their area with an existing maintainer.
- [ ] Knows how to run every test suite with synthetic data only ([../quickstart.md](../quickstart.md)).
- [ ] Agrees never to request, accept or handle real user data (photos, logs with content, tokens) in issues or
      private messages; asks reporters to remove it.
- [ ] Announced in Discussions → Announcements.
- [ ] If this is the project's second maintainer: the project lead re-runs
      `tools/github/bootstrap.sh <owner>/<repo> --apply --strict-two-maintainers`, which turns on "require approval of
      the most recent push" and "include administrators" for `main` (both stay off during the single-maintainer
      period; see [GOVERNANCE.md](../../GOVERNANCE.md)).

## Security responsibilities

- **Two-person review for security-sensitive areas.** A change to the paths listed in `CONTRIBUTING.md` needs a
  technical review and a security review by a maintainer who is not the author. During the single-maintainer period,
  the 72-hour community review window applies instead and is stated in the PR.
- Never weaken a security invariant without a significant-change issue and the project lead's agreement.
- Keep reports private until disclosure; develop fixes in private security advisories.
- Do not paste secrets, tokens or private keys anywhere; report a suspected leak to the project lead immediately so it
  can be revoked.
- Review dependency and workflow changes as security-sensitive (pinned SHAs, minimal permissions).
- Report a lost device or compromised account to the project lead at once; access is suspended until resolved.

## Offboarding

When a maintainer steps down, becomes inactive (six months, after a check-in) or is removed:

- [ ] GitHub role reduced (Write → Triage or none); removed from security advisories and teams.
- [ ] Removed from `.github/CODEOWNERS`; moved to Emeritus in `CONTRIBUTORS.md` (unless removed for a Code of Conduct
      reason, or they ask otherwise).
- [ ] If they had release duty: key custody handed over or the key rotated as in [../signing.md](../signing.md);
      any CI secrets they could see rotated.
- [ ] Open PRs and issues they owned reassigned.
- [ ] Thanked publicly (unless they prefer otherwise).

Removal for a security concern or Code of Conduct violation takes effect immediately; the checklist is completed
afterwards.
