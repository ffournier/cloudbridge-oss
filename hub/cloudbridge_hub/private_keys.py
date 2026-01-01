# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Per-device Hidden album keys (docs/api-reference.md section 5a, docs/architecture.md sections 2 and 8).

A device registers, at pairing and only then, the public half of a dedicated Android Keystore key that can be used
ONLY after a strong biometric (fingerprint/face, never the device PIN, pattern or password) and that Android deletes
when a biometric is enrolled. A private session is opened only with a signature by that key; the step-up key of
section 5b (which also accepts the device credential) is never accepted for it.

Schema: module-style migration `private` v1 (the convention of docs/MODULES.md section 4: the applied version is kv
`module_schema:private`, every table is named `private_*`). The core schema stays v5; nothing existing is altered.

- table `private_keys(client_id PRIMARY KEY -> clients(id) ON DELETE CASCADE, public_key, created_at)`: the base64
  SPKI DER of an EC P-256 key. A public key, never a secret, but it is still never logged.
- trigger `private_keys_drop_on_revoke`: revoking a client (any code path, any hub version, including a rolled-back
  hub that knows nothing about this table) deletes its key in the same statement.
- trigger `private_keys_insert_guard`: a key can be inserted only for an existing, unrevoked device client that has
  none yet (so not even INSERT OR REPLACE can swap a key).
- trigger `private_keys_immutable`: no UPDATE, ever. There is no route that adds or replaces a key after pairing:
  re-pairing (a new client id) is the only way to get a new one.

Future migrations: a migration that rebuilds `clients` (create, copy, drop, rename) drops the trigger on it and, through
the foreign key, the keys. It must recreate `private_keys_drop_on_revoke` (and keep the keys) explicitly.

Rollback: an older hub opens the database unchanged (it does not read the table; the triggers keep working under it).
Under an older hub, though, the Hidden album would again accept the step-up key: roll the hub back only together with
`CB_PRIVATE_GALLERY_ENABLED=false`. To remove the schema entirely (after a backup): `DROP TRIGGER
private_keys_drop_on_revoke; DROP TRIGGER private_keys_insert_guard; DROP TRIGGER private_keys_immutable; DROP TABLE
private_keys; DELETE FROM kv WHERE key='module_schema:private';` (docs/HUB_OPERATIONS.md).
"""

from __future__ import annotations

import base64
import sqlite3

from .modules import HubModule, ModuleRegistry
from .modules import run_migrations as _run_migrations

MODULE_ID = "private"
SCHEMA_VERSION = 1

_SCHEMA_V1 = (
    """CREATE TABLE IF NOT EXISTS private_keys (
        client_id TEXT PRIMARY KEY REFERENCES clients(id) ON DELETE CASCADE,
        public_key TEXT NOT NULL,
        created_at TEXT NOT NULL
    ) WITHOUT ROWID""",
    """CREATE TRIGGER IF NOT EXISTS private_keys_drop_on_revoke AFTER UPDATE OF revoked_at ON clients
        WHEN NEW.revoked_at IS NOT NULL
        BEGIN DELETE FROM private_keys WHERE client_id = NEW.id; END""",
    """CREATE TRIGGER IF NOT EXISTS private_keys_insert_guard BEFORE INSERT ON private_keys
        WHEN NOT EXISTS (SELECT 1 FROM clients WHERE id = NEW.client_id AND role = 'device' AND revoked_at IS NULL)
          OR EXISTS (SELECT 1 FROM private_keys WHERE client_id = NEW.client_id)
        BEGIN SELECT RAISE(ABORT, 'private key refused'); END""",
    """CREATE TRIGGER IF NOT EXISTS private_keys_immutable BEFORE UPDATE ON private_keys
        BEGIN SELECT RAISE(ABORT, 'private keys are set only at pairing'); END""",
)


def migrate(c: sqlite3.Connection, from_version: int) -> None:
    if from_version < 1:
        for stmt in _SCHEMA_V1:
            c.execute(stmt)


def run_migration(db) -> list[tuple[str, int, int]]:
    """Applies the `private` schema with the module migration runner (one transaction, kv `module_schema:private`,
    table names checked). Runs at every hub start, whatever modules are registered: pairing must always be able to
    store a key. Returns what was applied, for the `module_migrated` audit line."""
    registry = ModuleRegistry()
    registry.register(HubModule(id=MODULE_ID, schema_version=SCHEMA_VERSION, migrate=migrate))
    return _run_migrations(db, registry)


def insert_at_pairing(c: sqlite3.Connection, client_id: str, der: bytes, created_at: str) -> None:
    """The only writer of `private_keys`: called by POST /api/v1/pair inside the transaction that consumes the code and
    creates the client. `der` was validated by app.parse_stepup_key (canonical SPKI DER of an EC P-256 key)."""
    c.execute("INSERT INTO private_keys(client_id, public_key, created_at) VALUES(?,?,?)",
              (client_id, base64.b64encode(der).decode(), created_at))


def key_for(db, client_id: str) -> str | None:
    """The registered key (base64 SPKI DER) of an unrevoked device, or None."""
    row = db.one("SELECT k.public_key FROM private_keys k JOIN clients c ON c.id = k.client_id "
                 "WHERE k.client_id = ? AND c.revoked_at IS NULL", (client_id,))
    return row["public_key"] if row is not None else None
