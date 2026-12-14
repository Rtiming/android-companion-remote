#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Owner's typed mobile UI client. Plans and receipts never auto-replay an action."""

from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import ssl
import stat
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path
from types import SimpleNamespace


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def private_json(path):
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600:
        raise ValueError(
            "Configuration and plan files must be regular private files (0600)"
        )
    if hasattr(os, "getuid") and info.st_uid != os.getuid():
        raise ValueError("Configuration owner mismatch")
    return json.loads(path.read_text(encoding="utf-8"))


class Client:
    # 入口按来源IP限流5r/s，连续文件分块也经过同一节流。
    request_interval = 0.2

    def __init__(self, config):
        endpoint = urllib.parse.urlsplit(config["endpoint"])
        if (
            endpoint.scheme != "https"
            or not endpoint.hostname
            or endpoint.username
            or endpoint.password
            or endpoint.query
            or endpoint.fragment
            or endpoint.path not in ("", "/")
        ):
            raise ValueError("Endpoint must be an HTTPS origin")
        self.endpoint = config["endpoint"].rstrip("/")
        self.token, self.device = config["token"], config["device"]
        self.next_request_at = 0.0
        context = ssl.create_default_context()
        try:
            import certifi
        except ImportError:
            pass
        else:
            context.load_verify_locations(certifi.where())
        self.opener = urllib.request.build_opener(
            NoRedirect(), urllib.request.HTTPSHandler(context=context)
        )

    def request(self, operation, body, *, deadline=None):
        request = urllib.request.Request(
            self.endpoint + "/v1/operator/" + operation,
            data=json.dumps(body, ensure_ascii=False).encode(),
            method="POST",
            headers={
                "Authorization": "Bearer " + self.token,
                "Content-Type": "application/json",
            },
        )
        delay = self.next_request_at - time.monotonic()
        if delay > 0:
            if deadline is not None and time.monotonic() + delay >= deadline:
                raise ValueError("Status query deadline")
            time.sleep(delay)
        now = time.monotonic()
        timeout = 30 if deadline is None else min(30, deadline - now)
        if timeout <= 0:
            raise ValueError("Status query deadline")
        self.next_request_at = now + self.request_interval
        try:
            with self.opener.open(request, timeout=timeout) as response:
                payload = response.read(2 * 1024 * 1024 + 1)
                if len(payload) > 2 * 1024 * 1024:
                    raise ValueError("Response too large")
                return json.loads(payload)
        except urllib.error.HTTPError as error:
            # Never print raw response bodies, request headers or credentials.
            raise ValueError(
                f"Remote endpoint refused request: HTTP {error.code}"
            ) from None
        except (OSError, urllib.error.URLError):
            if operation == "status":
                raise ValueError("控制端未能读取中继状态，设备在线情况未知。") from None
            raise ValueError(
                "Connection failed; outcome unknown. Query the same command ID; do not replay."
            ) from None

    def active(self, include_inactive=False, capability=None):
        status = self.request("status", {})
        device = next(
            (d for d in status["devices"] if d["device"] == self.device),
            None,
        )
        headless_ok = bool(
            device
            and device.get("headless_active")
            and capability in command_catalog().SCREEN_OFF_CAPABILITIES
        )
        if device is None or (
            not device["active"] and not headless_ok and not include_inactive
        ):
            row = device or {}
            state = row.get("availability", "unseen")
            guidance = command_catalog().connection_status(row)["guidance"]
            raise ValueError(f"Phone cannot accept commands: {state}. {guidance}")
        if device["session"] is None:
            raise ValueError("Phone has not reported an activation to this relay")
        return dict(epoch=status["epoch"], session=device["session"])


def private_write(path, data):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as stream:
        stream.write(data)


class CommandError(ValueError):
    def __init__(self, error, command_id):
        self.command_id = command_id
        super().__init__(
            f"{error} Command ID: {command_id}; use result, never repeat the action."
        )


def prepare_plan(client, plans, capability, arguments):
    """先保留原ID，网络结果未知或进程中断后仍能查回执。"""
    if capability in {"device.app_info", "device.auth_status", "device.app_crashes"}:
        status = client.request("status", {})
        current = next(
            (row for row in status["devices"] if row["device"] == client.device), {}
        )
        age = current.get("health_age_seconds")
        if not isinstance(age, (int, float)) or not 0 <= age <= 150:
            raise ValueError(
                "health_unknown: run doctor before application diagnostics"
            )
        if (current.get("health") or {}).get("version_code", 0) < 14:
            raise ValueError(
                "remote_update_required: application diagnostics need remote code 14"
            )
    body = dict(
        device=client.device,
        id=uuid.uuid4().hex,
        capability=capability,
        args=arguments,
        **(
            client.active(capability=capability)
            if isinstance(Client, type) and isinstance(client, Client)
            else client.active()
        ),
    )
    record = {
        key: body[key] for key in ("device", "epoch", "session", "id", "capability")
    }
    private_write(
        plans / (body["id"] + ".json"),
        json.dumps(dict(record, endpoint=client.endpoint)).encode(),
    )
    return body


