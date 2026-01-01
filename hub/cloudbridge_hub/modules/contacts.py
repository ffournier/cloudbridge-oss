# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

"""Contacts module (read-only): Contacts.framework people, organisations and groups, cached on the hub
(docs/modules/APPLE_MODULES.md §5.3). No notes (restricted entitlement), no images in v1."""

from __future__ import annotations

import json
import re
import sqlite3
from typing import Annotated, Literal

from fastapi import APIRouter, Query
from pydantic import Field, field_validator

from .apple import AppleModuleSpec, Collection, In, SyncChunk, b64_cursor, fold, read_cursor, require_opaque

DEFAULT_LIMIT, MAX_LIMIT = 200, 500
Name = Annotated[str | None, Field(max_length=256)]


class LabeledIn(In):
    label: str | None = Field(default=None, max_length=256)
    value: str = Field(max_length=256)


class AddressIn(In):
    label: str | None = Field(default=None, max_length=256)
    street: str | None = Field(default=None, max_length=256)
    city: str | None = Field(default=None, max_length=256)
    region: str | None = Field(default=None, max_length=256)
    postal_code: str | None = Field(default=None, max_length=256)
    country: str | None = Field(default=None, max_length=256)


class GroupIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    name: str = Field(max_length=256)


class ContactIn(In):
    id: str = Field(pattern=r"^[0-9a-f]{32}$")
    kind: Literal["person", "organization"] = "person"
    given_name: Name = None
    middle_name: Name = None
    family_name: Name = None
    nickname: Name = None
    organization: Name = None
    department: Name = None
    job_title: Name = None
    phones: list[LabeledIn] = Field(default_factory=list, max_length=10)
    emails: list[LabeledIn] = Field(default_factory=list, max_length=10)
    addresses: list[AddressIn] = Field(default_factory=list, max_length=10)
    urls: list[LabeledIn] = Field(default_factory=list, max_length=10)
    birthday: str | None = None
    group_ids: list[str] = Field(default_factory=list, max_length=50)

    @field_validator("birthday")
    @classmethod
    def _birthday(cls, v):
        # Full date, or month-day only when the year is unknown (vCard style "--MM-DD").
        if v is not None and not re.fullmatch(r"(\d{4}|-)-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])", v):
            raise ValueError("birthday must be YYYY-MM-DD or --MM-DD")
        return v

    @field_validator("group_ids")
    @classmethod
    def _groups(cls, v):
        if any(not isinstance(g, str) or not re.fullmatch(r"[0-9a-f]{32}", g) for g in v):
            raise ValueError("group ids must be opaque ids")
        return v


class ContactsChunk(SyncChunk):
    groups: list[GroupIn] = Field(default_factory=list)
    contacts: list[ContactIn] = Field(default_factory=list)


SCHEMA = (
    "CREATE TABLE IF NOT EXISTS contacts_contacts (id TEXT PRIMARY KEY, kind TEXT NOT NULL, given_name TEXT, "
    "middle_name TEXT, family_name TEXT, nickname TEXT, organization TEXT, department TEXT, job_title TEXT, "
    "display_name TEXT NOT NULL, sort_name TEXT NOT NULL, section TEXT NOT NULL, phones TEXT NOT NULL, "
    "emails TEXT NOT NULL, addresses TEXT NOT NULL, urls TEXT NOT NULL, birthday TEXT, search TEXT NOT NULL, "
    "sync_id TEXT NOT NULL, updated_at TEXT NOT NULL)",
    "CREATE INDEX IF NOT EXISTS contacts_sort ON contacts_contacts(sort_name, id)",
    "CREATE TABLE IF NOT EXISTS contacts_groups (id TEXT PRIMARY KEY, name TEXT NOT NULL, sync_id TEXT NOT NULL, "
    "updated_at TEXT NOT NULL)",
    "CREATE TABLE IF NOT EXISTS contacts_members (group_id TEXT NOT NULL, contact_id TEXT NOT NULL, "
    "sync_id TEXT NOT NULL, PRIMARY KEY (group_id, contact_id))",
    "CREATE INDEX IF NOT EXISTS contacts_members_contact ON contacts_members(contact_id)",
)


