# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Encrypted hub backups (docs/install/hub-docker.md "Encrypted backup and restore").

Public-key design, like age: the hub only ever holds the backup key's PUBLIC half (CB_BACKUP_RECIPIENT), so it can
write archives it cannot read. The secret half is created once with `backup-keygen` and kept offline (never in the
data volume, never next to an archive); it is needed only to verify or restore.

Archive (`.cbbk`) layout:

    MAGIC | u32 header length (big endian) | header JSON | encrypted stream

- header: format, creation time, hub version, schema version, recipient, ephemeral X25519 public key, salt, chunk
  size. It holds no secret and no photo-derived data.
- key: X25519(ephemeral, recipient) -> HKDF-SHA256(salt, info = label | ephemeral | recipient) -> 32-byte key.
- stream: ChaCha20-Poly1305 over 64 KiB chunks. Nonce = 11-byte big-endian chunk counter | 1-byte final flag
  (the STREAM construction), AAD = SHA-256 of everything before the stream, so the header cannot be altered,
  chunks cannot be reordered or dropped, and truncation is detected (the last chunk must carry the final flag).
- plaintext: a tar stream with `hub.db` (an online, secure_delete+VACUUM copy), `tls/` (CA certificate and server
  key; never the CA key), `thumbs/`, `backup/` (pending uploads), `tasks/` and finally `manifest.json` with the
  SHA-256 and size of every file. Caches, temp files and older backups are never included.

