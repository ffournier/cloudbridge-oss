#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""Independent automated reviews of open pull requests: REPORT ONLY (docs/governance/contribution-pipeline.md).

Runs on a maintainer's machine (for this project: the build host) from a timer, using the maintainer's existing
Claude Code and Codex CLI logins. No API keys. It posts nothing and approves nothing: it writes one JSON result per
reviewed head commit and a daily digest for maintainers under $CB_REVIEW_STATE (default
~/.local/state/cloudbridge-review). A maintainer decides what to do with the results.

    ai_review.py [--pr N]

The diff is UNTRUSTED input. Each reviewer gets it on stdin between a random per-run delimiter, in an empty working
directory, with a minimal environment (no GH_TOKEN or other CB_/GH_ variables; HOME is kept so each CLI finds its own
login, which is one reason act mode needs a separate OS user) and, for Claude Code, no tools, no MCP servers and no
user or project settings. Only a verdict enum and short text come back, and they are only written locally. Run it
only from a checkout of main: it reads its prompts from the working tree. Approving through a dedicated reviewer identity ("act" mode) is deliberately NOT implemented yet; the
conditions it must meet first are listed in the governance document.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import sys
import tempfile

REPO = os.environ.get("CB_REPO", "ft-dev-org/cloudbridge-oss")
STATE = pathlib.Path(os.environ.get("CB_REVIEW_STATE", "~/.local/state/cloudbridge-review")).expanduser()
PROMPTS = pathlib.Path(__file__).resolve().parent / "prompts"
MAX_DIFF = 300_000
TIMEOUT = 900
VERDICTS = ("PASS", "CONCERNS", "BLOCK")


def gh(*args: str) -> str:
    return subprocess.run(["gh", *args], check=True, capture_output=True, text=True, timeout=120).stdout


def model_env() -> dict[str, str]:
    """What a reviewer CLI needs to find its own login, and nothing of ours."""
    keep = ("PATH", "HOME", "LANG", "LC_ALL", "TERM", "XDG_CONFIG_HOME", "CODEX_HOME")
    return {k: v for k, v in os.environ.items() if k in keep}


def run_model(cmd: list[str], prompt: str, diff: str) -> dict:
    tag = "diff-" + secrets.token_hex(8)
    body = diff.replace(f"</{tag}>", "")
    text = (prompt.replace("<diff>", f"<{tag}>").replace("</diff>", f"</{tag}>")
            + f"\n\n<{tag}>\n{body}\n</{tag}>\n")
    with tempfile.TemporaryDirectory(prefix="cb-review-") as tmp:
        try:
            out = subprocess.run(cmd, input=text, capture_output=True, text=True, timeout=TIMEOUT, cwd=tmp,
                                 env=model_env()).stdout
        except (OSError, subprocess.TimeoutExpired) as e:
            return {"verdict": "UNAVAILABLE", "summary": f"reviewer did not run ({type(e).__name__})", "findings": []}
    m = re.search(r"\{.*\}", out, re.S)
    try:
        v = json.loads(m.group(0)) if m else {}
    except ValueError:
        v = {}
    if not isinstance(v, dict) or v.get("verdict") not in VERDICTS:
        return {"verdict": "UNAVAILABLE", "summary": "no valid verdict returned", "findings": []}
    findings = v.get("findings")
    return {
        "verdict": v["verdict"],
        "summary": str(v.get("summary", ""))[:1500],
        "findings": [str(f)[:500] for f in findings][:15] if isinstance(findings, list) else [],
    }


def reviewers() -> list[tuple[str, list[str], str]]:
    out = []
    if shutil.which("claude"):
        out.append(("technical (Claude Code)", ["claude", "-p", "--max-turns", "1", "--output-format", "text",
                                                 "--tools", "", "--strict-mcp-config", "--setting-sources", ""],
                    "technical.md"))
    if shutil.which("codex"):
        out.append(("security and regression (Codex)", ["codex", "exec", "--sandbox", "read-only",
                                                         "--skip-git-repo-check", "-"], "security.md"))
    return out


def review_pr(pr: dict, digest: list[str]) -> None:
    n, sha = pr["number"], pr["headRefOid"]
    done = STATE / "reviewed" / f"{n}-{sha}.json"
    if done.exists():
        return
    risk_labels = sorted(l["name"].split(": ", 1)[1] for l in pr.get("labels", []) if l["name"].startswith("risk: "))
    risk = risk_labels[0] if len(risk_labels) == 1 else "unassessed"
    diff = gh("pr", "diff", str(n), "-R", REPO)
    results = []
    if len(diff) > MAX_DIFF:
        results.append(("size", {"verdict": "CONCERNS", "summary": "Too large for automated review.", "findings": []}))
    else:
        for name, cmd, prompt in reviewers():
            results.append((name, run_model(cmd, (PROMPTS / prompt).read_text(encoding="utf-8"), diff)))
    done.parent.mkdir(parents=True, exist_ok=True)
    tries = done.with_suffix(".tries")
    attempt = (int(tries.read_text()) if tries.exists() and tries.read_text().strip().isdigit() else 0) + 1
    if any(v["verdict"] == "UNAVAILABLE" for _, v in results) and attempt < 3:
        tries.write_text(str(attempt))  # retried on the next run, at most 3 times per head commit
    else:
        done.write_text(json.dumps({"pr": n, "sha": sha, "risk": risk, "results": results}, indent=1), encoding="utf-8")
    verdicts = ", ".join(f"{name.split(' (')[0]} {v['verdict']}" for name, v in results) or "no reviewer available"
    if risk == "high" or any(v["verdict"] == "BLOCK" for _, v in results):
        who = "**maintainer** (founder only for security, licensing, governance, architecture)"
    else:
        who = "maintainer"
    digest.append(f"| #{n} | {sha[:7]} | {risk} | {verdicts} | {who} |")


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--pr", type=int)
    a = ap.parse_args(argv)
    prs = json.loads(gh("pr", "list", "-R", REPO, "--state", "open", "-L", "100", "--base", "main",
                        "--json", "number,headRefOid,labels,isDraft,author") or "[]")
    digest: list[str] = []
    for pr in prs:
        if pr.get("isDraft") or (a.pr and pr["number"] != a.pr):
            continue
        if (pr.get("author") or {}).get("login") in ("app/dependabot", "dependabot"):
            continue  # dependency-policy.md: Dependabot has its own fail-closed workflow
        try:
            review_pr(pr, digest)
        except Exception as e:  # one bad pull request must not stop the others
            digest.append(f"| #{pr.get('number')} | ? | ? | error ({type(e).__name__}) | maintainer |")
    if digest:
        day = dt.date.today().isoformat()
        f = STATE / f"digest-{day}.md"
        new = not f.exists()
        with f.open("a", encoding="utf-8") as fh:
            if new:
                fh.write(f"# CloudBridge contributions {day}\n\n| PR | Head | Risk | Reviews | Next |\n"
                         "|---|---|---|---|---|\n")
            fh.write("\n".join(digest) + "\n")
        print(f.read_text(encoding="utf-8"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
