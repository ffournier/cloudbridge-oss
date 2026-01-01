# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Hub configuration from environment variables (docs/api-reference.md section 6 plus operational settings)."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return int(raw)


def _bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


@dataclass
class Settings:
    data_dir: Path = field(default_factory=lambda: Path(os.environ.get("CB_DATA_DIR", "/data")))

    # ---- Deployment and host configuration (docs/api-reference.md section 10, docs/install/hub-docker.md) -------------------------
    # There are no site-specific defaults: every self-hosted hub states its own address.
    # The host clients use (pairing URI `host=`): a private IP literal or a private DNS name. Required by
    # `pair` and `init-tls`; `doctor` refuses public values.
    public_host: str = field(default_factory=lambda: os.environ.get("CB_PUBLIC_HOST", "").strip())
    port: int = field(default_factory=lambda: _int("CB_PORT", 8640))
    # Listen address. 127.0.0.1 by default; the image sets 0.0.0.0, which is then the container's own namespace
    # and the host publishes only CB_PUBLISH_ADDR. `serve` refuses public addresses, and wildcards outside a container.
    bind_host: str = field(default_factory=lambda: os.environ.get("CB_BIND_HOST", "127.0.0.1").strip())
    # The host address the container port is published on (informational, checked by `doctor`; the generic
    # deploy/compose.yaml sets it from the same variable that it publishes).
    publish_addr: str = field(default_factory=lambda: os.environ.get("CB_PUBLISH_ADDR", "").strip())
    # Server certificate SANs, comma separated. IP SANs default to CB_PUBLIC_HOST when it is an IP literal; DNS SANs
    # default to CB_PUBLIC_HOST when it is a name. 127.0.0.1 is always added. The CA's name constraints are derived
    # from the same lists when the CA is created (changing them later needs a CA rotation and re-pairing).
    tls_ip_sans: str = field(default_factory=lambda: os.environ.get("CB_TLS_IP_SANS", ""))
    tls_dns_sans: str = field(default_factory=lambda: os.environ.get("CB_TLS_DNS_SANS", ""))
    # Public half of the backup key (`cloudbridge-hub backup-keygen`). The secret half never lives on the hub.
    backup_recipient: str = field(default_factory=lambda: os.environ.get("CB_BACKUP_RECIPIENT", "").strip())
    # `serve` takes an online backup before it migrates an older schema; it refuses to start when that fails unless
    # this is set to false (then `doctor` flags it).
    premigration_backup: bool = field(default_factory=lambda: _bool("CB_PREMIGRATION_BACKUP", True))

    max_upload_bytes: int = field(default_factory=lambda: _int("CB_MAX_UPLOAD_BYTES", 21474836480))
    backup_queue_limit_bytes: int = field(default_factory=lambda: _int("CB_BACKUP_QUEUE_LIMIT_BYTES", 214748364800))
    preview_cache_limit_bytes: int = field(default_factory=lambda: _int("CB_PREVIEW_CACHE_LIMIT_BYTES", 10737418240))
    original_cache_limit_bytes: int = field(default_factory=lambda: _int("CB_ORIGINAL_CACHE_LIMIT_BYTES", 53687091200))
    min_free_disk_bytes: int = field(default_factory=lambda: _int("CB_MIN_FREE_DISK_BYTES", 107374182400))

    max_chunk_bytes: int = field(default_factory=lambda: _int("CB_MAX_CHUNK_BYTES", 8 * 1024 * 1024))
    max_thumb_bytes: int = field(default_factory=lambda: _int("CB_MAX_THUMB_BYTES", 512 * 1024))
    max_preview_bytes: int = field(default_factory=lambda: _int("CB_MAX_PREVIEW_BYTES", 64 * 1024 * 1024))
    # Per-route JSON body limits: /connector/index, /pair, everything else.
    max_json_bytes: int = field(default_factory=lambda: _int("CB_MAX_JSON_BYTES", 32 * 1024 * 1024))
    max_json_pair_bytes: int = field(default_factory=lambda: _int("CB_MAX_JSON_PAIR_BYTES", 4 * 1024))
    max_json_small_bytes: int = field(default_factory=lambda: _int("CB_MAX_JSON_SMALL_BYTES", 64 * 1024))
    max_index_batch: int = field(default_factory=lambda: _int("CB_MAX_INDEX_BATCH", 1000))

    # Rate limits. The per-IP bucket is applied to every request before auth; the token buckets are keyed by
    # client_id after successful auth (general, and a separate larger one for device thumbnail GETs).
    rate_ip_per_min: int = field(default_factory=lambda: _int("CB_RATE_IP_PER_MIN", 12000))
    rate_general_per_min: int = field(default_factory=lambda: _int("CB_RATE_GENERAL_PER_MIN", 600))
    rate_thumb_per_min: int = field(default_factory=lambda: _int("CB_RATE_THUMB_PER_MIN", 3000))
    # The connector role never uses the 600/min general bucket (bulk index, thumbnail work, job polling).
    rate_connector_per_min: int = field(default_factory=lambda: _int("CB_RATE_CONNECTOR_PER_MIN", 12000))
    rate_pair_per_min: int = field(default_factory=lambda: _int("CB_RATE_PAIR_PER_MIN", 5))
    rate_pair_global_per_2min: int = field(default_factory=lambda: _int("CB_RATE_PAIR_GLOBAL_PER_2MIN", 10))
    rate_authfail_per_min: int = field(default_factory=lambda: _int("CB_RATE_AUTHFAIL_PER_MIN", 30))
    rate_authfail_ip_per_min: int = field(default_factory=lambda: _int("CB_RATE_AUTHFAIL_IP_PER_MIN", 300))

    # Upload quota and abandoned-upload reaper.
    max_open_uploads_per_client: int = field(default_factory=lambda: _int("CB_MAX_OPEN_UPLOADS_PER_CLIENT", 20))
    max_reserved_bytes_per_client: int = field(
        default_factory=lambda: _int("CB_MAX_RESERVED_BYTES_PER_CLIENT", 68719476736))
    upload_idle_timeout_s: int = field(default_factory=lambda: _int("CB_UPLOAD_IDLE_TIMEOUT_S", 86400))
    reaper_interval_s: int = field(default_factory=lambda: _int("CB_REAPER_INTERVAL_S", 600))

    pair_code_ttl_s: int = field(default_factory=lambda: _int("CB_PAIR_CODE_TTL_S", 120))
    job_lease_s: int = field(default_factory=lambda: _int("CB_JOB_LEASE_S", 900))
    connector_online_s: int = field(default_factory=lambda: _int("CB_CONNECTOR_ONLINE_S", 60))
    long_poll_max_s: int = field(default_factory=lambda: _int("CB_LONG_POLL_MAX_S", 25))
    preview_retry_after_s: int = field(default_factory=lambda: _int("CB_PREVIEW_RETRY_AFTER_S", 2))

    # Read-only Apple modules (docs/api-reference.md section 11, docs/modules/APPLE_MODULES.md): comma-separated ids among
    # calendar, contacts, reminders. Empty (default) = every Apple module OFF; unknown ids are ignored.
    modules_enabled: str = field(default_factory=lambda: os.environ.get("CB_MODULES_ENABLED", ""))
    # Local AI module (docs/AI.md): off by default; enabling it creates its tables (module schema `ai` v1).
    # `ai_socket` is the stateless sidecar's 0600 Unix socket (empty = not configured: AI routes answer 503).
    ai_enabled: bool = field(default_factory=lambda: _bool("CB_AI_ENABLED", False))
    ai_socket: str = field(default_factory=lambda: os.environ.get("CB_AI_SOCKET", "").strip())

    # Private gallery v2 (docs/api-reference.md section 5a, docs/architecture.md). Off by default. Its routes exist only when the
    # master switch is on AND the scope is synthetic|all; otherwise every private path is 404 and the connector
    # long-poll never hands out private jobs. Enabled only by an explicit operator choice.
    private_gallery_enabled: bool = field(default_factory=lambda: _bool("CB_PRIVATE_GALLERY_ENABLED", False))
    # off | synthetic | all. The effective scope of a request is the stricter of this and the Mac-local switch.
    private_scope_raw: str = field(default_factory=lambda: os.environ.get("CB_PRIVATE_SCOPE", "off"))
    # Private sessions (memory only): sliding idle timeout and absolute lifetime, clamped to the contract's maxima.
    private_session_idle_s: int = field(default_factory=lambda: _int("CB_PRIVATE_SESSION_IDLE_S", 300))
    private_session_max_s: int = field(default_factory=lambda: _int("CB_PRIVATE_SESSION_MAX_S", 900))
    # Largest original byte range served per device request (clients loop over ranges).
    private_chunk_bytes: int = field(default_factory=lambda: _int("CB_PRIVATE_CHUNK_BYTES", 4 * 1024 * 1024))

    # Visibility enforcement (docs/api-reference.md section 5b). The default policy applies until a device sets one
    # (PUT /api/v1/visibility/policy), after which the stored policy wins. Unknown values fail closed to strict.
    visibility_policy: str = field(default_factory=lambda: os.environ.get("CB_VISIBILITY_POLICY", "strict"))
    visibility_sweep_ttl_s: int = field(default_factory=lambda: _int("CB_VISIBILITY_SWEEP_TTL_S", 300))
    visibility_max_sweep_ids: int = field(default_factory=lambda: _int("CB_VISIBILITY_MAX_SWEEP_IDS", 1_000_000))
    max_json_visibility_bytes: int = field(default_factory=lambda: _int("CB_MAX_JSON_VISIBILITY_BYTES", 1024 * 1024))
    # Revocation feed retention: at least this many days, and at most this many rows (oldest pruned first).
    revocation_retention_days: int = field(default_factory=lambda: _int("CB_REVOCATION_RETENTION_DAYS", 90))
    revocation_max_rows: int = field(default_factory=lambda: _int("CB_REVOCATION_MAX_ROWS", 1_000_000))
    # Persistent purge queue (schema v4): background pass interval; it also runs right after every sweep/delta.
    purge_queue_interval_s: int = field(default_factory=lambda: _int("CB_PURGE_QUEUE_INTERVAL_S", 30))
    # Module task queue (schema v5, docs/api-reference.md section 5c): finished tasks are deleted after this many days, and task
    # content files (data/tasks) may use at most this many bytes in total (new content beyond it -> 507).
    task_retention_days: int = field(default_factory=lambda: _int("CB_TASK_RETENTION_DAYS", 7))
    task_content_quota_bytes: int = field(
        default_factory=lambda: _int("CB_TASK_CONTENT_QUOTA_BYTES", 10 * 1024 * 1024 * 1024))

    # Private gallery live relay (docs/api-reference.md section 5a): memory only, never persisted.
    private_timeout_s: int = field(default_factory=lambda: _int("CB_PRIVATE_TIMEOUT_S", 30))
    private_max_pending: int = field(default_factory=lambda: _int("CB_PRIVATE_MAX_PENDING", 64))
    private_max_bytes: int = field(default_factory=lambda: _int("CB_PRIVATE_MAX_BYTES", 8 * 1024 * 1024))

    @property
    def private_scope(self) -> str:
        """`off`, `synthetic` or `all`; anything else fails closed to `off`."""
        v = (self.private_scope_raw or "").strip().lower()
        return v if v in ("off", "synthetic", "all") else "off"

    @property
    def private_mounted(self) -> bool:
        """True when the Private gallery routes exist (docs/api-reference.md section 5a)."""
        return bool(self.private_gallery_enabled) and self.private_scope != "off"

    @property
    def private_idle_s(self) -> int:
        return max(30, min(300, int(self.private_session_idle_s)))

    @property
    def private_max_session_s(self) -> int:
        return max(60, min(900, int(self.private_session_max_s)))

    @property
    def private_chunk(self) -> int:
        return max(64 * 1024, min(int(self.private_chunk_bytes), int(self.private_max_bytes)))

    @property
    def tls_ip_san_list(self) -> list[str]:
        from .netpolicy import parse_ip, split_list

        explicit = split_list(self.tls_ip_sans)
        if explicit:
            return explicit
        return [self.public_host] if self.public_host and parse_ip(self.public_host) else []

    @property
    def tls_dns_san_list(self) -> list[str]:
        from .netpolicy import parse_ip, split_list

        explicit = [n.lower() for n in split_list(self.tls_dns_sans)]
        if explicit:
            return explicit
        return [self.public_host.lower()] if self.public_host and not parse_ip(self.public_host) else []

    @property
    def in_container(self) -> bool:
        """True inside the hub image (it sets CB_IN_CONTAINER=1) or any Docker container."""
        return _bool("CB_IN_CONTAINER", False) or Path("/.dockerenv").exists()

    @property
    def db_path(self) -> Path:
        return self.data_dir / "hub.db"

    @property
    def tls_dir(self) -> Path:
        return self.data_dir / "tls"

    @property
    def thumbs_dir(self) -> Path:
        return self.data_dir / "thumbs"

    @property
    def cache_dir(self) -> Path:
        return self.data_dir / "cache"

    @property
    def backup_dir(self) -> Path:
        return self.data_dir / "backup"

    @property
    def tmp_dir(self) -> Path:
        return self.data_dir / "tmp"

    def ensure_dirs(self) -> None:
        for d in (
            self.data_dir,
            self.tls_dir,
            self.thumbs_dir,
            self.cache_dir / "preview",
            self.cache_dir / "original",
            self.backup_dir,
            self.tmp_dir,
            self.data_dir / "backups",
        ):
            d.mkdir(mode=0o700, parents=True, exist_ok=True)