Restore writes into a staging directory, verifies every chunk, the manifest and SQLite's integrity check, and only
then moves the files into place.
"""

from __future__ import annotations

import base64
import datetime as dt
import hashlib
import io
import json
import os
import shutil
import sqlite3
import stat
import struct
import tarfile
import time
from pathlib import Path, PurePosixPath

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

from .backups import BackupError, PARTIAL_SUFFIX, online_db_copy

MAGIC = b"CLOUDBRIDGE-BACKUP\x00v1\n"
SECRET_PREFIX = "CLOUDBRIDGE-BACKUP-SECRET-KEY-1:"
RECIPIENT_PREFIX = "cbbk1:"
KDF_LABEL = b"cloudbridge-backup-v1"
CHUNK = 64 * 1024
TAG = 16
MAX_HEADER = 16 * 1024
FORMAT = 1
# Top-level entries an archive may contain (anything else is refused on restore).
DIRS = ("tls", "thumbs", "backup", "tasks")
TLS_FILES = ("ca.pem", "server.key", "server.pem")


# ---- keys ---------------------------------------------------------------------------------------------------

def _b64e(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def _b64d(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def recipient_string(pub: X25519PublicKey) -> str:
    raw = pub.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return RECIPIENT_PREFIX + _b64e(raw + hashlib.sha256(raw).digest()[:4])


def parse_recipient(s: str) -> X25519PublicKey:
    s = (s or "").strip()
    if not s.startswith(RECIPIENT_PREFIX):
        raise BackupError("the backup recipient must start with 'cbbk1:' (from backup-keygen)")
    try:
        blob = _b64d(s[len(RECIPIENT_PREFIX):])
    except ValueError:
        raise BackupError("the backup recipient is not valid base64url")
    if len(blob) != 36 or hashlib.sha256(blob[:32]).digest()[:4] != blob[32:]:
        raise BackupError("the backup recipient is malformed (checksum mismatch: check for a copy/paste error)")
    return X25519PublicKey.from_public_bytes(blob[:32])


def _inside(path: Path, root: Path) -> bool:
    return path.resolve().is_relative_to(root.resolve())


def keygen(out: Path, data_dir: Path) -> str:
    """Write a new secret key file (mode 0600) and return the public recipient string. Never prints the secret."""
    if _inside(out, data_dir):
        raise BackupError("the backup secret key must be kept outside the hub data volume")
    if out.exists():
        raise BackupError("key file exists; refusing to overwrite")
    out.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    key = X25519PrivateKey.generate()
    raw = key.private_bytes(serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
                            serialization.NoEncryption())
    rec = recipient_string(key.public_key())
    body = (f"# CloudBridge backup secret key. Keep offline; never store it next to a backup.\n"
            f"# public: {rec}\n{SECRET_PREFIX}{_b64e(raw)}\n").encode()
    fd = os.open(out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        os.write(fd, body)
        os.fsync(fd)
    finally:
        os.close(fd)
    return rec


def load_identity(path: Path, *, data_dir: Path | None = None, archive: Path | None = None) -> X25519PrivateKey:
    """Load a secret key file, refusing one kept where it must not be: inside the data volume, in the archive's own
    directory, or readable by group/other."""
    if data_dir is not None and _inside(path, data_dir):
        raise BackupError("refusing a backup secret key stored inside the hub data volume")
    if archive is not None and path.resolve().parent == archive.resolve().parent:
        raise BackupError("refusing a backup secret key stored next to the backup archive")
    try:
        st = path.stat()
    except FileNotFoundError:
        raise BackupError("backup secret key file not found")
    if st.st_mode & 0o077:
        raise BackupError("the backup secret key file is readable by group/other (chmod 600 it)")
    for line in path.read_text().splitlines():
        if line.startswith(SECRET_PREFIX):
            try:
                raw = _b64d(line[len(SECRET_PREFIX):].strip())
                return X25519PrivateKey.from_private_bytes(raw)
            except ValueError:
                break
    raise BackupError("not a CloudBridge backup secret key file")


# ---- stream encryption ----------------------------------------------------------------------------------------

def _derive(shared: bytes, salt: bytes, eph: bytes, rec: bytes) -> bytes:
    if shared == b"\x00" * 32:
        raise BackupError("invalid key exchange")
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=KDF_LABEL + eph + rec).derive(shared)


def _nonce(counter: int, final: bool) -> bytes:
    if counter >= 1 << 88:
        raise BackupError("archive too large")
    return counter.to_bytes(11, "big") + (b"\x01" if final else b"\x00")


class _Encryptor(io.RawIOBase):
    """Write-only file object: plaintext in, MAGIC + header + encrypted chunks out."""

    def __init__(self, out, recipient: X25519PublicKey, meta: dict):
        super().__init__()
        eph = X25519PrivateKey.generate()
        eph_pub = eph.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        rec_pub = recipient.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        salt = os.urandom(16)
        header = dict(meta, format=FORMAT, recipient=recipient_string(recipient), ephemeral=_b64e(eph_pub),
                      salt=_b64e(salt), chunk=CHUNK)
        hb = json.dumps(header, sort_keys=True, separators=(",", ":")).encode()
        prefix = MAGIC + struct.pack(">I", len(hb)) + hb
        self._aad = hashlib.sha256(prefix).digest()
        self._aead = ChaCha20Poly1305(_derive(eph.exchange(recipient), salt, eph_pub, rec_pub))
        self._out = out
        self._buf = bytearray()
        self._n = 0
        self._done = False
        out.write(prefix)

    def writable(self) -> bool:
        return True

    def write(self, b) -> int:
        if self._done:
            raise ValueError("archive already finished")
        self._buf += b
        # Keep at least one byte buffered: the last chunk is written by finish() with the final flag.
        while len(self._buf) > CHUNK:
            self._emit(bytes(self._buf[:CHUNK]), final=False)
            del self._buf[:CHUNK]
        return len(b)

    def _emit(self, chunk: bytes, final: bool) -> None:
        self._out.write(self._aead.encrypt(_nonce(self._n, final), chunk, self._aad))
        self._n += 1

    def finish(self) -> None:
        if not self._done:
            self._emit(bytes(self._buf), final=True)
            self._buf.clear()
            self._done = True


def read_header(f) -> tuple[dict, bytes]:
    magic = f.read(len(MAGIC))
    if magic != MAGIC:
        raise BackupError("not a CloudBridge backup archive (bad magic)")
    raw_len = f.read(4)
    if len(raw_len) != 4:
        raise BackupError("archive truncated in the header")
    (n,) = struct.unpack(">I", raw_len)
    if n > MAX_HEADER:
        raise BackupError("archive header too large")
    hb = f.read(n)
    if len(hb) != n:
        raise BackupError("archive truncated in the header")
    try:
        header = json.loads(hb)
    except ValueError:
        raise BackupError("archive header is not valid JSON")
    if header.get("format") != FORMAT or header.get("chunk") != CHUNK:
        raise BackupError("unsupported archive format")
    return header, hashlib.sha256(magic + raw_len + hb).digest()


class _Decryptor(io.RawIOBase):
    """Read-only file object over an archive: yields plaintext only from chunks whose tag verified."""

    def __init__(self, f, identity: X25519PrivateKey):
        super().__init__()
        self.header, self._aad = read_header(f)
        try:
            eph_pub = _b64d(self.header["ephemeral"])
            salt = _b64d(self.header["salt"])
            rec = parse_recipient(self.header["recipient"])
        except (KeyError, ValueError, TypeError):
            raise BackupError("archive header is incomplete")
        mine = identity.public_key()
        rec_pub = rec.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        if mine.public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw) != rec_pub:
            raise BackupError("this archive was encrypted to a different backup key")
        self._aead = ChaCha20Poly1305(_derive(identity.exchange(X25519PublicKey.from_public_bytes(eph_pub)),
                                              salt, eph_pub, rec_pub))
        self._f = f
        self._n = 0
        self._buf = bytearray()
        self._next = f.read(CHUNK + TAG)
        self.finished = False

    def readable(self) -> bool:
        return True

    def _pull(self) -> None:
        cur = self._next
        if not cur:
            raise BackupError("archive truncated (missing final chunk)")
        self._next = self._f.read(CHUNK + TAG)
        final = not self._next
        try:
            pt = self._aead.decrypt(_nonce(self._n, final), cur, self._aad)
        except Exception:
            raise BackupError("archive is corrupt, truncated or was modified (authentication failed)")
        self._n += 1
        self._buf += pt
        if final:
            self.finished = True

    def read(self, size: int = -1) -> bytes:
        while not self.finished and (size < 0 or len(self._buf) < size):
            self._pull()
        if size < 0:
            size = len(self._buf)
        out = bytes(self._buf[:size])
        del self._buf[:size]
        return out

    def readinto(self, b) -> int:
        data = self.read(len(b))
        b[:len(data)] = data
        return len(data)

    def drain(self) -> None:
        """Authenticate the rest of the stream (tar readers may stop before the final chunk)."""
        while not self.finished:
            self._pull()
        if self._buf.strip(b"\x00"):
            raise BackupError("unexpected data after the end of the archive")
        self._buf.clear()


# ---- create ---------------------------------------------------------------------------------------------------

def _sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def _walk(root: Path):
    """Regular files under root, sorted, never following symlinks."""
    if not root.is_dir() or root.is_symlink():
        return
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        dirnames[:] = sorted(d for d in dirnames if not os.path.islink(os.path.join(dirpath, d)))
        for fn in sorted(filenames):
            p = Path(dirpath) / fn
            if p.is_file() and not p.is_symlink() and not fn.endswith((".tmp", PARTIAL_SUFFIX)):
                yield p


def create_archive(data_dir: Path, out: Path, recipient: str, *, hub_version: str,
                   include_uploads: bool = True) -> dict:
    """Write an encrypted archive of the hub's data to `out`. Returns a summary (no secrets, no file names)."""
    rec = parse_recipient(recipient)
    db_path = data_dir / "hub.db"
    if out.exists():
        raise BackupError("destination exists; refusing to overwrite")
    out.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    tmp_dir = data_dir / "tmp"
    tmp_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    db_copy = tmp_dir / f"archive-{os.getpid()}-{time.time_ns()}.db"
    partial = out.with_name(out.name + PARTIAL_SUFFIX)
    partial.unlink(missing_ok=True)
    ok = False
    try:
        schema = online_db_copy(db_path, db_copy)
        meta = {"created_at": dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
                "hub_version": hub_version, "schema": schema}
        manifest: dict[str, dict] = {}
        fd = os.open(partial, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as raw:
            enc = _Encryptor(raw, rec, meta)
            with tarfile.open(fileobj=enc, mode="w|", format=tarfile.PAX_FORMAT) as tar:
                def add(src: Path, arc: str) -> None:
                    ti = tarfile.TarInfo(arc)
                    st_ = src.stat()
                    ti.size, ti.mtime, ti.mode, ti.type = st_.st_size, int(st_.st_mtime), 0o600, tarfile.REGTYPE
                    with open(src, "rb") as f:
                        tar.addfile(ti, f)
                    manifest[arc] = {"sha256": _sha256_file(src), "size": st_.st_size}

                add(db_copy, "hub.db")
                for d in DIRS:
                    if d == "backup" and not include_uploads:
                        continue
                    root = data_dir / d
                    for p in _walk(root):
                        rel = p.relative_to(root).as_posix()
                        if d == "tls" and rel not in TLS_FILES:
                            continue  # never a stray key (the CA key must not be in /data at all)
                        add(p, f"{d}/{rel}")
                mb = json.dumps({"format": FORMAT, **meta, "files": manifest}, sort_keys=True).encode()
                ti = tarfile.TarInfo("manifest.json")
                ti.size, ti.mtime, ti.mode = len(mb), int(time.time()), 0o600
                tar.addfile(ti, io.BytesIO(mb))
            enc.finish()
            raw.flush()
            os.fsync(raw.fileno())
        os.replace(partial, out)
        ok = True
    finally:
        db_copy.unlink(missing_ok=True)
        if not ok:
            partial.unlink(missing_ok=True)
    return {"path": str(out), "bytes": out.stat().st_size, "sha256": _sha256_file(out), "schema": schema,
            "files": len(manifest), "payload_bytes": sum(v["size"] for v in manifest.values())}


# ---- verify / restore -----------------------------------------------------------------------------------------

def _safe_member(name: str) -> PurePosixPath:
    p = PurePosixPath(name)
    if p.is_absolute() or not p.parts or any(part in ("", ".", "..") for part in p.parts):
        raise BackupError("archive contains an unsafe path")
    if p.parts[0] in ("hub.db", "manifest.json"):
        if len(p.parts) != 1:
            raise BackupError("archive contains an unexpected path")
    elif p.parts[0] not in DIRS or len(p.parts) < 2:
        raise BackupError("archive contains an unexpected path")
    if p.parts[0] == "tls" and (len(p.parts) != 2 or p.parts[1] not in TLS_FILES):
        raise BackupError("archive contains an unexpected TLS file")
    return p


def _extract(archive: Path, identity: X25519PrivateKey, staging: Path) -> tuple[dict, dict]:
    """Decrypt and unpack into `staging` (created, mode 0700). Returns (header, manifest). Raises on any defect."""
    staging.mkdir(mode=0o700, parents=True, exist_ok=False)
    seen: dict[str, dict] = {}
    manifest = None
    with open(archive, "rb") as f:
        dec = _Decryptor(f, identity)
        with tarfile.open(fileobj=dec, mode="r|") as tar:
            for m in tar:
                if not m.isreg():
                    raise BackupError("archive contains a non-regular file")
                rel = _safe_member(m.name)
                src = tar.extractfile(m)
                if rel.name == "manifest.json" and len(rel.parts) == 1:
                    if manifest is not None:
                        raise BackupError("archive contains two manifests")
                    try:
                        manifest = json.loads(src.read(1 << 26))
                    except ValueError:
                        raise BackupError("archive manifest is not valid JSON")
                    continue
                if manifest is not None:
                    raise BackupError("archive has files after its manifest")
                key = rel.as_posix()
                if key in seen:
                    raise BackupError("archive contains a duplicate path")
                dest = staging.joinpath(*rel.parts)
                dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
                h, n = hashlib.sha256(), 0
                fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
                with os.fdopen(fd, "wb") as out:
                    for block in iter(lambda: src.read(1 << 20), b""):
                        h.update(block)
                        n += len(block)
                        out.write(block)
                seen[key] = {"sha256": h.hexdigest(), "size": n}
        dec.drain()
    if manifest is None or not isinstance(manifest.get("files"), dict):
        raise BackupError("archive has no manifest")
    if manifest["files"] != seen:
        raise BackupError("archive content does not match its manifest")
    if "hub.db" not in seen:
        raise BackupError("archive has no database")
    con = sqlite3.connect(f"file:{staging / 'hub.db'}?mode=ro", uri=True)
    try:
        if con.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
            raise BackupError("the archived database fails SQLite's integrity check")
        schema = int(con.execute("PRAGMA user_version").fetchone()[0])
    finally:
        con.close()
    if schema != dec.header.get("schema"):
        raise BackupError("archived database schema does not match the archive header")
    return dec.header, manifest


def _db_counts(db: Path) -> dict:
    con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    try:
        out = {}
        for table in ("assets", "albums", "clients", "hidden_tombstones"):
            try:
                out[table] = int(con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0])
            except sqlite3.OperationalError:
                out[table] = None
        return out
    finally:
        con.close()