def typed_command(client, plans, capability, arguments, *, wait=35, journal=None):
    """Exactly one plan/apply; polling reuses its durable ID, including timeouts."""
    body = prepare_plan(client, plans, capability, arguments)
    if journal is not None:
        journal(body["id"])
    try:
        client.request("plan", body)
        binding = {key: body[key] for key in ("epoch", "session", "id")}
        result = client.request("apply", dict(binding, approved=True))
        until = time.monotonic() + wait
        delay = 0.2
        while result["status"] in {"queued", "dispatched"}:
            remaining = until - time.monotonic()
            if remaining <= 0:
                break
            time.sleep(min(delay, remaining))
            status = result["status"]
            result = client.request("result", binding)
            delay = min(delay * 2, 0.6) if result["status"] == status else 0.2
        return result
    except ValueError as error:
        raise CommandError(error, body["id"]) from None


def update(client, args, *, execute=None):
    execute = execute or typed_command
    target = {"recording": "site.rtime.mobile", "remote": "site.rtime.mobile.control"}[
        args.app
    ]
    if getattr(args, "resume", None) or getattr(args, "cancel", None):
        if not args.approve:
            raise ValueError("Review the existing task and supply --approve")
        if args.resume and not getattr(args, "interactive", False):
            existing = execute(
                client, args.plans, "app.update_status", {"package": target}
            )
            attempt = (existing.get("result") or {}).get("attempt") or {}
            if attempt.get("mode", "interactive") != "silent":
                return dict(
                    existing, next="interactive_task_requires_explicit_interactive"
                )
        operation = "app.update_resume" if args.resume else "app.update_cancel"
        result = execute(
            client,
            args.plans,
            operation,
            {"package": target, "id": args.resume or args.cancel},
        )
        return wait_update(client, args, target, result, execute=execute)
    capability = "app.update_status" if args.status_only else "app.update_check"
    result = execute(client, args.plans, capability, {"package": target})
    if args.status_only or result["status"] != "executed":
        return wait_update(client, args, target, result, execute=execute)
    preview = result.get("result") or {}
    attempt = preview.get("attempt") or {}
    if attempt.get("state") in {
        "permission_required",
        "ready",
        "downloading",
        "installing",
        "waiting_user",
        "unknown",
    }:
        return wait_update(
            client,
            args,
            target,
            dict(result, next="existing_update_use_status_only"),
            execute=execute,
        )
    if not args.approve or not preview.get("available"):
        return dict(
            result,
            next="already_current"
            if not preview.get("available")
            else "review_then_update_with_approve",
        )
    silent = not getattr(args, "interactive", False)
    if silent and not preview.get("silent_supported"):
        return dict(
            result,
            next="silent_update_requires_remote_070_use_explicit_interactive_for_bootstrap",
        )
    # The exact digest returned by the phone freezes the candidate before the write.
    started = execute(
        client,
        args.plans,
        "app.update_silent" if silent else "app.update",
        {"package": target, "sha256": preview["candidate"]["sha256"]},
    )
    return wait_update(client, args, target, started, execute=execute)


def wait_update(client, args, target, result, *, execute=None):
    """Only query the accepted task. Never re-plan an install after a disconnect."""
    execute = execute or typed_command
    seconds = getattr(args, "wait", 0)
    deadline = time.monotonic() + seconds
    original = (result.get("result") or {}).get("attempt") or {}
    task_id = original.get("id")
    if not task_id or result.get("status") != "executed":
        return result
    while seconds and time.monotonic() < deadline:
        state = ((result.get("result") or {}).get("attempt") or {}).get("state")
        if state not in {"ready", "downloading", "installing", "unknown"}:
            return result
        time.sleep(min(3, max(0, deadline - time.monotonic())))
        try:
            current = execute(
                client, args.plans, "app.update_status", {"package": target}
            )
        except ValueError:
            # Updating the remote app can replace this very connection. Only reads are retried.
            continue
        attempt = (current.get("result") or {}).get("attempt") or {}
        if current.get("status") == "executed":
            if attempt.get("id") != task_id:
                return dict(
                    current, next="update_task_changed_use_original_id", task_id=task_id
                )
            result = current
    return dict(result, task_id=task_id)


def update_exit(result, wait):
    if not wait:
        return command_exit(result)
    if result.get("next") not in {
        None,
        "already_current",
        "existing_update_use_status_only",
    }:
        return 3
    state = ((result.get("result") or {}).get("attempt") or {}).get("state")
    if result.get("next") == "already_current" or state in {"installed", "superseded"}:
        return 0
    if result.get("status") == "refused" or state in {
        "failed",
        "cancelled",
        "expired",
        "interrupted",
    }:
        return 1
    return 3  # Accepted/pending/unknown is not an installation receipt.


