# How contributions are reviewed

CloudBridge wants contributing to be simple and fast. Routine work is automated, and people review what needs judgment.
This page says what happens to a pull request after you open it.

## 1. Every pull request

Within a minute, the **Contribution assessment** workflow does two things:
- It labels the pull request `risk: low`, `risk: medium` or `risk: high`.
- It posts one status comment, which it keeps up to date. The comment explains the review track and how to fix the
  usual problems, such as a missing DCO sign-off.

The risk class depends only on which paths changed (`tools/maintainer/classify_pr.py`, from the base branch, so a
pull request cannot change its own class):

| Class | What it covers | Who approves |
|---|---|---|
| `risk: low` | Documentation (outside governance), files in the known test source roots, store text | A maintainer, helped by the automated reviews (later possibly the reviewer account, section 3) |
| `risk: medium` | Other source code | A human maintainer, helped by the automated reviews |
| `risk: high` | Security-sensitive code (the CODEOWNERS security section), dependencies, build and toolchain, CI, deployment, licensing, governance, schemas and migrations | A human maintainer. The founder is involved only for security, licensing, governance and architecture decisions |

All required checks apply in every class: tests, lint, CodeQL, secret scanning, DCO and dependency review. No class
skips or weakens a check ([branch protection](branch-protection.md)).

## 2. Independent automated reviews

A maintainer runs `tools/maintainer/ai_review.py` from a timer, on the project's build host. It uses the maintainer's
existing Claude Code and Codex subscriptions: no API keys and no paid services. For each new head commit of an open
pull request, it runs two reviews that are independent of each other:

- **Technical review** (Claude Code): correctness, tests, regressions, style.
- **Security and regression review** (Codex): TLS and pinning, privacy, secrets, network destinations, licences,
  CI patterns, and weakened tests.

The diff is treated as untrusted data. Each model gets it between a random delimiter, in an empty directory, with a
minimal environment, and returns only a verdict: `PASS`, `CONCERNS` or `BLOCK`. Claude Code runs with no tools, no MCP
servers and no user or project settings.

The script is **report-only**. It writes the results and a daily digest on the maintainer's machine. It posts nothing,
approves nothing and merges nothing. Maintainers use the results to review faster.

## 3. Automated approval (not enabled yet)

Approval by a dedicated reviewer account is the next step. It will be enabled only after all of the following are
true. An independent security review of the first design is the source of this list:

1. **Both reviewers are isolated.** They run in a container or as a separate OS user with an empty home that holds
   only their own login. Codex's read-only sandbox can still read the host's files, so it is not enough on its own.
2. **No model free text is posted.** Only the verdict and fixed text appear on the pull request.
3. **The risk class is recomputed immediately before approving,** from the base-branch classifier and the live file
   list. A label is never trusted. Approval also requires a `main` base branch and that the head commit is the one
   that was reviewed.
4. **The merge is pinned to the reviewed commit** (`--match-head-commit`). The `main` ruleset dismisses stale
   approvals on push and requires approval of the most recent push.
5. **Every required check is green,** read reliably across all check-run pages.
6. **CODEOWNERS gives the reviewer account exactly the low-risk paths.** A test keeps them in sync with the
   classifier and disjoint from the security section.

## 4. Safeguards (now, and for the reviewer account)

- **Nobody approves their own work.** GitHub prevents authors from approving their own pull requests, and the
  reviewer account opens no pull requests.
- **The reviewer account has the least privilege needed for its approval to count.**
  - It holds the *Write* role on this repository only.
  - It is not an administrator and is not in any ruleset bypass list.
  - Its fine-grained token is limited to this repository: pull requests read/write, contents read/write (for
    auto-merge), checks read, with a 90-day expiry.
  - It owns only the low-risk paths in CODEOWNERS. Its approval therefore cannot satisfy review on security,
    dependency, CI, licensing or governance paths.
- **No contributor gets bypass rights.** Mandatory checks have no bypass at all ([branch protection](branch-protection.md)).
- **Dependabot** follows its own fail-closed workflow ([dependency policy](dependency-policy.md)).
- **Every automated action is public:** labels, comments, reviews and merges appear on the pull request.

### Why a separate reviewer account (feasibility)

| Option | Approval counts for "1 approving review" | Can be a code owner | Least privilege | Verdict |
|---|---|---|---|---|
| A maintainer's own account | yes | yes | no (admin) | Rejected: automation must never act as a person |
| `github-actions[bot]` approving | only if the repository allows Actions to approve | no | no (any workflow could approve) | Rejected |
| GitHub App | yes | **no** (CODEOWNERS accepts users and teams only) | good | Not enough for code-owner review |
| Machine user in a `reviewers` team | yes | yes, through the team | good with a fine-grained token | **Chosen** |

GitHub's terms allow one free machine account per person, for automation.

## 5. Escalation and reporting

The founder is asked only about critical architectural, security, licensing and governance decisions. Everything else
appears in a daily digest written by `ai_review.py`: each pull request with its head commit, its risk, the review
verdicts, and who needs to look.

## 6. Becoming a maintainer

Regular contributors are invited to review in their area, and then to become area maintainers (for example, Android).
Maintainers join the `maintainers` team and co-own their area in CODEOWNERS. See
[maintainer onboarding](../community/maintainer-onboarding.md) and [GOVERNANCE.md](../../GOVERNANCE.md).
