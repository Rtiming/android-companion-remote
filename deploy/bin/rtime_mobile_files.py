# SPDX-License-Identifier: AGPL-3.0-only
"""Private, restartable, bounded file mailbox. No paths supplied by clients."""

import base64
import hashlib
import json
import os
import re
import threading
import time
from pathlib import Path

LIMIT = 512 * 1024**2  # KEEP IN SYNC: FilePolicy.kt / file_mailbox.py
CHUNK = 256 * 1024
BUDGET = 4 * 1024**3
RETENTION = 7 * 86400


class FileRefused(ValueError):
    pass


def need(value):
    if not value:
        raise FileRefused("invalid_file_request")


class FileInbox:
    def __init__(self, directory, clock=time.time):
        self.root = Path(directory)
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        need(not self.root.is_symlink() and self.root.stat().st_uid == os.getuid())
        os.chmod(self.root, 0o700)
        self.clock, self.lock = clock, threading.RLock()
        self.last_sweep = 0

    def expire_if_due(self):
        if self.clock() - self.last_sweep < 600 or not self.lock.acquire(
            blocking=False
        ):
            return
        try:
            self.rows()
        finally:
            self.last_sweep = self.clock()
            self.lock.release()

    def path(self, identity, suffix):
        need(isinstance(identity, str) and re.fullmatch(r"[a-f0-9]{32}", identity))
        return self.root / (identity + suffix)

    def read_meta(self, identity):
        path = self.path(identity, ".json")
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "r") as stream:
            return json.load(stream)

    def save(self, row):
        path = self.path(row["id"], ".json")
        temp = self.path(row["id"], ".new")
        with os.fdopen(
            os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600),
            "w",
        ) as stream:
            json.dump(row, stream, ensure_ascii=False)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temp, path)
        fd = os.open(self.root, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)

    def rows(self):
        rows = []
        for path in self.root.glob("*.json"):
            row = self.read_meta(path.stem)
            if self.clock() - row["created"] > RETENTION:
                self.remove(row["id"])
            else:
                rows.append(row)
        return rows

    def remove(self, identity):
        for suffix in (".part", ".json", ".new"):
            self.path(identity, suffix).unlink(missing_ok=True)

    @staticmethod
    def public(row):
        return {
            key: row[key]
            for key in (
                "id",
                "name",
                "bytes",
                "sha256",
                "direction",
                "offset",
                "state",
                "created",
            )
        }

    def dispatch(self, role, device, action, body):
        with self.lock:
            need(role in {"device", "operator"})
            need(isinstance(body, dict))
            rows = self.rows()
            if action == "list":
                need(not body)
                return {
                    "files": [
                        self.public(r)
                        for r in sorted(rows, key=lambda r: r["created"], reverse=True)
                        if r["device"] == device and r["state"] != "deleted"
                    ]
                }
            identity = body.get("id")
            self.path(identity, ".part")
            sending = "from_phone" if role == "device" else "to_phone"
            if action == "open":
                need(set(body) == {"id", "name", "bytes", "sha256"})
                need(
                    isinstance(body["name"], str)
                    and 0 < len(body["name"]) <= 180
                    and body["name"].strip() == body["name"]
                )
                need(
                    body["name"] not in {".", ".."}
                    and not any(
                        ord(c) < 32 or ord(c) == 127 or c in "/\\" for c in body["name"]
                    )
                )
                need(type(body["bytes"]) is int and 0 <= body["bytes"] <= LIMIT)
                need(
                    isinstance(body["sha256"], str)
                    and re.fullmatch(r"[a-f0-9]{64}", body["sha256"])
                )
                previous = next((r for r in rows if r["id"] == identity), None)
                if previous:
                    need(
                        previous["state"] != "deleted"
                        and previous["device"] == device
                        and previous["direction"] == sending
                        and all(previous[k] == body[k] for k in body)
                    )
                    return self.public(previous)
                need(
                    len(rows) < 256
                    and sum(r["bytes"] for r in rows) + body["bytes"] <= BUDGET
                )
                need(sum(r["state"] == "partial" for r in rows) < 8)
                row = dict(
                    body,
                    device=device,
                    direction=sending,
                    offset=0,
                    state="partial",
                    created=self.clock(),
                )
                # A crash before metadata publication leaves an unowned empty part; the
                # same ID can recover it, but no other ID can address that path.
                fd = os.open(
                    self.path(identity, ".part"),
                    os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW,
                    0o600,
                )
                os.close(fd)
                self.save(row)
                return self.public(row)
            row = next(
                (r for r in rows if r["id"] == identity and r["device"] == device), None
            )
            if action == "delete":
                need(set(body) == {"id"})
                existing = next((r for r in rows if r["id"] == identity), None)
                need(existing is None or existing["device"] == device)
                need(existing is not None or len(rows) < 256)
                if existing is None or existing["state"] != "deleted":
                    # Persist cancellation before unlink: a late original open
                    # cannot resurrect a transfer after an unknown delete reply.
                    self.save(
                        dict(
                            id=identity,
                            device=device,
                            name="",
                            bytes=0,
                            sha256="0" * 64,
                            direction=sending,
                            offset=0,
                            state="deleted",
                            created=self.clock(),
                        )
                    )
                self.path(identity, ".part").unlink(missing_ok=True)
                return {"deleted": True, "id": identity}
            need(row is not None)
            if action == "status":
                need(set(body) == {"id"})
                return self.public(row)
            if action == "read":
                need(
                    set(body) == {"id", "offset"}
                    and row["direction"] != sending
                    and row["state"] == "ready"
                )
                offset = body["offset"]
                need(type(offset) is int and 0 <= offset <= row["bytes"])
                with os.fdopen(
                    os.open(self.path(identity, ".part"), os.O_RDONLY | os.O_NOFOLLOW),
                    "rb",
                ) as stream:
                    need(os.fstat(stream.fileno()).st_size == row["bytes"])
                    stream.seek(offset)
                    data = stream.read(CHUNK)
                return {
                    "id": identity,
                    "offset": offset,
                    "next": offset + len(data),
                    "data": base64.b64encode(data).decode(),
                    "sha256": hashlib.sha256(data).hexdigest(),
                    "eof": offset + len(data) == row["bytes"],
                }
            need(row["direction"] == sending)
            if action == "chunk":
                need(set(body) == {"id", "offset", "data", "sha256"})
                need(
                    type(body["offset"]) is int and 0 <= body["offset"] <= row["offset"]
                )
                need(
                    isinstance(body["data"], str)
                    and len(body["data"]) <= 4 * ((CHUNK + 2) // 3)
                )
                try:
                    data = base64.b64decode(body["data"], validate=True)
                except ValueError:
                    raise FileRefused("invalid_file_request") from None
                need(
                    0 < len(data) <= CHUNK
                    and body["offset"] + len(data) <= row["bytes"]
                    and hashlib.sha256(data).hexdigest() == body["sha256"]
                )
                with os.fdopen(
                    os.open(self.path(identity, ".part"), os.O_RDWR | os.O_NOFOLLOW),
                    "r+b",
                ) as stream:
                    need(os.fstat(stream.fileno()).st_size >= row["offset"])
                    stream.seek(body["offset"])
                    if body["offset"] < row["offset"] or row["state"] == "ready":
                        need(
                            body["offset"] + len(data) <= row["offset"]
                            and stream.read(len(data)) == data
                        )
                    else:
                        stream.truncate(row["offset"])
                        stream.write(data)
                        stream.flush()
                        os.fsync(stream.fileno())
                        row["offset"] += len(data)
                        self.save(row)
                return self.public(row)
            if action == "complete":
                need(set(body) == {"id"} and row["offset"] == row["bytes"])
                digest = hashlib.sha256()
                with os.fdopen(
                    os.open(self.path(identity, ".part"), os.O_RDONLY | os.O_NOFOLLOW),
                    "rb",
                ) as stream:
                    need(os.fstat(stream.fileno()).st_size == row["bytes"])
                    for data in iter(lambda: stream.read(1024 * 1024), b""):
                        digest.update(data)
                need(digest.hexdigest() == row["sha256"])
                row["state"] = "ready"
                self.save(row)
                return self.public(row)
            raise FileRefused("file_route_not_allowed")