def _clean(*parts: str | None) -> list[str]:
    return [p.strip() for p in parts if p and p.strip()]


def display_name(c: ContactIn) -> str:
    if c.kind == "organization" and c.organization:
        return c.organization.strip()
    name = " ".join(_clean(c.given_name, c.middle_name, c.family_name))
    for candidate in (name, c.organization, c.nickname, *(e.value for e in c.emails), *(p.value for p in c.phones)):
        if candidate and candidate.strip():
            return candidate.strip()
    return "No name"


def sort_name(c: ContactIn) -> str:
    """Family name first (Contacts' default "Last, First" sort), organisation for companies."""
    if c.kind == "organization" and c.organization:
        key = c.organization
    else:
        key = " ".join(_clean(c.family_name, c.given_name, c.middle_name)) or display_name(c)
    return fold(key.strip())


def section_of(sort: str) -> str:
    ch = sort[:1].upper()
    return ch if "A" <= ch <= "Z" else "#"


def search_text(c: ContactIn) -> str:
    digits = [re.sub(r"\D", "", p.value) for p in c.phones]
    parts = _clean(c.given_name, c.middle_name, c.family_name, c.nickname, c.organization, c.department,
                   c.job_title, *(e.value for e in c.emails))
    return fold(" ".join(parts)) + " " + " ".join(d for d in digits if d)


def _dump(items) -> str:
    return json.dumps([i.model_dump() for i in items], separators=(",", ":"), ensure_ascii=False)


def _contact_row(c: ContactIn) -> dict:
    sn = sort_name(c)
    return {"id": c.id, "kind": c.kind, "given_name": c.given_name, "middle_name": c.middle_name,
            "family_name": c.family_name, "nickname": c.nickname, "organization": c.organization,
            "department": c.department, "job_title": c.job_title, "display_name": display_name(c),
            "sort_name": sn, "section": section_of(sn), "phones": _dump(c.phones), "emails": _dump(c.emails),
            "addresses": _dump(c.addresses), "urls": _dump(c.urls), "birthday": c.birthday,
            "search": search_text(c)}


def _group_row(g: GroupIn) -> dict:
    return {"id": g.id, "name": g.name}


def _members(c: sqlite3.Connection, body: ContactsChunk, sync_id: str, now: str) -> None:
    """Each contact in the chunk carries its complete group list: replace that contact's memberships."""
    for ct in body.contacts:
        c.execute("DELETE FROM contacts_members WHERE contact_id=?", (ct.id,))
        c.executemany("INSERT OR REPLACE INTO contacts_members(group_id, contact_id, sync_id) VALUES(?,?,?)",
                      [(g, ct.id, sync_id) for g in dict.fromkeys(ct.group_ids)])


def _counts(c: sqlite3.Connection) -> dict:
    return {"contacts": c.execute("SELECT COUNT(*) FROM contacts_contacts").fetchone()[0],
            "groups": c.execute("SELECT COUNT(*) FROM contacts_groups").fetchone()[0]}


def summary_out(r: sqlite3.Row) -> dict:
    phones, emails = json.loads(r["phones"]), json.loads(r["emails"])
    return {"id": r["id"], "display_name": r["display_name"], "given_name": r["given_name"],
            "family_name": r["family_name"], "organization": r["organization"], "kind": r["kind"],
            "section": r["section"], "primary_phone": phones[0]["value"] if phones else None,
            "primary_email": emails[0]["value"] if emails else None}


def _like_escape(q: str) -> str:
    return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