def command_exit(result):
    if result.get("status") in {
        "error",
        "refused",
        "failed",
        "expired",
        "cancelled",
        "blocked",
        "disabled",
        "pin_rejected",
        "still_locked",
        "keypad_unavailable",
        "timeout",
        "timed_out",
    }:
        return 1
    if result.get("status") in {"unknown", "queued", "dispatched", "running"}:
        return 3
    # relay的executed表示执行器返回了结果，不等于底层进程成功。
    payload = result.get("result") or {}
    outcomes = [
        row for row in [payload, *(payload.get("apps") or [])] if isinstance(row, dict)
    ]
    if any(row.get("timed_out") for row in outcomes):
        return 3
    if any(
        row.get("output_limited") or ("exit_code" in row and row["exit_code"] != 0)
        for row in outcomes
    ):
        return 1
    return 0


def command_catalog():
    return local_module("command_catalog")


def local_module(name):
    # Load the sibling presentation module from this checkout, never ambient PYTHONPATH.
    import importlib.util

    spec = importlib.util.spec_from_file_location(
        "rtime_mobile_" + name, Path(__file__).with_name(name + ".py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


QUERY_COMMANDS = {
    "device.diagnostics",
    "device.logs",
    "device.app_info",
    "device.auth_status",
    "device.app_crashes",
    "files.list",
    "files.stat",
    "files.read",
    "recording.library",
    "recording.queue",
    "photos.status",
    "ui.foreground",
    "ui.windows",
    "app.list",
    "ui.snapshot",
    "ui.screenshot",
    "admin.status",
    "admin.packages",
    "admin.app_info",
    "app.update_check",
    "app.update_status",
}


def replace_private(path, value):
    data = json.dumps(value, ensure_ascii=False).encode()
    temporary = path.with_name(path.name + "." + uuid.uuid4().hex)
    private_write(temporary, data)
    os.replace(temporary, path)


def executed(result):
    if result.get("status") != "executed":
        raise ValueError(
            f"Command {result.get('id')} is {result.get('status')}; query result before continuing"
        )
    return result["result"]


def listed(client, args, capability, arguments):
    result = typed_command(client, args.plans, capability, arguments)
    if result.get("status") != "executed":
        return result
    snapshot = dict(
        result=result["result"],
        device=client.device,
        endpoint=client.endpoint,
        created_at=time.time(),
    )
    list_id = uuid.uuid4().hex
    directory = args.plans.parent / "lists"
    private_write(
        directory / (list_id + ".json"),
        json.dumps(snapshot, ensure_ascii=False).encode(),
    )
    replace_private(
        directory
        / ("recordings.json" if capability == "recording.library" else "files.json"),
        {"id": list_id},
    )
    return dict(
        result,
        list_id=list_id,
        selection=[
            dict(index=i + 1, **item)
            for i, item in enumerate(result["result"]["items"])
        ],
    )


def selection(client, args, kind):
    directory = args.plans.parent / "lists"
    list_id = args.list_id or private_json(directory / (kind + ".json"))["id"]
    if not re.fullmatch(r"[a-f0-9]{32}", list_id):
        raise ValueError("Invalid list ID")
    saved = private_json(directory / (list_id + ".json"))
    if saved["device"] != client.device or saved["endpoint"] != client.endpoint:
        raise ValueError("List belongs to another phone")
    if not 0 <= time.time() - saved["created_at"] <= 86400:
        raise ValueError("List expired; list again")
    items = saved["result"]["items"]
    if not 1 <= args.index <= len(items):
        raise ValueError("Index is outside this list")
    item = items[args.index - 1]
    if item.get("directory"):
        raise ValueError("Select a file, not a directory")
    return {key: item[key] for key in ("root", "path", "version")}


def record_command(client, args):
    target = {"package": "site.rtime.mobile"}
    if args.action == "list":
        return listed(
            client, args, "recording.library", dict(target, offset=str(args.offset))
        )
    if args.action in {"upload", "pause", "retry"} and not args.approve:
        return {
            "approved": False,
            "preview": selection(client, args, "recordings")
            if args.action == "upload"
            else args.action,
            "next": "review_then_supply_approve",
        }
    if args.action == "upload":
        target.update(selection(client, args, "recordings"))
    return typed_command(client, args.plans, "recording." + args.action, target)


def file_pull(client, args):
    selected = dict(
        selection(client, args, "files"), package="site.rtime.mobile.control"
    )
    metadata = executed(typed_command(client, args.plans, "files.stat", selected))
    if any(metadata.get(key) != selected[key] for key in ("root", "path", "version")):
        raise ValueError("Remote file identity differs from the selected resource")
    source_hash = metadata.get("sha256")
    if selected["root"] in {"shared", "camera"} and not re.fullmatch(
        r"[a-f0-9]{64}", source_hash or ""
    ):
        raise ValueError(
            "Shared storage download requires a source SHA-256; update the remote app"
        )
    path = args.out.expanduser().absolute()
    part = path.with_name(path.name + ".part")
    if path.exists() or path.is_symlink():
        raise ValueError("Destination already exists")
    private_write(part, b"")
    digest = hashlib.sha256()
    offset = 0
    with part.open("ab") as output:
        while offset < metadata["bytes"]:
            result = executed(
                typed_command(
                    client, args.plans, "files.read", dict(selected, offset=str(offset))
                )
            )
            data = base64.b64decode(result["data"], validate=True)
            if (
                not data
                or len(data) > 262144
                or result["offset"] != offset
                or result["next"] != offset + len(data)
                or hashlib.sha256(data).hexdigest() != result["chunk_sha256"]
                or result["version"] != metadata["version"]
            ):
                raise ValueError(
                    "Remote file chunk changed or failed verification; partial copy retained"
                )
            offset += len(data)
            if offset > metadata["bytes"]:
                raise ValueError("Remote file size changed")
            output.write(data)
            digest.update(data)
        output.flush()
        os.fsync(output.fileno())
    final = executed(typed_command(client, args.plans, "files.stat", selected))
    if (
        final["version"] != metadata["version"]
        or final["bytes"] != offset
        or source_hash
        and (final.get("sha256") != source_hash or digest.hexdigest() != source_hash)
    ):
        raise ValueError("Remote file changed; partial copy retained")
    with part.open("rb") as readback:
        actual = hashlib.sha256()
        for block in iter(lambda: readback.read(262144), b""):
            actual.update(block)
    if actual.hexdigest() != digest.hexdigest():
        raise ValueError("Local file readback failed; partial copy retained")
    os.link(part, path)  # Atomic no-overwrite publication on this local filesystem.
    part.unlink()
    return dict(
        path=str(path),
        bytes=offset,
        sha256=digest.hexdigest(),
        source_version=metadata["version"],
        verified_chunks=True,
        verified_source_sha256=bool(source_hash),
        root=selected["root"],
        source_path=selected["path"],
    )


def file_listing(client, args):
    request = dict(
        package="site.rtime.mobile.control",
        root=args.root,
        path=args.path,
        offset=str(args.offset),
    )
    if args.since or args.until or args.kind != "all":

        def millis(value, default):
            if not value:
                return default
            parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            if parsed.tzinfo is None:
                raise ValueError(
                    "File time windows require an explicit UTC offset, e.g. +08:00"
                )
            return str(int(parsed.timestamp() * 1000))

        request.update(
            kind=args.kind,
            since=millis(args.since, "0"),
            until=millis(args.until, "99999999999999"),
        )
    items = []
    while True:
        result = listed(client, args, "files.list", request)
        if result.get("status") != "executed" or not args.all_pages:
            return result
        page = result["result"]
        if page.get("truncated"):
            raise ValueError(
                "Directory scan limit exceeded; choose a narrower directory"
            )
        items.extend(page["items"])
        next_offset = page.get("next")
        if next_offset is None:
            # Persist the complete selection under the final list identity.
            saved = private_json(
                args.plans.parent / "lists" / (result["list_id"] + ".json")
            )
            saved["result"]["items"] = items
            replace_private(
                args.plans.parent / "lists" / (result["list_id"] + ".json"), saved
            )
            result["result"]["items"] = items
            result["selection"] = [
                dict(index=i + 1, **item) for i, item in enumerate(items)
            ]
            return result
        if (
            not isinstance(next_offset, int)
            or not int(request["offset"]) < next_offset <= 20000
        ):
            raise ValueError("Invalid file-list pagination")
        request["offset"] = str(next_offset)


def file_push(client, args):
    source = args.source.expanduser().resolve()
    if not source.is_file() or not 1 <= source.stat().st_size <= 16 * 1024 * 1024:
        raise ValueError("Push accepts one regular file, 1 byte to 16 MiB")
    digest = hashlib.sha256(source.read_bytes()).hexdigest()
    base = dict(
        package="site.rtime.mobile.control",
        path=args.name or source.name,
        bytes=str(source.stat().st_size),
        sha256=digest,
    )
    if not args.approve:
        return dict(preview=base, next="review_then_supply_approve")
    state_dir = args.plans.parent / "transfers"
    transfer = args.resume or uuid.uuid4().hex
    if not re.fullmatch(r"[a-f0-9]{32}", transfer):
        raise ValueError("Invalid transfer ID")
    state_file = state_dir / (transfer + ".json")
    state = dict(
        endpoint=client.endpoint,
        device=client.device,
        source=str(source),
        contract=base,
        pending=None,
    )
    if args.resume:
        old = private_json(state_file)
        if any(
            old[key] != state[key]
            for key in ("endpoint", "device", "source", "contract")
        ):
            raise ValueError("Resume does not match the original source and target")
        state = old
        if state.get("pending"):
            record = private_json(args.plans / (state["pending"] + ".json"))
            result = client.request(
                "result", {key: record[key] for key in ("epoch", "session", "id")}
            )
            if result.get("status") != "executed":
                return dict(
                    result,
                    transfer_id=transfer,
                    next="query_original_command_before_resuming",
                )
        status = executed(
            typed_command(
                client,
                args.plans,
                "files.write",
                dict(base, transfer=transfer, offset="0", data=""),
            )
        )
        offset = status["offset"]
    else:
        private_write(state_file, json.dumps(state).encode())
        offset = 0
    if args.resume and (offset > int(base["bytes"]) or offset < 0):
        raise ValueError("Remote transfer offset invalid")
    if (
        args.resume
        and offset == int(base["bytes"])
        and (not status.get("complete") or status.get("sha256") != digest)
    ):
        raise ValueError("Remote completion receipt failed verification")

    def journal(command_id):
        state["pending"] = command_id
        replace_private(state_file, state)

    with source.open("rb") as stream:
        stream.seek(offset)
        while offset < int(base["bytes"]):
            data = stream.read(65536)
            if not data:
                raise ValueError(
                    f"Transfer {transfer}: source changed; partial transfer retained"
                )
            try:
                result = typed_command(
                    client,
                    args.plans,
                    "files.write",
                    dict(
                        base,
                        transfer=transfer,
                        offset=str(offset),
                        data=base64.b64encode(data).decode(),
                    ),
                    journal=journal,
                )
            except ValueError as error:
                raise ValueError(f"{error} Transfer ID: {transfer}") from None
            if result.get("status") != "executed":
                return dict(
                    result,
                    transfer_id=transfer,
                    next="query_original_command_before_resuming",
                )
            response = result["result"]
            if response["offset"] != offset + len(data):
                raise ValueError(f"Transfer {transfer}: unexpected remote offset")
            offset = response["offset"]
            if offset == int(base["bytes"]) and (
                not response.get("complete") or response.get("sha256") != digest
            ):
                raise ValueError(
                    f"Transfer {transfer}: completion receipt failed verification"
                )
            state["pending"] = None
            replace_private(state_file, state)
    return dict(
        transfer_id=transfer,
        bytes=offset,
        sha256=digest,
        complete=True,
        destination="Download/Rtime/" + base["path"],
    )


def screen_command(client, operation, wait):
    body = dict(device=client.device)
    if operation == "unlock":
        try:
            pin = sys.stdin.readline(19)
        except UnicodeError:
            raise ValueError("invalid_pin") from None
        if pin.endswith("\n"):
            pin = pin[:-1].removesuffix("\r")
        if not re.fullmatch(r"[0-9]{4,16}", pin):
            raise ValueError("invalid_pin")
        body["pin"] = pin
        del pin
    try:
        body.update(client.active(include_inactive=True))
        receipt = client.request(operation, body)
    finally:
        body.pop("pin", None)
    deadline = time.monotonic() + wait
    while receipt["status"] in {"queued", "dispatched"}:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        time.sleep(min(0.5, remaining))
        if time.monotonic() >= deadline:
            break
        try:
            receipt = client.request(
                operation + "-status",
                dict(device=client.device, epoch=receipt["epoch"], id=receipt["id"]),
                deadline=deadline,
            )
        except ValueError:
            return dict(receipt, error="status_unavailable")
    return receipt


def lock_device(client, plans):
    target = next(
        (
            row
            for row in client.request("status", {})["devices"]
            if row["device"] == client.device
        ),
        {},
    )
    health = target.get("health") or {}
    if (
        target.get("availability") == "standby_locked"
        or health.get("locked") is True
        or health.get("interactive") is False
    ):
        return dict(status="already_locked", device=client.device)
    if target.get("availability") not in {"ready", "ready_legacy"}:
        raise ValueError("device_not_ready")
    foreground = typed_command(client, plans, "ui.foreground", {})
    if foreground.get("status") != "executed":
        return foreground
    return typed_command(
        client,
        plans,
        "ui.global",
        {"package": foreground["result"]["package"], "action": "LOCK_SCREEN"},
    )


DEFAULT_PHOTO_FOLDERS = (
    "DCIM/Camera,DCIM/DJI Album,DCIM/Creative,DCIM/Screenshots,"
    "Pictures/Gallery/owner/证书,Pictures/Gallery/owner/证件照,"
    "Pictures/WeiXin,Pictures/QQ,Pictures/Lark"
)


def photo_command(client, args):
    target = {"package": "site.rtime.mobile.control"}
    if args.action == "status":
        return typed_command(client, args.plans, "photos.status", target)
    if args.action == "cancel":
        if not args.approve:
            return dict(
                capability="photos.cancel",
                preview=target,
                next="review_then_supply_approve",
            )
        return typed_command(client, args.plans, "photos.cancel", target)
    if args.action == "configure":
        token = sys.stdin.read().strip() if args.token_stdin else ""
        if not token:
            raise ValueError("Supply Immich API key via --token-stdin")
        payload = dict(
            target,
            endpoint=args.endpoint.rstrip("/"),
            token=token,
            device_id=args.device_id,
        )
        if not args.approve:
            safe_preview = dict(
                target,
                endpoint=payload["endpoint"],
                device_id=payload["device_id"],
                token="***REDACTED***",
            )
            return dict(
                capability="photos.configure",
                preview=safe_preview,
                next="review_then_supply_approve",
            )
        return typed_command(client, args.plans, "photos.configure", payload)
    if args.action == "sync":
        payload = dict(
            target,
            folders=args.folders,
            kind=args.kind,
            limit=str(args.limit),
            since=str(args.since),
        )
        if not args.approve:
            return dict(
                capability="photos.sync",
                preview=payload,
                next="review_then_supply_approve",
            )
        return typed_command(client, args.plans, "photos.sync", payload)
    raise ValueError(f"Unsupported photos action: {args.action}")


def run(args):
    if args.operation == "commands":
        return {entry["id"]: entry for entry in command_catalog().catalog()}
    client = Client(private_json(args.config))
    if args.operation == "dev":
        if args.action == "ready":
            return local_module("workflow").run(
                client, args, SimpleNamespace(**globals()), "ready"
            )
        return local_module("development").check(
            client, args.plans, typed_command, command_exit, command_catalog().catalog()
        )
    if args.operation == "doctor":
        return command_catalog().diagnosis(client.request("status", {}), client.device)
    if args.operation == "tasks":
        entries = []
        # Only identifiers are retained; never cache command args, screenshots or bodies.
        for path in sorted(
            args.plans.glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True
        ):
            record = private_json(path)
            if (
                record.get("endpoint") != client.endpoint
                or record.get("device") != client.device
            ):
                continue
            if not re.fullmatch(r"[a-f0-9]{32}", record.get("id", "")):
                continue
            entries.append(
                {key: record[key] for key in ("id", "capability", "session", "epoch")}
            )
            if len(entries) == args.limit:
                break
        return dict(
            read_only=True,
            tasks=entries,
            next="rtime-phone result <原任务ID>；只查结果，不重复提交",
        )
    if args.operation in {"diagnose", "logs", "apps"}:
        # Catalogs describe commands but cannot route or approve their execution.
        capability = {
            "diagnose": "device.diagnostics",
            "logs": "device.logs",
            "apps": "app.list",
        }[args.operation]
        return typed_command(
            client,
            args.plans,
            capability,
            {}
            if args.operation == "apps"
            else {"package": "site.rtime.mobile.control"},
        )
    if args.operation in {"inspect", "auth-status", "crashes"}:
        capability = {
            "inspect": "device.app_info",
            "auth-status": "device.auth_status",
            "crashes": "device.app_crashes",
        }[args.operation]
        return typed_command(
            client,
            args.plans,
            capability,
            {
                "package": "site.rtime.mobile.control"
                if args.operation == "auth-status"
                else args.package
            },
        )
    if args.operation == "recordings":
        if args.action == "sync":
            return local_module("workflow").run(
                client, args, SimpleNamespace(**globals()), "sync"
            )
        return record_command(client, args)
    if args.operation == "files":
        if args.action in {"received", "fetch", "send", "delete-received"}:
            return local_module("file_mailbox").run(
                client, args, SimpleNamespace(**globals())
            )
        if args.action == "stage-recording":
            selected = selection(client, args, "files")
            if selected["root"] != "inbox":
                raise ValueError("Select an audio file in the inbox")
            if not args.approve:
                return dict(
                    approved=False, preview=selected, next="review_then_supply_approve"
                )
            return typed_command(
                client,
                args.plans,
                "files.recording_copy",
                dict(package="site.rtime.mobile.control", **selected),
            )
        if args.action == "list":
            return file_listing(client, args)
        return (
            file_pull(client, args)
            if args.action == "pull"
            else file_push(client, args)
        )
    if args.operation in {"do", "open", "key"}:
        capability = (
            args.capability
            if args.operation == "do"
            else "app.launch"
            if args.operation == "open"
            else {"BACK": "ui.back", "HOME": "ui.home", "APP_SWITCH": "ui.global"}[
                args.key
            ]
        )
        arguments = (
            dict(pair.split("=", 1) for pair in args.arguments)
            if args.operation == "do"
            else {"package": args.package}
        )
        if args.operation == "key":
            if args.key == "APP_SWITCH":
                arguments["action"] = "RECENTS"
        if capability not in QUERY_COMMANDS and not args.approve:
            return dict(
                capability=capability,
                preview=arguments,
                next="review_then_supply_approve",
            )
        return typed_command(client, args.plans, capability, arguments)
    if args.operation == "photos":
        return photo_command(client, args)
    if args.operation == "update":
        return update(client, args)
    if args.operation == "status":
        status = client.request("status", {})
        for row in status["devices"]:
            row.update(command_catalog().connection_status(row))
        return status
    if args.operation in {"wake", "unlock"}:
        return screen_command(client, args.operation, args.wait)
    if args.operation in {"wake-status", "unlock-status"}:
        return client.request(
            args.operation, dict(device=client.device, epoch=args.epoch, id=args.id)
        )
    if args.operation == "lock":
        return lock_device(client, args.plans)
    if args.operation == "stability":
        return client.request("stability", dict(device=client.device, hours=args.hours))
    if args.operation == "stop":
        return client.request(
            "stop", dict(device=client.device, **client.active(include_inactive=True))
        )
    if args.operation == "plan":
        arguments = (
            json.load(sys.stdin)
            if args.args_file == "-"
            else json.loads(Path(args.args_file).read_text())
        )
        if not isinstance(arguments, dict):
            raise ValueError("Arguments must be a JSON object")
        body = prepare_plan(client, args.plans, args.capability, arguments)
        try:
            answer = client.request("plan", body)
        except ValueError as error:
            raise CommandError(error, body["id"]) from None
        return dict(answer, preview=arguments)
    if not re.fullmatch(r"[a-f0-9]{32}", args.id):
        raise ValueError("Invalid command ID")
    record = private_json(args.plans / (args.id + ".json"))
    if record["endpoint"] != client.endpoint or record["device"] != client.device:
        raise ValueError("Saved plan belongs to a different endpoint or device")
    body = {key: record[key] for key in ("epoch", "session", "id")}
    if args.operation == "apply":
        if not args.approve:
            raise ValueError("Review the plan and supply --approve to apply")
        return client.request("apply", dict(body, approved=True))
    answer = client.request("result", body)
    result = answer.get("result") or {}
    image = result.pop("image_base64", None)
    if image is not None:
        if args.image_out is None:
            result["image_available"] = True
        else:
            data = base64.b64decode(image, validate=True)
            if len(data) > 900_000 or not data.startswith(b"\xff\xd8\xff"):
                raise ValueError("Invalid screenshot")
            path = args.image_out.expanduser().absolute()
            private_write(path, data)
            result["image_path"] = str(path)
    return answer


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--config",
        type=Path,
        default=Path.home() / ".config/android-companion-remote/operator.json",
    )
    parser.add_argument(
        "--plans",
        type=Path,
        default=Path.home() / ".local/state/android-companion-remote/plans",
    )
    subs = parser.add_subparsers(dest="operation", required=True)
    for name in ("commands", "doctor", "diagnose", "logs", "apps"):
        subs.add_parser(name)
    subs.add_parser(
        "auth-status", help="Read configured autofill and credential service components"
    )
    for name in ("inspect", "crashes"):
        subs.add_parser(name).add_argument("package")
    dev = subs.add_parser(
        "dev", help="Check or prepare the phone through background commands"
    )
    dev.add_argument("action", choices=("check", "ready"))
    dev.add_argument("--approve", action="store_true")
    dev.add_argument("--wait", type=int, choices=range(1, 601), default=180)
    dev.add_argument(
        "--resume", help="Workflow ID or latest; query original writes without replay"
    )
    tasks = subs.add_parser(
        "tasks", help="List saved command IDs locally; no replay or device call"
    )
    tasks.add_argument("--limit", type=int, choices=range(1, 51), default=10)
    direct = subs.add_parser(
        "do", help="Execute a named capability with key=value arguments"
    )
    direct.add_argument("capability")
    direct.add_argument("arguments", nargs="*")
    direct.add_argument("--approve", action="store_true")
    launch = subs.add_parser("open")
    launch.add_argument("package")
    launch.add_argument("--approve", action="store_true")
    key = subs.add_parser("key")
    key.add_argument("key", choices=("BACK", "HOME", "APP_SWITCH"))
    key.add_argument("--package", required=True)
    key.add_argument("--approve", action="store_true")
    recordings = subs.add_parser("recordings")
    recordings.add_argument(
        "action", choices=("list", "queue", "upload", "pause", "retry", "sync")
    )
    recordings.add_argument("--index", type=int, default=1)
    recordings.add_argument("--list-id")
    recordings.add_argument("--offset", type=int, default=0)
    recordings.add_argument("--approve", action="store_true")
    recordings.add_argument("--wait", type=int, choices=range(1, 601), default=180)
    recordings.add_argument("--resume", help="Workflow ID or latest")
    files = subs.add_parser("files").add_subparsers(dest="action", required=True)
    files.add_parser(
        "received", help="List the private file mailbox; phone may be offline"
    )
    fetch = files.add_parser(
        "fetch", help="Fetch a selected phone file with SHA verification"
    )
    fetch.add_argument("id")
    fetch.add_argument("--out", type=Path, required=True)
    fetch.add_argument("--resume", action="store_true")
    send = files.add_parser(
        "send", help="Send up to512MiB to the phone inbox without Shizuku"
    )
    send.add_argument("source", type=Path)
    send.add_argument("--name")
    send.add_argument("--approve", action="store_true")
    send.add_argument("--resume", metavar="TRANSFER_ID")
    delete = files.add_parser(
        "delete-received", help="Delete only this relay's staged copy"
    )
    delete.add_argument("id")
    delete.add_argument("--approve", action="store_true")
    listing = files.add_parser("list")
    listing.add_argument(
        "--root", choices=("recordings", "inbox", "shared", "camera"), default="inbox"
    )
    listing.add_argument("--path", default="")
    listing.add_argument("--offset", type=int, default=0)
    listing.add_argument(
        "--kind", choices=("all", "images", "audio", "video"), default="all"
    )
    listing.add_argument("--since", help="Inclusive ISO time with UTC offset")
    listing.add_argument("--until", help="Exclusive ISO time with UTC offset")
    listing.add_argument("--all-pages", action="store_true")
    pull = files.add_parser("pull")
    pull.add_argument("--index", type=int, required=True)
    pull.add_argument("--list-id")
    pull.add_argument("--out", type=Path, required=True)
    staging = files.add_parser(
        "stage-recording",
        help="Copy selected inbox audio into the owned recording folder",
    )
    staging.add_argument("--index", type=int, required=True)
    staging.add_argument("--list-id")
    staging.add_argument("--approve", action="store_true")
    push = files.add_parser("push")
    push.add_argument("source", type=Path)
    push.add_argument("--name")
    push.add_argument("--approve", action="store_true")
    push.add_argument("--resume")
    photos = subs.add_parser(
        "photos", help="静默相册归档同步至自建Immich"
    ).add_subparsers(dest="action", required=True)
    photos.add_parser("status", help="查看静默相册同步进度与配置状态")
    p_cancel = photos.add_parser("cancel", help="请求取消当前相册同步任务")
    p_cancel.add_argument("--approve", action="store_true")
    p_cfg = photos.add_parser(
        "configure", help="配置Immich服务地址与API密钥（从stdin读入）"
    )
    p_cfg.add_argument("--endpoint", required=True)
    p_cfg.add_argument("--device-id", default="xiaomi-15")
    p_cfg.add_argument("--token-stdin", action="store_true", required=True)
    p_cfg.add_argument("--approve", action="store_true")
    p_sync = photos.add_parser("sync", help="手动触发静默相册增量同步")
    p_sync.add_argument("--folders", default=DEFAULT_PHOTO_FOLDERS)
    p_sync.add_argument("--kind", choices=("all", "images"), default="all")
    p_sync.add_argument("--limit", type=int, default=0)
    p_sync.add_argument("--since", type=int, default=0)
    p_sync.add_argument("--approve", action="store_true")
    wake = subs.add_parser("wake", help="向已绑定设备请求一次亮屏，30分钟有效")
    wake.add_argument(
        "--wait", type=int, choices=range(1801), default=0, metavar="SECONDS"
    )
    unlock = subs.add_parser("unlock", help="用标准输入提交一次锁屏PIN，60秒有效")
    unlock.add_argument("--pin-stdin", action="store_true", required=True)
    unlock.add_argument(
        "--wait", type=int, choices=range(121), default=45, metavar="SECONDS"
    )
    for name in ("wake-status", "unlock-status"):
        query = subs.add_parser(name, help="按原请求编号查询结果")
        query.add_argument("epoch")
        query.add_argument("id")
    subs.add_parser("lock", help="锁定已绑定设备的屏幕")
    subs.add_parser("status")
    stability = subs.add_parser("stability")
    stability.add_argument("--hours", type=int, choices=range(1, 73), default=24)
    subs.add_parser("stop")
    updates = subs.add_parser(
        "update",
        help="Check or start a verified in-app update; never replay an unknown install",
    )
    updates.add_argument("--app", choices=("recording", "remote"), default="remote")
    updates.add_argument("--approve", action="store_true")
    updates.add_argument(
        "--interactive",
        action="store_true",
        help="Explicitly allow the system installer UI; default never opens it",
    )
    updates.add_argument("--status-only", action="store_true")
    updates.add_argument(
        "--wait",
        type=int,
        choices=range(0, 301),
        default=0,
        metavar="SECONDS",
        help="Wait up to 300 seconds for installation; exit 3 if still pending",
    )
    continuation = updates.add_mutually_exclusive_group()
    continuation.add_argument("--resume", metavar="TASK_ID")
    continuation.add_argument("--cancel", metavar="TASK_ID")
    plan = subs.add_parser("plan")
    plan.add_argument("capability")
    plan.add_argument("--args-file", required=True, help="JSON file, or - for stdin")
    apply = subs.add_parser("apply")
    apply.add_argument("id")
    apply.add_argument("--approve", action="store_true")
    result = subs.add_parser("result")
    result.add_argument("id")
    result.add_argument("--image-out", type=Path)
    args = parser.parse_args()
    try:
        answer = run(args)
        print(json.dumps(answer, ensure_ascii=False, indent=2))
        if args.operation == "update":
            return update_exit(answer, args.wait)
        return command_exit(answer)
    except (ValueError, OSError, KeyError) as error:
        failure = {"error": str(error)}
        if isinstance(error, CommandError):
            failure.update(id=error.command_id, next="query_original_command")
        print(json.dumps(failure, ensure_ascii=False), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
