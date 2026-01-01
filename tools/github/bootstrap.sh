#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# Bootstrap the public GitHub repository's settings, labels, milestones, issues, Discussions and Project board.
#
#   tools/github/bootstrap.sh <owner>/<repo>            # DRY RUN (default): prints every action, changes nothing
#   tools/github/bootstrap.sh <owner>/<repo> --apply    # performs the actions with the GitHub CLI (gh)
#
# Options (apply mode only matters for these):
#   --skip-issues              do not create issues
#   --skip-project             do not create the Project board
#   --strict-two-maintainers   protect main with "approval after the last push" and "include administrators"; use it
#                              only once at least two maintainers can review each other (see GOVERNANCE.md)
#
# Requirements for --apply: gh >= 2.40, authenticated (`gh auth status`) as a repository admin, with the `project`
# scope for the board (`gh auth refresh -s project`), and a .github/CODEOWNERS with real handles (no OWNER_TODO).
# The script never deletes anything, never pushes code and never changes repositories other than the one given.
# Re-running it is safe: existing labels are updated, existing milestones and issues with the same title are skipped.
#
# Placeholders only: this file contains no real organisation or user names.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
APPLY=0
SKIP_ISSUES=0
SKIP_PROJECT=0
STRICT_TWO_MAINTAINERS=0
REPO=""

usage() { sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

for arg in "$@"; do
  case "$arg" in
    --apply) APPLY=1 ;;
    --skip-issues) SKIP_ISSUES=1 ;;
    --skip-project) SKIP_PROJECT=1 ;;
    --strict-two-maintainers) STRICT_TWO_MAINTAINERS=1 ;;
    -h|--help) usage ;;
    -*) echo "unknown option: $arg" >&2; usage ;;
    *) [ -z "$REPO" ] || { echo "only one repository argument is allowed" >&2; exit 2; }; REPO="$arg" ;;
  esac
done

