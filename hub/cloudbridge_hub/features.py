# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""`api_features` (docs/api-reference.md section 10): what this hub supports, so clients test capabilities instead of comparing
version strings. A feature name is added when it ships and is never reused with a different meaning; a client that
does not know a name ignores it, and a client must treat a missing name as "not supported".
"""

from __future__ import annotations

from .config import Settings

# Always present in this hub build (hub 0.4.0). Write-back to Apple Photos is NOT a feature of this build: it ships
# disabled with no setting to enable it, so no write-back feature name is ever reported.
BASE_FEATURES = (
    "pairing_v1",            # section 1: pairing URI v=1, CA pin, bearer tokens
    "visibility_v1",         # section 5b: tombstones, sweeps, expiry/423 gate, revocation feed
    "stepup_v1",             # section 5b: biometric step-up to relax the policy
    "tasks_v1",              # section 5c: module task queue (schema v5)
    "dns_sans",              # section 10: the server certificate may carry DNS names (CB_TLS_DNS_SANS)
    "premigration_backup",   # section 10: serve backs the database up before migrating it
)


def api_features(s: Settings) -> list[str]:
    feats = list(BASE_FEATURES)
    if s.private_mounted:
        feats.append("private_gallery_v2")  # section 5a v2: present only while the private routes are mounted
    return sorted(feats)
