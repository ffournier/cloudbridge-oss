# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only
"""python3 -I -m unittest discover -s tools/maintainer -p 'test_*.py'"""
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import classify_pr as c  # noqa: E402
import pr_summary as s  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
SEC = c.codeowners_security_patterns((ROOT / ".github/CODEOWNERS").read_text(encoding="utf-8"))


def risk(*paths, status="modified", **extra):
    return c.classify([dict({"filename": p, "status": status}, **extra) for p in paths], SEC)["risk"]


class ClassifyTest(unittest.TestCase):
    def test_codeowners_security_section_is_read(self):
        self.assertIn("/android/core/network/", SEC)
        self.assertIn("/hub/cloudbridge_hub/tlsutil.py", SEC)
        self.assertGreaterEqual(len(SEC), 15)

    def test_every_codeowners_security_path_is_high_tests_included(self):
        for p in SEC:
            sample = p.lstrip("/").replace("*", "x")
            if sample.endswith("/"):
                self.assertEqual("high", risk(sample + "src/test/kotlin/x/SomeTest.kt"), p)
                sample += "Example.kt"
            self.assertEqual("high", risk(sample), p)

    def test_low(self):
        self.assertEqual("low", risk("docs/install/android.md"))
        self.assertEqual("low", risk("README.md", "android/feature/photos/src/test/kotlin/x/PhotoGridTest.kt"))
        self.assertEqual("low", risk("hub/tests/test_paging.py"))
        self.assertEqual("low", risk("fastlane/metadata/android/en-US/changelogs/12.txt"))

    def test_medium(self):
        self.assertEqual("medium", risk("android/feature/photos/src/main/kotlin/x/PhotoGrid.kt"))
        self.assertEqual("medium", risk("docs/x.md", "hub/cloudbridge_hub/thumbs.py"))
        self.assertEqual("medium", risk("docs/scripts/run.sh"))
        self.assertEqual("medium", risk("docs/x.md", status="removed"))
        self.assertEqual("medium", risk("hub/tests/test_paging.py", status="renamed"))

    def test_unanchored_test_dirs_are_not_low(self):
        self.assertEqual("medium", risk("android/app/src/main/kotlin/x/src/test/Evil.kt"))
        self.assertEqual("medium", risk("hub/cloudbridge_hub/thumbs/tests/evil.py"))
        self.assertEqual("medium", risk("android/feature/photos/src/main/tests/Evil.kt"))

    def test_hub_tests_of_security_modules_are_not_low(self):
        self.assertEqual("medium", risk("hub/tests/test_security_headers.py"))
        self.assertEqual("medium", risk("hub/tests/test_tlsutil.py"))
        self.assertEqual("medium", risk("hub/tests/test_private_gallery.py"))
        self.assertEqual("medium", risk("hub/tests/conftest.py"))
        self.assertEqual("medium", risk("hub/tests/helpers/fake_hub.py"))
        self.assertEqual("medium", risk("hub/tests/fixtures/tls/ca.pem"))

    def test_high(self):
        for p in ["android/gradle/libs.versions.toml", "android/app/build.gradle.kts", ".github/workflows/ci.yml",
                  "hub/requirements.txt", "LICENSE", "REUSE.toml", "docs/governance/dependency-policy.md",
                  "GOVERNANCE.md", "deploy/compose.yaml", "hub/Dockerfile", "Makefile", "hub/uv.lock",
                  "android/core/data/schemas/app.cloudbridge.android.core.data.db.CloudBridgeDatabase/3.json",
                  "android/app/src/main/AndroidManifest.xml", "tools/maintainer/classify_pr.py",
                  "android/feature/private/src/test/kotlin/x/Test.kt", "CLAUDE.md", "AGENTS.md",
                  "android/CLAUDE.md", ".claude/commands/review.md", ".codex/config.toml", ".gitleaks.toml",
                  "android/gradle/verification-metadata.xml"]:
            self.assertEqual("high", risk(p), p)

    def test_any_high_file_makes_the_whole_pr_high(self):
        self.assertEqual("high", risk("docs/a.md", "android/core/network/src/main/kotlin/x/Tls.kt"))

    def test_rename_from_sensitive_path_is_high(self):
        self.assertEqual("high", risk("docs/moved.md", status="renamed", previous_filename="SECURITY.md"))

    def test_fail_closed(self):
        self.assertEqual("high", c.classify([], SEC)["risk"])
        self.assertEqual("high", c.classify(None, SEC)["risk"])
        self.assertEqual("high", c.classify([{"name": "x"}], SEC)["risk"])
        self.assertEqual("high", risk("../etc/passwd.md"))
        self.assertEqual("high", risk("docs/a\nb.md"))

    def test_incomplete_or_huge_file_list_is_high(self):
        one = [{"filename": "docs/a.md", "status": "modified"}]
        self.assertEqual("low", c.classify(one, SEC, changed_files=1)["risk"])
        self.assertEqual("high", c.classify(one, SEC, changed_files=3001)["risk"])
        many = [{"filename": f"docs/{i}.md", "status": "modified"} for i in range(c.MAX_API_FILES)]
        self.assertEqual("high", c.classify(many, SEC)["risk"])

    def test_reasons_never_echo_file_names(self):
        out = c.classify([{"filename": "docs/<img src=x onerror=alert(1)>.md", "status": "added"}], SEC)
        self.assertNotIn("<img", " ".join(out["reasons"]))


class SummaryTest(unittest.TestCase):
    def test_summary_is_friendly_and_safe(self):
        text = s.render({"risk": "low", "reasons": ["documentation", "<script>"]}, "ffournier", "FIRST_TIME_CONTRIBUTOR")
        self.assertIn("@ffournier", text)
        self.assertIn("Welcome", text)
        self.assertIn("risk: low", text)
        self.assertNotIn("<script>", text)
        self.assertNotIn("@", s.render({"risk": "high"}, "evil<x>", "MEMBER").split("\n")[0])
        self.assertIn("risk: high", s.render({"risk": "bogus"}, "a", "NONE"))


if __name__ == "__main__":
    unittest.main()