def verify_archive(archive: Path, identity_path: Path, scratch: Path, *, data_dir: Path | None = None) -> dict:
    """Restore drill: decrypt and unpack into a scratch directory, verify everything, report counts, delete it."""
    identity = load_identity(identity_path, data_dir=data_dir, archive=archive)
    staging = scratch / f".verify-{os.getpid()}-{time.time_ns()}"
    try:
        header, manifest = _extract(archive, identity, staging)
        counts = _db_counts(staging / "hub.db")
    finally:
        shutil.rmtree(staging, ignore_errors=True)
    return {"created_at": header.get("created_at"), "hub_version": header.get("hub_version"),
            "schema": header.get("schema"), "files": len(manifest["files"]),
            "payload_bytes": sum(v["size"] for v in manifest["files"].values()), "counts": counts}


RESTORED = ("hub.db", *DIRS)
LIVE_EXTRAS = ("hub.db-wal", "hub.db-shm")


def restore_archive(archive: Path, identity_path: Path, data_dir: Path, *, force: bool = False) -> dict:
    """Restore into data_dir. The hub must be stopped. Existing data is refused unless force=True; it is then moved
    to data_dir/.pre-restore-<ts>/ (same volume), never deleted."""
    identity = load_identity(identity_path, data_dir=data_dir, archive=archive)
    data_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    existing = [n for n in (*RESTORED, *LIVE_EXTRAS) if (data_dir / n).exists()]
    if existing and not force:
        raise BackupError("the data directory already holds hub data; stop the hub and pass --force to replace it "
                          "(the current data is kept in .pre-restore-<timestamp>/)")
    ts = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    staging = data_dir / f".restore-{ts}-{os.getpid()}"
    try:
        header, manifest = _extract(archive, identity, staging)
    except BaseException:
        shutil.rmtree(staging, ignore_errors=True)
        raise
    kept = None
    if existing:
        kept = data_dir / f".pre-restore-{ts}"
        kept.mkdir(mode=0o700)
        for n in existing:
            os.replace(data_dir / n, kept / n)
    for n in RESTORED:
        src = staging / n
        if src.exists():
            os.replace(src, data_dir / n)
    for n in DIRS:
        (data_dir / n).mkdir(mode=0o700, exist_ok=True)
    shutil.rmtree(staging, ignore_errors=True)
    for p in [data_dir, *(data_dir / d for d in DIRS)]:
        os.chmod(p, 0o700)
    for p in (data_dir / "tls").iterdir():
        if p.is_file():
            os.chmod(p, stat.S_IRUSR | stat.S_IWUSR)
    os.chmod(data_dir / "hub.db", 0o600)
    return {"created_at": header.get("created_at"), "hub_version": header.get("hub_version"),
            "schema": header.get("schema"), "files": len(manifest["files"]),
            "previous_data": str(kept) if kept else None, "counts": _db_counts(data_dir / "hub.db")}
