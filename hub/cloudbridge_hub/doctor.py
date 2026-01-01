# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""`cloudbridge-hub doctor`: read-only deployment checks (docs/install/hub-docker.md "doctor").

Every check is local: no network request, no DNS lookup, nothing written. Results are OK, INFO, WARN or FAIL; the
exit code is 0 (OK/INFO only), 1 (warnings) or 2 (failures). FAIL means "do not run like this": a public or
wildcard exposure, missing or unusable TLS, a key where it must not be, unsafe permissions, or too little disk.
"""

from __future__ import annotations

import datetime as dt
import os
import shutil
import stat
from dataclasses import asdict, dataclass
from pathlib import Path

from . import tlsutil
from .backups import latest_backup, schema_version_of
from .config import Settings
from .netpolicy import classify_host, is_valid_dns_name, parse_ip

OK, INFO, WARN, FAIL = "OK", "INFO", "WARN", "FAIL"
CERT_WARN_DAYS = 30
BACKUP_WARN_DAYS = 7


@dataclass
class Check:
    name: str
    level: str
    detail: str


def _exposure(s: Settings) -> list[Check]:
    out: list[Check] = []
    # Public host (what clients dial; goes into the pairing URI and the certificate).
    if not s.public_host:
        out.append(Check("public_host", FAIL, "CB_PUBLIC_HOST is not set (pairing and TLS need the hub's LAN "
                                              "address or private DNS name)"))
    else:
        kind = classify_host(s.public_host)
        if kind == "wildcard":
            out.append(Check("public_host", FAIL, f"CB_PUBLIC_HOST={s.public_host} is a wildcard, not an address"))
        elif kind == "public":
            what = "a public IP address" if parse_ip(s.public_host) else "not a private name (.lan, .local, " \
                                                                         ".home.arpa, .internal)"
            out.append(Check("public_host", FAIL, f"CB_PUBLIC_HOST={s.public_host} is {what}; CloudBridge is "
                                                  "LAN/overlay only"))
        elif parse_ip(s.public_host) is None and not is_valid_dns_name(s.public_host.lower()):
            out.append(Check("public_host", FAIL, f"CB_PUBLIC_HOST={s.public_host} is not a valid host name"))
        else:
            out.append(Check("public_host", OK, f"{s.public_host} is private"))
    # Listen address.
    bind = classify_host(s.bind_host) if s.bind_host else "wildcard"
    if bind == "public":
        out.append(Check("bind", FAIL, f"CB_BIND_HOST={s.bind_host} is a public address"))
    elif bind == "wildcard" and not s.in_container:
        out.append(Check("bind", FAIL, f"CB_BIND_HOST={s.bind_host or '(empty)'} listens on every interface of "
                                       "this host; bind to the LAN address instead"))
    elif bind == "wildcard":
        out.append(Check("bind", OK, f"{s.bind_host} inside the container's own network namespace; the host "
                                     "publish address decides exposure"))
    else:
        out.append(Check("bind", OK, f"listens on {s.bind_host} only"))
    # Host publish address (declared by compose; deploy/check-host.sh verifies the real one with `docker port`).
    if s.in_container:
        if not s.publish_addr:
            out.append(Check("publish", WARN, "CB_PUBLISH_ADDR is not set: cannot check the host publish address "
                                              "from inside; run deploy/check-host.sh on the host"))
        else:
            pk = classify_host(s.publish_addr)
            if pk in ("wildcard", "public"):
                out.append(Check("publish", FAIL, f"published on {s.publish_addr} ({pk}); publish on the LAN "
                                                  "address only"))
            elif parse_ip(s.publish_addr) is None:
                out.append(Check("publish", FAIL, f"CB_PUBLISH_ADDR={s.publish_addr} must be an IP address"))
            else:
                out.append(Check("publish", OK, f"published on {s.publish_addr} only (declared)"))
    return out


def _tls(s: Settings) -> list[Check]:
    out: list[Check] = []
    p = tlsutil.paths(s.tls_dir)
    if p["legacy_ca_key"].exists():
        out.append(Check("tls_ca_key", FAIL, "a CA private key is in the data volume; rotate with "
                                             "init-tls --rotate-ca"))
    if not tlsutil.tls_ready(s.tls_dir):
        out.append(Check("tls", FAIL, "TLS is not initialised (run the one-shot init-tls)"))
        return out
    try:
        ca = tlsutil.ca_info(s.tls_dir)
        srv = tlsutil.server_cert_info(s.tls_dir)
    except Exception as e:  # unreadable/corrupt PEM
        out.append(Check("tls", FAIL, f"TLS material is unreadable ({type(e).__name__})"))
        return out
    if not ca["name_constraints"] or not ca["name_constraints_critical"]:
        out.append(Check("tls_ca", FAIL, "the CA has no critical name constraints (legacy CA); rotate it"))
    else:
        out.append(Check("tls_ca", OK, f"name constraints: {', '.join(ca['name_constraints'])}"))
    now = dt.datetime.now(dt.timezone.utc)
    for label, not_after in (("tls_server_expiry", srv["not_after"]), ("tls_ca_expiry", ca["not_after"])):
        left = (dt.datetime.fromisoformat(not_after) - now).days
        if left < 0:
            out.append(Check(label, FAIL, f"expired on {not_after}"))
        elif left < CERT_WARN_DAYS:
            out.append(Check(label, WARN, f"expires in {left} days ({not_after})"))
        else:
            out.append(Check(label, OK, f"valid for {left} more days"))
    if s.public_host:
        if tlsutil.server_cert_covers(s.tls_dir, s.public_host):
            out.append(Check("tls_san", OK, f"server certificate covers {s.public_host}"))
        else:
            out.append(Check("tls_san", FAIL, f"server certificate does not cover CB_PUBLIC_HOST={s.public_host} "
                                              "(clients will refuse it); see init-tls in docs/install/hub-docker.md"))
    return out


def _mode_ok(path: Path, max_mode: int) -> bool:
    return stat.S_IMODE(path.stat().st_mode) & ~max_mode == 0


def _permissions(s: Settings) -> list[Check]:
    out: list[Check] = []
    d = s.data_dir
    if not d.is_dir():
        return [Check("data_dir", FAIL, f"{d} does not exist")]
    problems = []
    if not _mode_ok(d, 0o700):
        problems.append(f"{d} is mode {oct(stat.S_IMODE(d.stat().st_mode))} (want 0700)")
    if d.stat().st_uid != os.getuid():
        problems.append(f"{d} is not owned by the hub user (uid {os.getuid()})")
    for f in (s.db_path, *(tlsutil.paths(s.tls_dir)[k] for k in ("ca_cert", "server_key", "server_cert"))):
        if f.exists() and not _mode_ok(f, 0o600):
            problems.append(f"{f.relative_to(d)} is mode {oct(stat.S_IMODE(f.stat().st_mode))} (want 0600)")
    for sub in ("tls", "thumbs", "cache", "backup", "backups", "tasks", "tmp"):
        p = d / sub
        if p.is_dir() and not _mode_ok(p, 0o700):
            problems.append(f"{sub}/ is mode {oct(stat.S_IMODE(p.stat().st_mode))} (want 0700)")
    out.append(Check("permissions", FAIL, "; ".join(problems)) if problems
               else Check("permissions", OK, "data directory 0700, database and TLS files 0600"))
    leftovers = sorted(p.name for p in d.iterdir() if p.name.startswith((".pre-restore-", ".restore-")))
    if leftovers:
        out.append(Check("restore_leftovers", WARN, f"{len(leftovers)} restore staging/previous-data folder(s) in "
                                                    "the data dir; delete them once the restore is verified"))
    return out


def _disk(s: Settings) -> list[Check]:
    if not s.data_dir.is_dir():
        return []
    free = shutil.disk_usage(s.data_dir).free
    gib = free / 1024 ** 3
    if free < s.min_free_disk_bytes:
        return [Check("disk", FAIL, f"{gib:.1f} GiB free, below CB_MIN_FREE_DISK_BYTES "
                                    f"({s.min_free_disk_bytes / 1024 ** 3:.1f} GiB): uploads and caches get 507")]
    if free < 2 * s.min_free_disk_bytes:
        return [Check("disk", WARN, f"{gib:.1f} GiB free, less than twice the configured minimum")]
    return [Check("disk", OK, f"{gib:.1f} GiB free")]


def _schema_and_backups(s: Settings) -> list[Check]:
    from .db import SCHEMA_VERSION

    out: list[Check] = []
    try:
        v = schema_version_of(s.db_path)
    except Exception as e:
        return [Check("schema", FAIL, f"database unreadable ({type(e).__name__})")]
    if v is None:
        out.append(Check("schema", INFO, f"no database yet (created at first start, schema v{SCHEMA_VERSION})"))
    elif v == SCHEMA_VERSION:
        out.append(Check("schema", OK, f"v{v}"))
    elif v < SCHEMA_VERSION:
        how = ("serve backs it up first (CB_PREMIGRATION_BACKUP)" if s.premigration_backup
               else "NO automatic backup (CB_PREMIGRATION_BACKUP=false): run backup-db first")
        out.append(Check("schema", INFO if s.premigration_backup else WARN,
                         f"v{v} on disk; this hub migrates it to v{SCHEMA_VERSION} at start; {how}"))
    else:
        out.append(Check("schema", WARN, f"v{v} on disk is newer than this hub (v{SCHEMA_VERSION}): a rollback; "
                                         "see the rollback notes before serving"))
    if not s.premigration_backup:
        out.append(Check("premigration_backup", WARN, "CB_PREMIGRATION_BACKUP=false: upgrades migrate without a "
                                                      "backup"))
    last = latest_backup(s.data_dir / "backups")
    if last is None:
        out.append(Check("backups", WARN, "no backup in the data volume's backups/ (backup-create or backup-db; "
                                          "archives written to an external target are not visible here)"))
    else:
        days = last[1] / 86400
        lvl = WARN if days > BACKUP_WARN_DAYS else OK
        out.append(Check("backups", lvl, f"newest backup is {days:.1f} days old"))
    if not s.backup_recipient:
        out.append(Check("backup_key", WARN, "CB_BACKUP_RECIPIENT is not set: encrypted backups are not configured"))
    else:
        from .backupcrypt import BackupError, parse_recipient

        try:
            parse_recipient(s.backup_recipient)
            out.append(Check("backup_key", OK, "encrypted backups configured (public key only on the hub)"))
        except BackupError as e:
            out.append(Check("backup_key", FAIL, str(e)))
    # The backup secret key must never be on the hub's data volume.
    from .backupcrypt import SECRET_PREFIX

    for p in [*(s.data_dir.glob("*")), *((s.data_dir / "backups").glob("*"))]:
        try:
            if p.is_file() and not p.is_symlink() and p.stat().st_size < 4096 and \
                    SECRET_PREFIX.encode() in p.read_bytes():
                out.append(Check("backup_secret_key", FAIL, f"a backup SECRET key is in the data volume "
                                                            f"({p.relative_to(s.data_dir)}); move it offline"))
        except OSError:
            continue
    return out


def _product(s: Settings) -> list[Check]:
    out = []
    if s.private_mounted:
        # Hidden album (docs/api-reference.md section 5a): the routes exist. Valid on any hub whose operator enabled it; the scope
        # is what the operator must be aware of. The effective scope of every request is the
        # stricter of this and the Mac-local switch, so `all` serves real hidden photos only when the Mac agrees.
        if s.private_scope == "synthetic":
            out.append(Check("private_gallery", INFO, "Hidden album routes are mounted with CB_PRIVATE_SCOPE=synthetic: "
                                                      "only CloudBridge-generated test assets can be served"))
        else:
            # WARN on purpose: the real hidden library is reachable, so every doctor run must make it visible
            # (deploy gates keyed on WARN notice it). Legitimate only after the owner's explicit decision.
            out.append(Check("private_gallery", WARN, "Hidden album routes are mounted with CB_PRIVATE_SCOPE=all: the "
                                                      "real hidden library is served when the Mac's private-gallery "
                                                      "scope is also all; confirm this is the owner's explicit decision"))
    elif s.private_gallery_enabled:
        out.append(Check("private_gallery", OK, "CB_PRIVATE_GALLERY_ENABLED=true but CB_PRIVATE_SCOPE is off: "
                                                "private routes are not mounted"))
    if os.environ.get("OTEL_SDK_DISABLED", "").lower() != "true":
        out.append(Check("telemetry", WARN, "OTEL_SDK_DISABLED is not true (the image sets it; nothing is exported "
                                            "either way, there is no SDK or exporter installed)"))
    else:
        out.append(Check("telemetry", OK, "no telemetry"))
    return out


def run(s: Settings) -> list[Check]:
    checks: list[Check] = []
    for fn in (_exposure, _tls, _permissions, _disk, _schema_and_backups, _product):
        try:
            checks.extend(fn(s))
        except Exception as e:  # a broken check must be visible, never silently skipped
            checks.append(Check(fn.__name__.strip("_"), FAIL, f"check crashed: {type(e).__name__}: {e}"))
    return checks


def exit_code(checks: list[Check]) -> int:
    levels = {c.level for c in checks}
    return 2 if FAIL in levels else 1 if WARN in levels else 0


def as_dicts(checks: list[Check]) -> list[dict]:
    return [asdict(c) for c in checks]
