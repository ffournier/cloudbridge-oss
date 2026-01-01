# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""cloudbridge-hub admin CLI: serve, init-tls, pair, clients, revoke, status, backup-db, and the self-hosting
commands doctor, preflight, metrics, backup-keygen, backup-create, backup-verify, restore (docs/install/hub-docker.md).

Run inside the container:  docker exec cloudbridge-hub cloudbridge-hub <command>
"""

from __future__ import annotations

import argparse
import io
import os
import sys
import time
from pathlib import Path

from . import __version__, tlsutil
from .config import Settings
from .db import Database, now_ts, utcnow
from .security import audit, hash_secret, new_pair_code


def cmd_init_tls(s: Settings, args) -> int:
    ip_sans, dns_sans = s.tls_ip_san_list, s.tls_dns_san_list
    if not ip_sans and not dns_sans:
        print("init-tls: no certificate name configured: set CB_PUBLIC_HOST (or CB_TLS_IP_SANS / CB_TLS_DNS_SANS)",
              file=sys.stderr)
        return 2
    s.ensure_dirs()
    try:
        actions = tlsutil.init_tls(
            s.tls_dir, s.data_dir, ip_sans, dns_sans=dns_sans,
            ca_key_dir=Path(args.ca_key_dir) if args.ca_key_dir else None,
            ca_key=Path(args.ca_key) if args.ca_key else None,
            rotate_ca=args.rotate_ca, rotate_server=args.rotate_server)
    except tlsutil.TLSError as e:
        print(f"init-tls: {e}", file=sys.stderr)
        return 2
    for a in actions or ["TLS material already present (nothing changed)"]:
        print(a)
    info = tlsutil.server_cert_info(s.tls_dir)
    ca = tlsutil.ca_info(s.tls_dir)
    print(f"CA SHA-256 (DER): {tlsutil.ca_fingerprint(s.tls_dir)}")
    print(f"CA name constraints (critical={ca['name_constraints_critical']}): {', '.join(ca['name_constraints']) or 'none'}")
    print(f"server cert IP SANs: {', '.join(info['ip_sans'])}; expires {info['not_after']}")
    if info["dns_sans"]:
        print(f"server cert DNS SANs: {', '.join(info['dns_sans'])}")
    if any(a.startswith("created name-constrained CA") for a in actions):
        print("NOTE: new CA. Every client must re-pair (the pinned CA fingerprint changed).")
    if actions:
        print("Recreate/restart the hub to load the new certificate.")
    return 0


def cmd_pair(s: Settings, args) -> int:
    from .netpolicy import classify_host

    if not s.public_host or classify_host(s.public_host) == "wildcard":
        print("pair: set CB_PUBLIC_HOST to the address clients use (the hub's LAN IP or private DNS name)",
              file=sys.stderr)
        return 2
    if classify_host(s.public_host) == "public":
        print(f"WARNING: CB_PUBLIC_HOST={s.public_host} is not a private address; CloudBridge must not be exposed "
              "publicly (run: cloudbridge-hub doctor)", file=sys.stderr)
    s.ensure_dirs()
    try:
        fp = tlsutil.ca_fingerprint(s.tls_dir)
    except FileNotFoundError:
        print("TLS is not initialised; run: cloudbridge-hub init-tls", file=sys.stderr)
        return 2
    db = Database(s.db_path)
    try:
        code = new_pair_code()
        db.run("DELETE FROM pair_codes WHERE expires_at < ?", (now_ts() - 86400,))
        db.run("INSERT INTO pair_codes(code_hash,role,name,expires_at) VALUES(?,?,?,?)",
               (hash_secret(code), args.role, args.name, now_ts() + s.pair_code_ttl_s))
    finally:
        db.close()
    uri = f"cloudbridge://pair?v=1&host={s.public_host}&port={s.port}&code={code}&ca={fp}"
    print(f"Role: {args.role}   Name: {args.name}")
    print(f"Pairing code (single use, valid {s.pair_code_ttl_s} s): {code}")
    print(f"URI: {uri}")
    print(f"CA SHA-256: {fp}")
    if not args.no_qr:
        try:
            import qrcode

            qr = qrcode.QRCode(border=1)
            qr.add_data(uri)
            qr.make(fit=True)
            buf = io.StringIO()
            qr.print_ascii(out=buf, invert=True)
            print(buf.getvalue())
        except Exception as e:  # QR is a convenience only
            print(f"(QR rendering unavailable: {type(e).__name__})")
    audit("pair_code_created", None, "ok", role=args.role)
    return 0


def cmd_clients(s: Settings, args) -> int:
    db = Database(s.db_path)
    try:
        rows = db.all("SELECT id,role,name,platform,app_version,created_at,last_seen,revoked_at FROM clients "
                      "ORDER BY created_at")
    finally:
        db.close()
    if not rows:
        print("no clients")
        return 0
    print(f"{'client_id':32}  {'role':9}  {'name':24}  {'platform':8}  {'created_at':24}  {'last_seen':24}  status")
    for r in rows:
        status = f"revoked {r['revoked_at']}" if r["revoked_at"] else "active"
        print(f"{r['id']:32}  {r['role']:9}  {(r['name'] or '')[:24]:24}  {(r['platform'] or ''):8}  "
              f"{r['created_at']:24}  {(r['last_seen'] or '-'):24}  {status}")
    return 0


def cmd_revoke(s: Settings, args) -> int:
    from .maintenance import fail_client_uploads
    from .storage import Storage
    from .tasks import fail_client_tasks

    db = Database(s.db_path)
    try:
        n = db.run("UPDATE clients SET revoked_at=? WHERE id=? AND revoked_at IS NULL", (utcnow(), args.client_id))
        cancelled = fail_client_uploads(db, Storage(s, db), args.client_id) if n else 0
        if n:
            failed_tasks = fail_client_tasks(db, args.client_id, s.data_dir / "tasks")
            if failed_tasks:
                audit("tasks_cancelled", args.client_id, "failed", reason="client_revoked", count=failed_tasks)
    finally:
        db.close()
    if n:
        audit("revoke", args.client_id, "revoked")
        print(f"revoked {args.client_id} (effective immediately); {cancelled} pending upload(s) cancelled and deleted")
        return 0
    print("no active client with that id", file=sys.stderr)
    return 1


def cmd_status(s: Settings, args) -> int:
    db = Database(s.db_path)
    try:
        a = db.one("SELECT COUNT(*) n, COALESCE(SUM(has_thumb),0) t FROM assets")
        al = db.one("SELECT COUNT(*) n FROM albums")["n"]
        cl = db.one("SELECT COUNT(*) n, COALESCE(SUM(revoked_at IS NULL),0) act FROM clients")
        jobs = {r["state"]: r["n"] for r in db.all("SELECT state, COUNT(*) n FROM jobs GROUP BY state")}
        ups = {r["state"]: r["n"] for r in db.all("SELECT state, COUNT(*) n FROM uploads GROUP BY state")}
        hb = db.kv_get("connector_last_heartbeat")
        cache = {r["kind"]: r["b"] for r in db.all("SELECT kind, SUM(size) b FROM cache_entries GROUP BY kind")}
        queue = db.one("SELECT COALESCE(SUM(size),0) b FROM uploads WHERE file_deleted=0")["b"]
        from .visibility import Visibility

        v = Visibility(db, s.visibility_policy)
        vis_status, tombs, rseq = v.status(), v.count(), v.revoke_seq()
        pq = v.purge_queue_stats()
        schema = db.one("PRAGMA user_version")[0]
    finally:
        db.close()
    import shutil

    online = hb is not None and now_ts() - float(hb) <= s.connector_online_s
    print(f"hub_version: {__version__}")
    print(f"data_dir: {s.data_dir}")
    print(f"assets: {a['n']}  thumbs: {a['t']}  albums: {al}")
    print(f"clients: {cl['n']} ({cl['act']} active)")
    print(f"connector online: {online}  last heartbeat: {time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime(float(hb))) if hb else '-'}")
    print(f"jobs: {jobs or {}}")
    print(f"uploads: {ups or {}}")
    print(f"preview cache: {cache.get('preview', 0)} / {s.preview_cache_limit_bytes} bytes")
    print(f"original cache: {cache.get('original', 0)} / {s.original_cache_limit_bytes} bytes")
    print(f"backup queue: {queue} / {s.backup_queue_limit_bytes} bytes")
    print(f"disk free: {shutil.disk_usage(s.data_dir).free} bytes (minimum {s.min_free_disk_bytes})")
    print(f"schema: v{schema}")
    print(f"visibility: policy {vis_status['policy']} ({vis_status['window_s']} s)  verified_at "
          f"{vis_status['verified_at'] or '-'}  expired {vis_status['expired']}  tombstones {tombs}  revoke_seq {rseq}")
    print(f"private gallery: {'ENABLED, scope ' + s.private_scope if s.private_mounted else 'disabled'}")
    print(f"purge queue: depth {pq['depth']}  oldest {pq['oldest_age_s'] if pq['oldest_age_s'] is not None else '-'} s"
          f"  failing {pq['failing']}  older than 1 h {pq['over_1h']}")
    try:
        info = tlsutil.server_cert_info(s.tls_dir)
        ca = tlsutil.ca_info(s.tls_dir)
        print(f"TLS: CA SHA-256 {tlsutil.ca_fingerprint(s.tls_dir)}; server cert expires {info['not_after']}; "
              f"CA name constraints: {', '.join(ca['name_constraints']) or 'NONE (legacy CA)'}")
        if tlsutil.paths(s.tls_dir)["legacy_ca_key"].exists():
            print("TLS WARNING: legacy CA key present in the data volume; rotate with init-tls --rotate-ca")
    except FileNotFoundError:
        print("TLS: not initialised")
    return 0


def cmd_backup_db(s: Settings, args) -> int:
    dest = Path(args.dest)
    if not dest.is_absolute():
        dest = s.data_dir / "backups" / dest
    dest = dest.resolve()
    if not dest.is_relative_to(s.data_dir.resolve()):
        print("destination must be inside the data dir", file=sys.stderr)
        return 2
    # Raw SQLite online backup (never through Database(), which would migrate first), rebuilt with secure_delete +
    # VACUUM, written as <name>.partial and renamed only when complete (backups.online_db_copy).
    from .backups import BackupError, online_db_copy

    try:
        version = online_db_copy(s.db_path, dest)
    except BackupError as e:
        print(str(e), file=sys.stderr)
        return 2
    print(f"online backup written: {dest} ({dest.stat().st_size} bytes, schema v{version})")
    return 0


PARTIAL_SUFFIX = ".partial"


def cmd_reset_revocations(s: Settings, args) -> int:
    """After restoring an older hub database: force every device to purge its whole local cache once."""
    from .visibility import Visibility

    db = Database(s.db_path)
    try:
        floor = Visibility(db).reset_feed()
    finally:
        db.close()
    audit("revocations_reset", None, "ok", seq=floor)
    print(f"revocation feed reset: every device will get reset=true and purge its cache (floor {floor})")
    return 0


def cmd_reset_policy(s: Settings, args) -> int:
    """Drop the device-set visibility policy so the configured default (CB_VISIBILITY_POLICY) applies again."""
    from .visibility import Visibility

    db = Database(s.db_path)
    try:
        old, new = Visibility(db, s.visibility_policy).reset_policy()
    finally:
        db.close()
    audit("visibility_policy_reset", None, "ok", policy_from=old, policy_to=new)
    print(f"visibility policy reset: {old} -> {new} (the configured default); verification cleared")
    return 0


def cmd_reset_sweep_generation(s: Settings, args) -> int:
    """Forget the last applied sweep generation (e.g. after a connector clock error stamped one far ahead)."""
    from .visibility import Visibility

    db = Database(s.db_path)
    try:
        old = Visibility(db).reset_sweep_generation()
    finally:
        db.close()
    audit("visibility_sweep_generation_reset", None, "ok")
    print(f"last sweep generation cleared (was {'set' if old is not None else 'unset'}); the next final sweep "
          "is accepted whatever its generation")
    return 0


def cmd_post_restore(s: Settings, args) -> int:
    """Run after restoring any database copy: policy back to the configured default, and every device purges its
    cache once. (verified_at is never trusted after a start anyway.)"""
    rc = cmd_reset_policy(s, args)
    return rc or cmd_reset_revocations(s, args)


def cmd_prune_backups(s: Settings, args) -> int:
    """Delete online DB backups in /data/backups older than N days. A hide never reaches old backups, so they are
    kept no longer than needed."""
    if args.older_than < 1:
        print("--older-than must be at least 1 (days)", file=sys.stderr)
        return 2
    cutoff = time.time() - args.older_than * 86400
    d = s.data_dir / "backups"
    removed = 0
    # Plain online copies (*.db) and encrypted archives kept in the data volume (*.cbbk) expire alike.
    for p in sorted([*d.glob("*.db"), *d.glob("*.cbbk")]) if d.is_dir() else []:
        if p.is_file() and not p.is_symlink() and p.stat().st_mtime < cutoff:
            p.unlink()
            removed += 1
    # Leftovers of interrupted backup-db runs: removed once older than 1 day, whatever --older-than says.
    stale = 0
    for p in sorted(d.glob("*" + PARTIAL_SUFFIX + "*")) if d.is_dir() else []:
        if p.is_file() and not p.is_symlink() and p.stat().st_mtime < time.time() - 86400:
            p.unlink()
            stale += 1
    audit("backups_pruned", None, "ok", count=removed + stale)
    print(f"removed {removed} backup(s) older than {args.older_than} days and {stale} stale partial file(s) from {d}")
    return 0


def cmd_serve(s: Settings, args) -> int:
    from .backups import BackupError
    from .preflight import bind_problem, migration_pending, premigration_backup

    problem = bind_problem(s)
    if problem:
        print(f"refusing to serve: {problem}", file=sys.stderr)
        return 2
    s.ensure_dirs()
    if not tlsutil.tls_ready(s.tls_dir):
        # The CA key must never be generated inside the data volume, so serve does not create TLS material.
        print("TLS not initialised: run the one-shot init-tls with --ca-key-dir (see docs/HUB_OPERATIONS.md)",
              file=sys.stderr)
        return 2
    if s.premigration_backup:
        try:
            dest = premigration_backup(s)
        except BackupError as e:
            print(f"refusing to migrate the database without a backup: {e}. Free disk space or back up manually "
                  "and set CB_PREMIGRATION_BACKUP=false for this one start (docs/install/hub-docker.md)", file=sys.stderr)
            return 2
        if dest is not None:
            print(f"pre-migration backup written: {dest}")
    elif migration_pending(s):
        print("WARNING: migrating the database WITHOUT a backup (CB_PREMIGRATION_BACKUP=false)", file=sys.stderr)
    import uvicorn

    from .app import create_app

    p = tlsutil.paths(s.tls_dir)
    config = uvicorn.Config(
        create_app(s), host=s.bind_host, port=s.port, ssl_keyfile=str(p["server_key"]),
        ssl_certfile=str(p["server_cert"]), access_log=False, proxy_headers=False, server_header=False,
        timeout_keep_alive=30, workers=1, log_level="info", h11_max_incomplete_event_size=64 * 1024,
    )
    config.load()
    tlsutil.harden_ssl_context(config.ssl)
    uvicorn.Server(config).run()
    return 0


# ---- Self-hosting commands (docs/install/hub-docker.md) ---------------------------------------------------------------

def cmd_doctor(s: Settings, args) -> int:
    import json

    from . import doctor

    checks = doctor.run(s)
    if args.json:
        print(json.dumps({"checks": doctor.as_dicts(checks), "exit_code": doctor.exit_code(checks)}, indent=2))
    else:
        for c in checks:
            print(f"[{c.level:4}] {c.name}: {c.detail}")
        rc = doctor.exit_code(checks)
        print({0: "doctor: all checks passed", 1: "doctor: warnings (see above)",
               2: "doctor: FAILED (do not run the hub like this)"}[rc])
    return doctor.exit_code(checks)


def cmd_preflight(s: Settings, args) -> int:
    """Upgrade preflight: run with the NEW image before `docker compose up`. Exit 0 when the upgrade may proceed."""
    from . import doctor
    from .backups import BackupError
    from .db import SCHEMA_VERSION
    from .preflight import backup_space_problem, migration_pending, premigration_backup

    blocking = [c for c in doctor.run(s) if c.level == doctor.FAIL]
    pending = migration_pending(s)
    print(f"hub_version: {__version__}  schema supported: v{SCHEMA_VERSION}")
    if pending:
        print(f"migration: v{pending[0]} -> v{pending[1]} at the next start "
              f"({'automatic backup first' if s.premigration_backup else 'NO automatic backup'})")
        space = backup_space_problem(s)
        if space:
            blocking.append(doctor.Check("backup_space", doctor.FAIL, space))
    else:
        print("migration: none")
    for c in blocking:
        print(f"[FAIL] {c.name}: {c.detail}")
    if blocking:
        print("preflight: NOT ready (fix the failures above, then run preflight again)")
        return 2
    if args.backup and pending:
        try:
            print(f"pre-migration backup written: {premigration_backup(s)}")
        except BackupError as e:
            print(f"preflight: backup failed: {e}", file=sys.stderr)
            return 2
    print("preflight: ready")
    return 0


def cmd_metrics(s: Settings, args) -> int:
    from .metrics import collect, write_textfile

    text = collect(s)
    if args.textfile:
        write_textfile(text, Path(args.textfile))
        print(f"metrics written: {args.textfile}")
    else:
        sys.stdout.write(text)
    return 0


def cmd_backup_keygen(s: Settings, args) -> int:
    from .backupcrypt import keygen
    from .backups import BackupError

    try:
        rec = keygen(Path(args.out), s.data_dir)
    except BackupError as e:
        print(f"backup-keygen: {e}", file=sys.stderr)
        return 2
    print(f"secret key written to {args.out} (mode 0600). Keep it OFFLINE, never next to a backup; without it no "
          "backup can be restored.")
    print(f"public recipient (set as CB_BACKUP_RECIPIENT on the hub): {rec}")
    return 0


def cmd_backup_create(s: Settings, args) -> int:
    from .backupcrypt import create_archive
    from .backups import BackupError

    recipient = args.recipient or s.backup_recipient
    if not recipient:
        print("backup-create: no recipient: set CB_BACKUP_RECIPIENT (from backup-keygen) or pass --recipient",
              file=sys.stderr)
        return 2
    if args.out and args.out_dir:
        print("backup-create: pass --out or --out-dir, not both", file=sys.stderr)
        return 2
    name = f"cloudbridge-{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}.cbbk"
    out = Path(args.out) if args.out else Path(args.out_dir) / name if args.out_dir else s.data_dir / "backups" / name
    try:
        r = create_archive(s.data_dir, out, recipient, hub_version=__version__,
                           include_uploads=not args.no_uploads)
    except BackupError as e:
        print(f"backup-create: {e}", file=sys.stderr)
        return 2
    audit("backup_created", None, "ok", count=r["files"])
    print(f"encrypted backup written: {r['path']} ({r['bytes']} bytes, schema v{r['schema']}, {r['files']} files)")
    print(f"archive SHA-256: {r['sha256']}")
    return 0


def cmd_backup_verify(s: Settings, args) -> int:
    from .backupcrypt import verify_archive
    from .backups import BackupError

    scratch = Path(args.scratch) if args.scratch else s.data_dir / "tmp"
    try:
        r = verify_archive(Path(args.archive), Path(args.identity), scratch, data_dir=s.data_dir)
    except BackupError as e:
        print(f"backup-verify: FAILED: {e}", file=sys.stderr)
        return 2
    print(f"backup-verify: OK (created {r['created_at']}, hub {r['hub_version']}, schema v{r['schema']}, "
          f"{r['files']} files, {r['payload_bytes']} bytes)")
    print("counts: " + ", ".join(f"{k} {v}" for k, v in r["counts"].items()))
    return 0


def cmd_restore(s: Settings, args) -> int:
    from .backupcrypt import restore_archive
    from .backups import BackupError

    try:
        r = restore_archive(Path(args.archive), Path(args.identity), s.data_dir, force=args.force)
    except BackupError as e:
        print(f"restore: FAILED (nothing changed): {e}", file=sys.stderr)
        return 2
    audit("backup_restored", None, "ok", count=r["files"])
    print(f"restored {r['files']} files (archive created {r['created_at']}, hub {r['hub_version']}, "
          f"schema v{r['schema']})")
    if r["previous_data"]:
        print(f"previous data kept in {r['previous_data']} (delete it once the restore is verified)")
    if args.no_post_restore:
        print("NOTE: run `cloudbridge-hub post-restore` before serving")
        return 0
    return cmd_post_restore(s, args)


def _register_selfhost(sub) -> dict:
    d = sub.add_parser("doctor", help="read-only deployment checks (exposure, TLS, permissions, disk, backups)")
    d.add_argument("--json", action="store_true")
    pf = sub.add_parser("preflight", help="upgrade preflight (run with the new image before starting it)")
    pf.add_argument("--backup", action="store_true", help="take the pre-migration backup now")
    m = sub.add_parser("metrics", help="local-only metrics in Prometheus text format (stdout or a file)")
    m.add_argument("--textfile", help="write atomically to this file (node_exporter textfile collector)")
    k = sub.add_parser("backup-keygen", help="create the backup key pair (secret key file kept offline)")
    k.add_argument("--out", required=True, help="secret key file to create, outside the data volume")
    c = sub.add_parser("backup-create", help="encrypted backup archive (.cbbk) of the hub data")
    c.add_argument("--out", help="archive path (default /data/backups/cloudbridge-<ts>.cbbk)")
    c.add_argument("--out-dir", help="directory for cloudbridge-<ts>.cbbk (e.g. a mounted backup target)")
    c.add_argument("--recipient", help="public recipient (default CB_BACKUP_RECIPIENT)")
    c.add_argument("--no-uploads", action="store_true", help="leave out pending Android uploads (backup/)")
    v = sub.add_parser("backup-verify", help="restore drill: decrypt and check an archive without restoring it")
    v.add_argument("--archive", required=True)
    v.add_argument("--identity", required=True, help="the offline secret key file")
    v.add_argument("--scratch", help="scratch directory (default /data/tmp; removed afterwards)")
    r = sub.add_parser("restore", help="restore an encrypted archive into the data dir (hub stopped)")
    r.add_argument("--archive", required=True)
    r.add_argument("--identity", required=True, help="the offline secret key file")
    r.add_argument("--force", action="store_true", help="replace existing data (kept in .pre-restore-<ts>/)")
    r.add_argument("--no-post-restore", action="store_true", help="skip the automatic post-restore")
    return {"doctor": cmd_doctor, "preflight": cmd_preflight, "metrics": cmd_metrics,
            "backup-keygen": cmd_backup_keygen, "backup-create": cmd_backup_create,
            "backup-verify": cmd_backup_verify, "restore": cmd_restore}


def main(argv: list[str] | None = None) -> int:
    os.umask(0o077)
    parser = argparse.ArgumentParser(prog="cloudbridge-hub", description="CloudBridge Hub admin")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("serve", help="run the HTTPS server (TLS must already be initialised)")
    t = sub.add_parser("init-tls", help="create/rotate the private CA and server certificate (one-shot run)")
    t.add_argument("--ca-key-dir", help="offline dir outside /data for a NEW CA key (e.g. /ca-offline)")
    t.add_argument("--ca-key", help="path to the offline CA key, needed to issue a server cert")
    t.add_argument("--rotate-server", action="store_true", help="issue a new server cert (same CA, no re-pair)")
    t.add_argument("--rotate-ca", action="store_true", help="new CA + server cert (all clients must re-pair)")
    p = sub.add_parser("pair", help="create a one-time pairing code")
    p.add_argument("--role", required=True, choices=["device", "connector"])
    p.add_argument("--name", required=True)
    p.add_argument("--no-qr", action="store_true")
    sub.add_parser("clients", help="list clients")
    r = sub.add_parser("revoke", help="revoke a client immediately")
    r.add_argument("client_id")
    sub.add_parser("status", help="show hub status")
    b = sub.add_parser("backup-db", help="online SQLite backup into the data dir")
    b.add_argument("dest", help="file name (relative names go to /data/backups/)")
    sub.add_parser("reset-revocations",
                   help="after a DB restore: make every device purge its local cache (revocation feed reset)")
    sub.add_parser("reset-policy", help="drop the device-set visibility policy (back to CB_VISIBILITY_POLICY)")
    sub.add_parser("reset-sweep-generation", help="forget the last applied sweep generation")
    sub.add_parser("post-restore", help="after restoring a DB copy: reset-policy + reset-revocations")
    pb = sub.add_parser("prune-backups", help="delete /data/backups/*.db older than N days")
    pb.add_argument("--older-than", type=int, required=True, metavar="DAYS")
    selfhost_handlers = _register_selfhost(sub)
    args = parser.parse_args(argv)
    s = Settings()
    handlers = {"serve": cmd_serve, "init-tls": cmd_init_tls, "pair": cmd_pair, "clients": cmd_clients,
                "revoke": cmd_revoke, "status": cmd_status, "backup-db": cmd_backup_db,
                "reset-revocations": cmd_reset_revocations, "reset-policy": cmd_reset_policy,
                "reset-sweep-generation": cmd_reset_sweep_generation, "post-restore": cmd_post_restore,
                "prune-backups": cmd_prune_backups, **selfhost_handlers}
    return handlers[args.cmd](s, args)


if __name__ == "__main__":
    sys.exit(main())