[ -n "$REPO" ] || { echo "error: an explicit <owner>/<repo> argument is required" >&2; usage; }
[[ "$REPO" =~ ^[A-Za-z0-9-]+/[A-Za-z0-9._-]+$ ]] || { echo "error: '$REPO' is not <owner>/<repo>" >&2; exit 2; }
case "$REPO" in
  *OWNER_TODO*|*REPO_TODO*|example/*) [ "$APPLY" -eq 0 ] || { echo "error: replace the placeholder repository" >&2; exit 2; } ;;
esac
OWNER="${REPO%%/*}"

# Code-owner reviews are required on main and develop: with placeholder owners nobody could approve a pull request.
CODEOWNERS_FILE="$ROOT/.github/CODEOWNERS"
if [ ! -f "$CODEOWNERS_FILE" ] || grep -q 'OWNER_TODO' "$CODEOWNERS_FILE"; then
  if [ "$APPLY" -eq 1 ]; then
    echo "error: replace every @OWNER_TODO in .github/CODEOWNERS with real maintainer handles before --apply" >&2
    exit 2
  fi
  echo "# NOTE: .github/CODEOWNERS is missing or still contains OWNER_TODO; --apply will refuse to run until it is fixed"
fi

if [ "$APPLY" -eq 1 ]; then
  command -v gh >/dev/null || { echo "error: gh (GitHub CLI) not found" >&2; exit 2; }
  gh auth status >/dev/null 2>&1 || { echo "error: gh is not authenticated" >&2; exit 2; }
  echo "APPLY mode: changing settings of $REPO"
  printf 'Type the repository name (%s) to confirm: ' "$REPO"
  read -r confirm
  [ "$confirm" = "$REPO" ] || { echo "aborted"; exit 1; }
else
  echo "DRY RUN for $REPO: nothing will be changed. Re-run with --apply to perform these actions."
fi

# run CMD...: print the command; execute it only in apply mode.
run() {
  printf '+'; printf ' %q' "$@"; printf '\n'
  if [ "$APPLY" -eq 1 ]; then "$@"; fi
}
# run_json JSON CMD...: same, feeding JSON on stdin.
run_json() {
  local json="$1"; shift
  printf '+'; printf ' %q' "$@"; printf ' <<JSON\n%s\nJSON\n' "$json"
  if [ "$APPLY" -eq 1 ]; then printf '%s' "$json" | "$@"; fi
}
section() { printf '\n== %s\n' "$1"; }

# ----------------------------------------------------------------------------------------------------------------------
section "Repository features and security settings"
run gh repo edit "$REPO" --enable-discussions --enable-issues --enable-projects \
  --enable-wiki=false --delete-branch-on-merge --enable-squash-merge --enable-rebase-merge --enable-merge-commit=false
run_json '{"security_and_analysis":{"secret_scanning":{"status":"enabled"},"secret_scanning_push_protection":{"status":"enabled"}}}' \
  gh api -X PATCH "repos/$REPO" --input -
run gh api -X PUT "repos/$REPO/private-vulnerability-reporting"
run gh api -X PUT "repos/$REPO/vulnerability-alerts"
run gh api -X PUT "repos/$REPO/automated-security-fixes"

# ----------------------------------------------------------------------------------------------------------------------
section "Branch protection: main (protected), develop"
# Status check names are the job names in .github/workflows/ci.yml and codeql.yml. The native amd64 hub jobs are not
# required until amd64 is confirmed on real hardware (see the issue "CI: confirm the hub on native linux/amd64").
#
# Single founding maintainer (default): one approving review and every required check, but
#   - require_last_push_approval=false: otherwise nobody may approve a pull request whose last push was their own, so a
#     lone maintainer could never merge an outside contribution after pushing a fix-up to it;
#   - enforce_admins=false: the only admin can still merge their own pull request once the checks pass (GitHub does not
#     let authors approve their own pull requests).
# Once a second maintainer exists, re-run with --strict-two-maintainers to turn both on (GOVERNANCE.md,
# docs/community/maintainer-onboarding.md).
if [ "$STRICT_TWO_MAINTAINERS" -eq 1 ]; then
  ENFORCE_ADMINS=true
  LAST_PUSH_APPROVAL=true
  echo "# --strict-two-maintainers: enforce_admins=true, require_last_push_approval=true"
else
  ENFORCE_ADMINS=false
  LAST_PUSH_APPROVAL=false
  echo "# single-maintainer protection: enforce_admins=false, require_last_push_approval=false" \
       "(re-run with --strict-two-maintainers once a second maintainer exists)"
fi
MAIN_PROTECTION='{
  "required_status_checks": {"strict": true, "contexts": [
    "Repository hygiene (secrets, binaries, image metadata, SPDX)",
    "Secret scan (gitleaks, full history)",
    "DCO sign-off",
    "Hub (Python, linux/arm64)",
    "Hub image builds (linux/arm64)",
    "Android (unit tests, lint, unsigned release build)",
    "Mac connector (swift build, swift test)",
    "Analyze (python)", "Analyze (java-kotlin)", "Analyze (swift)",
    "review"
  ]},
  "enforce_admins": '"$ENFORCE_ADMINS"',
  "required_pull_request_reviews": {
    "required_approving_review_count": 1,
    "require_code_owner_reviews": true,
    "dismiss_stale_reviews": true,
    "require_last_push_approval": '"$LAST_PUSH_APPROVAL"'
  },
  "restrictions": null,
  "required_linear_history": true,
  "allow_force_pushes": false,
  "allow_deletions": false,
  "required_conversation_resolution": true,
  "lock_branch": false
}'
run_json "$MAIN_PROTECTION" gh api -X PUT "repos/$REPO/branches/main/protection" --input -
run gh api -X POST "repos/$REPO/branches/main/protection/required_signatures"
DEVELOP_PROTECTION='{
  "required_status_checks": {"strict": false, "contexts": [
    "Repository hygiene (secrets, binaries, image metadata, SPDX)", "Secret scan (gitleaks, full history)", "DCO sign-off", "Hub (Python, linux/arm64)",
    "Android (unit tests, lint, unsigned release build)", "Mac connector (swift build, swift test)"
  ]},
  "enforce_admins": false,
  "required_pull_request_reviews": {"required_approving_review_count": 1, "require_code_owner_reviews": true},
  "restrictions": null,
  "required_linear_history": true,
  "allow_force_pushes": false,
  "allow_deletions": false
}'
DEVELOP_HINT="gh api -X POST repos/$REPO/git/refs -f ref=refs/heads/develop -f sha=<main sha>"
if [ "$APPLY" -eq 1 ]; then
  # A missing develop branch is expected on a new repository: skip its protection instead of aborting (set -e).
  if develop_err="$(gh api "repos/$REPO/branches/develop" 2>&1 >/dev/null)"; then
    run_json "$DEVELOP_PROTECTION" gh api -X PUT "repos/$REPO/branches/develop/protection" --input -
  elif printf '%s' "$develop_err" | grep -q 'HTTP 404'; then
    echo "# SKIPPED develop protection: the branch does not exist yet. Create it from main once ($DEVELOP_HINT)," \
         "then re-run this script."
  else
    echo "error: could not check the develop branch: $develop_err" >&2
    exit 1
  fi
else
  echo "# develop must exist first (create it from main once): $DEVELOP_HINT; apply mode skips it otherwise"
  run_json "$DEVELOP_PROTECTION" gh api -X PUT "repos/$REPO/branches/develop/protection" --input -
fi

# ----------------------------------------------------------------------------------------------------------------------
section "Labels (tools/github/labels.yml)"
# Minimal parser for the flat list in labels.yml (name / color / description).
while IFS=$'\t' read -r name color desc; do
  [ -n "$name" ] || continue
  run gh label create "$name" --repo "$REPO" --color "$color" --description "$desc" --force
done < <(awk '
  /^- name:/      { if (n != "") print n "\t" c "\t" d; n=$0; sub(/^- name: */, "", n); gsub(/"/, "", n); c=""; d="" }
  /^  color:/     { c=$0; sub(/^  color: */, "", c) }
  /^  description:/ { d=$0; sub(/^  description: */, "", d) }
  END             { if (n != "") print n "\t" c "\t" d }' "$HERE/labels.yml")

# ----------------------------------------------------------------------------------------------------------------------
section "Milestones (tools/github/milestones.yml, no due dates)"
existing_milestones=""
if [ "$APPLY" -eq 1 ]; then
  existing_milestones="$(gh api "repos/$REPO/milestones?state=all&per_page=100" --jq '.[].title')"
fi
while IFS=$'\t' read -r title desc; do
  [ -n "$title" ] || continue
  if printf '%s\n' "$existing_milestones" | grep -qxF "$title"; then echo "# milestone exists: $title"; continue; fi
  run gh api -X POST "repos/$REPO/milestones" -f "title=$title" -f "description=$desc" -f state=open
done < <(awk '
  /^- title:/       { if (t != "") print t "\t" d; t=$0; sub(/^- title: */, "", t); gsub(/"/, "", t); d="" }
  /^  description:/ { d=$0; sub(/^  description: */, "", d); gsub(/"/, "", d) }
  END               { if (t != "") print t "\t" d }' "$HERE/milestones.yml")

# ----------------------------------------------------------------------------------------------------------------------
section "Discussions categories"
# GitHub offers no API to create Discussions categories. Create them once in Settings → General → Discussions
# (see docs/community/discussions.md and docs/community/feature-voting.md):
printf '%s\n' \
  "# MANUAL STEP (no API): create or rename these categories, then delete unused defaults:" \
  "#   Announcements      format: Announcement      (maintainers post; releases, advisories, triage summaries)" \
  "#   Q&A                format: Question/Answer   (installation and usage questions)" \
  "#   Ideas              format: Open-ended        (feature ideas; upvote-based voting, monthly triage)" \
  "#   Show and tell      format: Open-ended        (setups, scripts, translations in progress)" \
  "#   Module proposals   format: Open-ended        (early design talk for new modules)"
if [ "$APPLY" -eq 1 ]; then
  echo "# current categories:"
  gh api graphql -f query='query($o:String!,$n:String!){repository(owner:$o,name:$n){discussionCategories(first:25){nodes{name}}}}' \
    -f o="$OWNER" -f n="${REPO#*/}" --jq '.data.repository.discussionCategories.nodes[].name' | sed 's/^/#   /'
fi

# ----------------------------------------------------------------------------------------------------------------------
section "Project board: CloudBridge (fields Area, Difficulty; Milestone and Status are built in)"
PROJECT_NUMBER=""
if [ "$SKIP_PROJECT" -eq 0 ]; then
  if [ "$APPLY" -eq 1 ]; then
    PROJECT_NUMBER="$(gh project create --owner "$OWNER" --title "CloudBridge" --format json --jq '.number')"
    echo "+ gh project create --owner $OWNER --title CloudBridge  -> #$PROJECT_NUMBER"
    gh project link "$PROJECT_NUMBER" --owner "$OWNER" --repo "$REPO"
  else
    echo "+ gh project create --owner $OWNER --title CloudBridge --format json"
    echo "+ gh project link <number> --owner $OWNER --repo $REPO"
    PROJECT_NUMBER="<number>"
  fi
  run gh project field-create "$PROJECT_NUMBER" --owner "$OWNER" --name "Area" --data-type SINGLE_SELECT \
    --single-select-options "Hub,Android,Mac connector,Self-hosting,Networking,Security,Modules,Photos,Editing,Local AI,Accessibility,Translations,Documentation,CI"
  run gh project field-create "$PROJECT_NUMBER" --owner "$OWNER" --name "Difficulty" --data-type SINGLE_SELECT \
    --single-select-options "beginner,intermediate,advanced"
  printf '%s\n' \
    "# MANUAL STEP (no stable API for built-in Status options and views):" \
    "#   - Status options (board columns): Backlog, Ready, In progress, In review, Done" \
    "#   - Board view grouped by Status; table view grouped by Milestone; filter views per Area and Difficulty" \
    "#   - Built-in \"Milestone\" field: show it in both views" \
    "#   - Workflows: item added -> Backlog; PR merged / issue closed -> Done"
fi

# ----------------------------------------------------------------------------------------------------------------------
section "Issues (tools/github/issues/*.md)"
if [ "$SKIP_ISSUES" -eq 1 ]; then
  echo "# skipped (--skip-issues)"
else
  existing_issues=""
  if [ "$APPLY" -eq 1 ]; then
    existing_issues="$(gh issue list --repo "$REPO" --state all --limit 1000 --json title --jq '.[].title')"
  fi
  for f in "$HERE"/issues/*.md; do
    title="$(awk -F': ' '/^title:/{sub(/^title: */,""); gsub(/^"|"$/,""); print; exit}' "$f")"
    milestone="$(awk '/^milestone:/{sub(/^milestone: */,""); gsub(/^"|"$/,""); print; exit}' "$f")"
    labels_raw="$(awk '/^labels:/{sub(/^labels: *\[/,""); sub(/\] *$/,""); print; exit}' "$f")"
    area="$(awk '/^area:/{sub(/^area: */,""); print; exit}' "$f")"
    difficulty="$(awk '/^difficulty:/{sub(/^difficulty: */,""); print; exit}' "$f")"
    body="$(awk 'BEGIN{c=0} /^---$/{c++; next} c>=2{print}' "$f")"
    if printf '%s\n' "$existing_issues" | grep -qxF "$title"; then echo "# issue exists: $title"; continue; fi
    args=(gh issue create --repo "$REPO" --title "$title" --body "$body")
    [ -n "$milestone" ] && args+=(--milestone "$milestone")
    while IFS= read -r l; do
      l="${l#"${l%%[![:space:]]*}"}"; l="${l%\"}"; l="${l#\"}"
      [ -n "$l" ] && args+=(--label "$l")
    done < <(printf '%s' "$labels_raw" | sed 's/", *"/"\n"/g')
    if [ "$APPLY" -eq 1 ]; then
      url="$("${args[@]}")"
      echo "+ created: $url  ($title)"
      if [ "$SKIP_PROJECT" -eq 0 ] && [ -n "$PROJECT_NUMBER" ]; then
        gh project item-add "$PROJECT_NUMBER" --owner "$OWNER" --url "$url" >/dev/null
        echo "#   added to project; set Area=$area Difficulty=$difficulty in the board (or with gh project item-edit)"
      fi
    else
      printf '+ gh issue create --repo %s --title %q --milestone %q --label [%s] (%s)  [Area=%s, Difficulty=%s]\n' \
        "$REPO" "$title" "$milestone" "$labels_raw" "$(basename "$f")" "$area" "$difficulty"
    fi
  done
fi

printf '\nDone (%s).\n' "$([ "$APPLY" -eq 1 ] && echo applied || echo 'dry run, nothing changed')"