def _routes(dev: APIRouter, ctx, guard) -> None:
    db, err = ctx.db, ctx.err

    @dev.get("/contacts")
    async def contacts(q: str | None = Query(default=None, max_length=100), group_id: str | None = None,
                       cursor: str | None = None, limit: int = DEFAULT_LIMIT):
        guard()
        if not 1 <= limit <= MAX_LIMIT:
            raise err(400, "invalid", f"limit must be 1..{MAX_LIMIT}")
        where, params = [], []
        if q and q.strip():
            for term in fold(q).split():
                digits = re.sub(r"\D", "", term)
                # A term matches folded text anywhere; a phone-like term also matches the digits-only phone text.
                if digits and len(digits) >= 3 and len(digits) >= len(term) - 3:
                    where.append("(c.search LIKE ? ESCAPE '\\' OR c.search LIKE ? ESCAPE '\\')")
                    params += [f"%{_like_escape(term)}%", f"%{digits}%"]
                else:
                    where.append("c.search LIKE ? ESCAPE '\\'")
                    params.append(f"%{_like_escape(term)}%")
        if group_id is not None:
            where.append("EXISTS (SELECT 1 FROM contacts_members m WHERE m.contact_id=c.id AND m.group_id=?)")
            params.append(require_opaque(group_id, err, "group_id"))
        cur = read_cursor(cursor, err)
        if cur is not None:
            if not (isinstance(cur, list) and len(cur) == 2 and all(isinstance(x, str) for x in cur)):
                raise err(400, "invalid", "invalid cursor")
            where.append("(c.sort_name > ? OR (c.sort_name = ? AND c.id > ?))")
            params += [cur[0], cur[0], cur[1]]
        sql = "SELECT c.* FROM contacts_contacts c"
        if where:
            sql += " WHERE " + " AND ".join(where)
        sql += " ORDER BY c.sort_name, c.id LIMIT ?"
        rows = db.all(sql, params + [limit + 1])
        page = rows[:limit]
        nxt = b64_cursor([page[-1]["sort_name"], page[-1]["id"]]) if len(rows) > limit else None
        return {"items": [summary_out(r) for r in page], "next_cursor": nxt}

    @dev.get("/contacts/{contact_id}")
    async def contact(contact_id: str):
        guard()
        require_opaque(contact_id, err, "contact id")
        r = db.one("SELECT * FROM contacts_contacts WHERE id=?", (contact_id,))
        if r is None:
            raise err(404, "not_found", "contact not found")
        groups = [g["group_id"] for g in db.all(
            "SELECT m.group_id FROM contacts_members m JOIN contacts_groups g ON g.id=m.group_id "
            "WHERE m.contact_id=? ORDER BY g.name COLLATE NOCASE", (contact_id,))]
        return {"id": r["id"], "kind": r["kind"], "display_name": r["display_name"], "section": r["section"],
                "given_name": r["given_name"], "middle_name": r["middle_name"], "family_name": r["family_name"],
                "nickname": r["nickname"], "organization": r["organization"], "department": r["department"],
                "job_title": r["job_title"], "phones": json.loads(r["phones"]), "emails": json.loads(r["emails"]),
                "addresses": json.loads(r["addresses"]), "urls": json.loads(r["urls"]), "birthday": r["birthday"],
                "group_ids": groups}

    @dev.get("/groups")
    async def groups():
        guard()
        rows = db.all("SELECT g.id, g.name, (SELECT COUNT(*) FROM contacts_members m JOIN contacts_contacts c "
                      "ON c.id=m.contact_id WHERE m.group_id=g.id) AS n FROM contacts_groups g "
                      "ORDER BY g.name COLLATE NOCASE, g.id")
        return {"groups": [{"id": r["id"], "name": r["name"], "member_count": r["n"]} for r in rows]}


SPEC = AppleModuleSpec(
    id="contacts",
    chunk_model=ContactsChunk,
    collections=(Collection("groups", "contacts_groups", _group_row),
                 Collection("contacts", "contacts_contacts", _contact_row)),
    schema=SCHEMA,
    extra_tables=("contacts_members",),
    counts=_counts,
    after_upsert=_members,
    device_routes=_routes,
)
