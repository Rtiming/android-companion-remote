# SPDX-License-Identifier: AGPL-3.0-only
"""Owner-selected file mailbox client. Bounded memory; stable ID and resumable IO."""

import base64
import hashlib
import json
import os
import re
import stat
import uuid

LIMIT = 512 * 1024**2  # KEEP IN SYNC: FilePolicy.kt / rtime_mobile_files.py
CHUNK = 256 * 1024


def digest(path):
    with path.open("rb") as stream:
        sha = hashlib.sha256()
        for data in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(data)
        return sha.hexdigest()


def atomic_record(path, row):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    temp = path.with_suffix(".new")
    fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "w") as stream:
        json.dump(row, stream, ensure_ascii=False)
        stream.flush()
        os.fsync(stream.fileno())
    os.replace(temp, path)


def run(client, args, api):
    def request(action, **body):
        return client.request("files/" + action, dict(device=client.device, **body))

    if args.action == "received":
        return request("list")
    if args.action == "send":
        source = args.source.resolve(strict=True)
        info = source.stat()
        if not stat.S_ISREG(info.st_mode) or info.st_size > LIMIT:
            raise ValueError("Choose a regular file no larger than 512MiB")
        sha = digest(source)
        name = args.name or source.name
        if (
            not name.strip()
            or name.strip() != name
            or name in {".", ".."}
            or len(name) > 180
            or any(ord(c) < 32 or ord(c) == 127 or c in "/\\" for c in name)
        ):
            raise ValueError("Invalid file name")
        if not args.approve:
            return dict(
                approved=False,
                name=name,
                bytes=info.st_size,
                sha256=sha,
                next="review_then_supply_approve",
            )
        identity = args.resume or uuid.uuid4().hex
        if not re.fullmatch(r"[a-f0-9]{32}", identity):
            raise ValueError("Invalid transfer ID")
        state = args.plans / "mailbox" / (identity + ".json")
        row = dict(
            id=identity,
            endpoint=client.endpoint,
            device=client.device,
            source=str(source),
            name=name,
            bytes=info.st_size,
            sha256=sha,
        )
        if args.resume:
            if api.private_json(state) != row:
                raise ValueError("Resume source, endpoint or file identity changed")
        else:
            api.private_write(state, json.dumps(row).encode())
        try:
            opened = request(
                "open", **{k: row[k] for k in ("id", "name", "bytes", "sha256")}
            )
            offset = opened["offset"]
            if type(offset) is not int or not 0 <= offset <= info.st_size:
                raise ValueError("Invalid server offset")
            with source.open("rb") as stream:
                stream.seek(offset)
                while offset < info.st_size:
                    data = stream.read(min(CHUNK, info.st_size - offset))
                    if not data:
                        raise ValueError("Source changed during transfer")
                    answer = request(
                        "chunk",
                        id=identity,
                        offset=offset,
                        data=base64.b64encode(data).decode(),
                        sha256=hashlib.sha256(data).hexdigest(),
                    )
                    if answer["offset"] != offset + len(data):
                        raise ValueError("Invalid server offset")
                    offset += len(data)
            if source.stat().st_size != info.st_size or digest(source) != sha:
                raise ValueError("Source changed during transfer")
            result = request("complete", id=identity)
            if (
                result["state"] != "ready"
                or result["sha256"] != sha
                or result["bytes"] != info.st_size
            ):
                raise ValueError("Final receipt mismatch")
            return dict(result, next="在手机文件收发页刷新，并选择保存到下载目录")
        except (OSError, ValueError) as error:
            raise ValueError(
                f"{error}; transfer ID: {identity}; resume this ID with the same source"
            ) from None
    if args.action == "delete-received":
        if not args.approve:
            return dict(approved=False, id=args.id, next="review_then_supply_approve")
        return request("delete", id=args.id)
    if args.action != "fetch" or not re.fullmatch(r"[a-f0-9]{32}", args.id):
        raise ValueError("Invalid file operation or ID")
    row = request("status", id=args.id)
    if (
        row["state"] != "ready"
        or row["direction"] != "from_phone"
        or not 0 <= row["bytes"] <= LIMIT
        or not re.fullmatch(r"[a-f0-9]{64}", row["sha256"])
    ):
        raise ValueError("Selected phone file is not complete")
    out = args.out.absolute()
    part = out.with_name(out.name + ".rtime-" + args.id + ".part")
    record = part.with_suffix(".json")
    binding = dict(
        id=args.id,
        endpoint=client.endpoint,
        device=client.device,
        out=str(out),
        bytes=row["bytes"],
        sha256=row["sha256"],
    )
    if out.exists() or out.is_symlink():
        if (
            args.resume
            and api.private_json(record) == binding
            and out.is_file()
            and not out.is_symlink()
            and digest(out) == row["sha256"]
        ):
            return dict(
                id=args.id,
                complete=True,
                bytes=row["bytes"],
                sha256=row["sha256"],
                path=str(out),
            )
        raise ValueError("Destination already exists")
    if args.resume:
        if api.private_json(record) != binding:
            raise ValueError("Resume binding changed")
        fd = os.open(part, os.O_RDWR | os.O_NOFOLLOW)
    else:
        if record.exists():
            raise ValueError("Original transfer record exists; resume it")
        fd = os.open(part, os.O_RDWR | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        api.private_write(record, json.dumps(binding).encode())
    with os.fdopen(fd, "r+b") as stream:
        offset = stream.seek(0, os.SEEK_END)
        if offset > row["bytes"]:
            raise ValueError("Partial file exceeds source")
        while offset < row["bytes"]:
            answer = request("read", id=args.id, offset=offset)
            data = base64.b64decode(answer["data"], validate=True)
            if (
                not data
                or len(data) > CHUNK
                or answer["id"] != args.id
                or answer["offset"] != offset
                or answer["next"] != offset + len(data)
                or offset + len(data) > row["bytes"]
                or hashlib.sha256(data).hexdigest() != answer["sha256"]
            ):
                raise ValueError("Chunk mismatch; original partial file retained")
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
            offset += len(data)
    if digest(part) != row["sha256"] or request("status", id=args.id) != row:
        raise ValueError("Final file mismatch; original partial file retained")
    os.link(part, out)
    part.unlink()
    return dict(
        id=args.id,
        complete=True,
        bytes=row["bytes"],
        sha256=row["sha256"],
        path=str(out),
    )
