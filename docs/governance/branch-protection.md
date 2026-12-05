# Branch protection and emergency recovery

`main` is protected by two repository rulesets. Classic branch protection is also still configured. This page says
what each layer enforces, who can bypass it, and the only procedure for an emergency change.

## What protects `main`

| Layer | Enforces | Bypass |
|---|---|---|
| Ruleset **"main: mandatory checks (no bypass)"** | Every required status check passes on an up-to-date branch; signed commits; no force-push; no deletion | **Nobody**, including administrators and the owner |
| Ruleset **"main: pull request and code-owner review"** | Changes arrive through a pull request with one approving review from a code owner | Repository administrators, **only through a pull request** (`bypass_mode: pull_request`) |
| Classic branch protection | The same checks, one code-owner review, signed commits | Kept as a second layer until the rulesets have run for one release cycle |

Required checks: repository hygiene, gitleaks secret scan, DCO sign-off, hub tests (linux/arm64), hub image builds,
Android unit tests, lint and release build, Mac connector build and tests, CodeQL (Python, Java/Kotlin, Swift) and
dependency review. Non-blocking jobs (amd64 hub tests, Android end-to-end paging tests) report but never gate a merge.

## Routine work: no check is ever bypassed

- A failing required check is fixed, never skipped, re-labelled or removed. A flaky test gets an issue and an
  investigation. It is not muted, retried until green or weakened.
- The review bypass exists because the project has one maintainer, who cannot approve their own pull requests. It
  covers the review requirement only, never the checks. It is used only for pull requests whose required checks are
  all green, and the merge is a squash merge, which GitHub signs.
- When a second maintainer joins (see [maintainer onboarding](../community/maintainer-onboarding.md)), maintainer
  pull requests get a real review, and the review bypass becomes an emergency-only path.
- Dependabot updates follow the [dependency policy](dependency-policy.md): only low-risk patch updates auto-merge,
  and only after every required check has passed.

## Emergency recovery (owner only)

Use this only when `main` cannot be repaired through a normal pull request: for example, a required check is broken
by an outside service and a security fix must ship, or the ruleset itself is misconfigured.

1. **Open an issue first**, labelled `security` or `priority: high`. It states the reason, the exact change, and the
   time window. For an undisclosed vulnerability, follow [SECURITY.md](../../SECURITY.md) and keep the details in the
   private advisory.
2. **Change as little as possible, for as short a time as possible.** Prefer setting the affected ruleset's
   enforcement to `evaluate` (rules are logged, not enforced) over deleting it. Never touch the secret-scanning, DCO
   or signature rules for convenience.
3. **Make the change through a pull request** whenever GitHub allows it, so the diff and the checks stay on record.
4. **Restore the ruleset immediately afterwards** and confirm that it is `active` again.
5. **Close the issue with a short record**: what changed, when enforcement was reduced and restored, the merge commit,
   and any follow-up.

Every ruleset change is recorded in the organisation audit log. Reviewing that log is part of the record.

## Changing these rules

Changes that relax a rule follow the decision process in [GOVERNANCE.md](../../GOVERNANCE.md) and are announced in
Discussions before they take effect. Changes that tighten a rule, such as adding a new required check, need only a
pull request.
