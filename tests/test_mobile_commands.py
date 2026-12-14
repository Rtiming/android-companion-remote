# SPDX-License-Identifier: AGPL-3.0-only
"""Fake owner transport and temporary files; no device, credentials or network."""

import argparse
import base64
import hashlib
import importlib.util
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def client_code(monkeypatch):
    spec = importlib.util.spec_from_file_location(
        "mobile_commands_cli", ROOT / "apps/rtime-mobile/tools/control.py"
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    monkeypatch.setattr(module.time, "sleep", lambda _: None)
    return module


class Phone:
    endpoint = "https://test.invalid"
    device = "fixture"

    def __init__(self, content=b"synthetic audio bytes"):
        self.content = content
        self.commands = {}
        self.calls = []
        self.version = "a" * 64
        self.written = bytearray()
        self.unknown = False

    def active(self):
        return dict(epoch="c" * 32, session="b" * 32)

    def request(self, operation, body):
        self.calls.append((operation, body.copy()))
        if operation == "plan":
            self.commands[body["id"]] = body
            return dict(status="planned", id=body["id"])
        if operation == "apply" and self.unknown:
            raise ValueError("connection lost")
        if operation == "apply":
            return dict(status="dispatched", id=body["id"])
        command = self.commands[body["id"]]
        capability = command["capability"]
        args = command["args"]
        item = dict(
            root="recordings",
            path="unchanged.mp3",
            name="unchanged.mp3",
            bytes=len(self.content),
            version=self.version,
            directory=False,
        )
        if capability in {"files.list", "recording.library"}:
            result = dict(items=[item], next=None)
        elif capability == "files.stat":
            result = dict(item, sha256=hashlib.sha256(self.content).hexdigest())
        elif capability == "files.read":
            offset = int(args["offset"])
            data = self.content[offset : offset + 65536]
            result = dict(
                item,
                offset=offset,
                next=offset + len(data),
                data=base64.b64encode(data).decode(),
                chunk_sha256=hashlib.sha256(data).hexdigest(),
            )
        elif capability == "files.write":
            data = base64.b64decode(args["data"])
            assert int(args["offset"]) == len(self.written) or not data
            self.written.extend(data)
            result = dict(
                offset=len(self.written),
                complete=len(self.written) == int(args["bytes"]),
                sha256=args["sha256"],
            )
        else:
            result = dict(accepted=True)
        return dict(id=body["id"], status="executed", result=result)


def arguments(tmp_path, **kwargs):
    return argparse.Namespace(
        plans=tmp_path / "plans",
        action="upload",
        approve=False,
        index=1,
        list_id=None,
        **kwargs,
    )


def test_recording_selection_freezes_file_identity_and_requires_write_approval(
    client_code, tmp_path
):
    phone = Phone()
    args = arguments(tmp_path)
    result = client_code.listed(
        phone, args, "recording.library", dict(package="site.rtime.mobile", offset="0")
    )
    selected = client_code.selection(phone, args, "recordings")
    assert selected["path"] == "unchanged.mp3" and result["list_id"]
    assert client_code.record_command(phone, args)["approved"] is False
    assert len([call for call in phone.calls if call[0] == "apply"]) == 1
    phone.version = "f" * 64
    args.approve = True
    client_code.record_command(phone, args)
    assert list(phone.commands.values())[-1]["args"]["version"] == "a" * 64
    phone.device = "different"
    with pytest.raises(ValueError, match="another phone"):
        client_code.selection(phone, args, "recordings")


def test_file_pull_verifies_multiple_chunks_and_never_overwrites(client_code, tmp_path):
    content = bytes(range(251)) * 600
    phone = Phone(content)
    args = arguments(tmp_path, out=tmp_path / "copy.bin")
    client_code.listed(phone, args, "files.list", {})
    receipt = client_code.file_pull(phone, args)
    assert args.out.read_bytes() == content
    assert receipt["sha256"] == hashlib.sha256(content).hexdigest()
    assert receipt["verified_source_sha256"] is True
    with pytest.raises(ValueError, match="already exists"):
        client_code.file_pull(phone, args)


def test_download_refuses_wrong_source_hash_before_publication(client_code, tmp_path):
    class Corrupt(Phone):
        def request(self, operation, body):
            result = super().request(operation, body)
            if operation == "result" and "sha256" in result.get("result", {}):
                result["result"]["sha256"] = "0" * 64
            return result

    phone = Corrupt()
    args = arguments(tmp_path, out=tmp_path / "must-not-publish.jpg")
    client_code.listed(phone, args, "files.list", {})
    with pytest.raises(ValueError, match="changed"):
        client_code.file_pull(phone, args)
    assert not args.out.exists()
    assert args.out.with_suffix(".jpg.part").exists()


def test_filtered_listing_preserves_all_pages_and_original_selection(
    client_code, tmp_path
):
    class Pages(Phone):
        def request(self, operation, body):
            result = super().request(operation, body)
            if operation == "result" and "items" in result.get("result", {}):
                offset = int(self.commands[body["id"]]["args"]["offset"])
                item = result["result"]["items"][0]
                item["name"] = item["path"] = f"image-{offset}.jpg"
                result["result"]["next"] = 1 if offset == 0 else None
            return result

    phone = Pages()
    args = arguments(
        tmp_path,
        root="camera",
        path="",
        offset=0,
        kind="images",
        since="2026-04-26T00:00:00+08:00",
        until="2026-05-02T00:00:00+08:00",
        all_pages=True,
    )
    result = client_code.file_listing(phone, args)
    assert [row["name"] for row in result["selection"]] == [
        "image-0.jpg",
        "image-1.jpg",
    ]
    args.index = 2
    args.list_id = result["list_id"]
    assert client_code.selection(phone, args, "files")["path"] == "image-1.jpg"
    args.since = "2026-04-26T00:00:00"
    with pytest.raises(ValueError, match="UTC offset"):
        client_code.file_listing(phone, args)


def test_file_push_unknown_apply_persists_original_command_and_never_replays(
    client_code, tmp_path
):
    source = tmp_path / "fixture.bin"
    source.write_bytes(b"fixture")
    phone = Phone()
    phone.unknown = True
    args = arguments(tmp_path, source=source, name=None, resume=None)
    args.approve = True
    with pytest.raises(ValueError, match="Command ID"):
        client_code.file_push(phone, args)
    saved = list((tmp_path / "transfers").glob("*.json"))
    assert len(saved) == 1
    state = client_code.private_json(saved[0])
    assert state["pending"] in phone.commands
    assert len([call for call in phone.calls if call[0] == "apply"]) == 1


def test_file_push_uses_verified_contract_and_bounded_chunks(client_code, tmp_path):
    source = tmp_path / "fixture.bin"
    source.write_bytes(bytes(range(251)) * 600)
    phone = Phone()
    args = arguments(tmp_path, source=source, name=None, resume=None)
    assert client_code.file_push(phone, args)["next"] == "review_then_supply_approve"
    assert not phone.calls
    args.approve = True
    receipt = client_code.file_push(phone, args)
    assert receipt["complete"] and bytes(phone.written) == source.read_bytes()
    assert all(
        len(base64.b64decode(c["args"]["data"])) <= 65536
        for c in phone.commands.values()
    )


def test_command_catalog_is_offline_and_matches_declared_capabilities(
    client_code, monkeypatch
):
    import ast
    import json

    catalog = client_code.command_catalog().catalog()
    tree = ast.parse((ROOT / "deploy/bin/rtime-mobile-control").read_text())
    allowed = next(
        ast.literal_eval(node.value.args[0])
        for node in tree.body
        if isinstance(node, ast.Assign)
        and any(getattr(t, "id", "") == "CAPABILITIES" for t in node.targets)
    )
    assert len({item["id"] for item in catalog}) == len(catalog)
    assert all(set(item["capabilities"]) <= allowed for item in catalog)
    assert all(item["minimum_remote_code"] > 0 for item in catalog)
    assert all(item["interface"] in {"foreground", "background"} for item in catalog)
    monkeypatch.setattr(
        client_code, "Client", lambda _: pytest.fail("catalog must be offline")
    )
    result = client_code.run(argparse.Namespace(operation="commands"))
    assert result["open"]["interface"] == "foreground"
    assert result["update"]["minimum_remote_code"] == 10
    assert "schema_version" in json.loads(
        (ROOT / "apps/rtime-mobile/command-catalog.json").read_text()
    )


def test_connection_status_keeps_old_enable_setting_separate_from_liveness(client_code):
    device = dict(
        availability="stale",
        active=False,
        health_age_seconds=9300,
        health={"enabled": True},
    )
    summary = client_code.command_catalog().connection_status(device)
    assert summary["last_reported_enabled"] is True
    assert not summary["command_channel_ready"]
    assert not summary["health_fresh"]
    assert "上次手机上报远控已开启" in summary["guidance"]
    empty = client_code.command_catalog().connection_status({})
    assert empty["last_reported_enabled"] is None
    assert not empty["command_channel_ready"]


def test_doctor_does_not_report_stale_permission_or_old_version_as_ready(client_code):
    module = client_code.command_catalog()
    device = dict(
        device="phone",
        active=True,
        availability="ready",
        health_age_seconds=151,
        health=dict(admin_ready=True, admin_enabled=True, version_code=10),
    )
    result = module.diagnosis({"devices": [device]}, "phone")
    assert result["health_fresh"] is False
    assert all(
        "health_unknown" in c["reasons"]
        for c in result["commands"]
        if c["id"] not in {"files received", "files fetch", "files send"}
    )
    assert all(c["readiness"] == "needs_check" for c in result["commands"])
    device["health_age_seconds"] = 2
    device["health"]["version_code"] = 9
    result = module.diagnosis({"devices": [device]}, "phone")
    commands = {x["id"]: x for x in result["commands"]}
    assert commands["update"]["reasons"] == ["remote_update_required"]
    assert commands["recordings upload"]["reasons"] == [
        "recording_version_not_observed"
    ]
    assert commands["files list"]["readiness"] == "reported_ready"
    device.update(active=False, availability="standby_locked")
    assert all(
        "standby_locked" in x["reasons"]
        for x in module.diagnosis({"devices": [device]}, "phone")["commands"]
        if x["id"] not in {"files received", "files fetch", "files send"}
    )
    assert all(
        x["reasons"] == ["file_mailbox_not_checked"]
        for x in module.diagnosis({"devices": [device]}, "phone")["commands"]
        if x["id"] in {"files received", "files fetch", "files send"}
    )


def test_task_list_does_not_replay_or_expose_arguments(
    client_code, tmp_path, monkeypatch
):
    phone = Phone()
    monkeypatch.setattr(client_code, "Client", lambda _: phone)
    config = tmp_path / "operator.json"
    client_code.private_write(config, b"{}")
    args = argparse.Namespace(
        operation="tasks", plans=tmp_path / "plans", limit=5, config=config
    )
    client_code.private_write(
        args.plans / ("a" * 32 + ".json"),
        __import__("json")
        .dumps(
            dict(
                id="a" * 32,
                capability="files.write",
                session="b" * 32,
                epoch="c" * 32,
                endpoint=phone.endpoint,
                device=phone.device,
                args={"data": "private"},
            )
        )
        .encode(),
    )
    result = client_code.run(args)
    assert result["tasks"][0]["id"] == "a" * 32
    assert "args" not in result["tasks"][0]
    assert not phone.calls


@pytest.mark.parametrize(
    "operation,capability,target",
    [
        ("inspect", "device.app_info", "com.miui.passwords"),
        ("auth-status", "device.auth_status", "site.rtime.mobile.control"),
        ("crashes", "device.app_crashes", "com.android.credentialmanager"),
    ],
)
def test_diagnostic_shortcuts_use_scoped_read_only_commands(
    client_code, monkeypatch, tmp_path, operation, capability, target
):
    monkeypatch.setattr(client_code, "Client", lambda _: Phone())
    monkeypatch.setattr(client_code, "private_json", lambda _: {})
    calls = []
    monkeypatch.setattr(
        client_code,
        "typed_command",
        lambda client, plans, cap, arguments: (
            calls.append((cap, arguments)) or {"status": "executed"}
        ),
    )
    result = client_code.run(
        argparse.Namespace(
            operation=operation,
            package=target,
            config=tmp_path / "unused",
            plans=tmp_path,
        )
    )
    assert result["status"] == "executed"
    assert calls == [(capability, {"package": target})]
    assert capability in client_code.QUERY_COMMANDS


def test_new_diagnostics_refuse_old_or_stale_phone_before_creating_task(
    client_code, tmp_path
):
    class DiagnosticPhone(Phone):
        code = 13
        age = 0

        def request(self, operation, body):
            if operation == "status":
                return {
                    "devices": [
                        {
                            "device": self.device,
                            "health_age_seconds": self.age,
                            "health": {"version_code": self.code},
                        }
                    ]
                }
            return super().request(operation, body)

    phone = DiagnosticPhone()
    for code, age, reason in [
        (13, 0, "remote_update_required"),
        (14, 151, "health_unknown"),
    ]:
        phone.code, phone.age = code, age
        with pytest.raises(ValueError, match=reason):
            client_code.prepare_plan(
                phone, tmp_path, "device.app_info", {"package": "com.app"}
            )
        assert not list(tmp_path.iterdir()) and not phone.commands
    phone.code, phone.age = 14, 0
    receipt = client_code.typed_command(
        phone, tmp_path, "device.app_info", {"package": "com.app"}
    )
    assert receipt["status"] == "executed"
    assert len(phone.commands) == 1


@pytest.fixture
def screen_cli(client_code, monkeypatch, tmp_path):
    import io
    import sys

    class Client:
        device = "tablet"

        def __init__(self):
            self.calls = []
            self.statuses = iter([])
            self.row = dict(
                device=self.device, availability="standby_locked", health={}
            )

        def active(self, include_inactive=False):
            assert include_inactive
            return dict(epoch="c" * 32, session="a" * 32)

        def request(self, operation, body, *, deadline=None):
            self.calls.append((operation, body.copy()))
            if operation == "status":
                return dict(devices=[self.row])
            status = next(self.statuses)
            if isinstance(status, ValueError):
                raise status
            return dict(status=status, id="b" * 32, epoch="c" * 32)

    client = Client()
    now = [0.0]
    monkeypatch.setattr(client_code, "Client", lambda _: client)
    monkeypatch.setattr(client_code, "private_json", lambda _: {})
    monkeypatch.setattr(client_code.time, "monotonic", lambda: now[0])
    monkeypatch.setattr(
        client_code.time, "sleep", lambda elapsed: now.__setitem__(0, now[0] + elapsed)
    )
    plans = tmp_path / "plans"

    def run(*args, stdin=""):
        monkeypatch.setattr(sys, "stdin", io.StringIO(stdin))
        monkeypatch.setattr(sys, "argv", ["control", "--plans", str(plans), *args])
        return client_code.main()

    return client, run, plans


@pytest.mark.parametrize(
    "name, terminal", [("wake", "awake_locked"), ("unlock", "unlocked")]
)
def test_screen_cli_polls_original_receipt_and_never_prints_pin(
    screen_cli, capsys, name, terminal
):
    client, run, plans = screen_cli
    client.statuses = iter(["queued", "dispatched", terminal])
    extra = ["--pin-stdin"] if name == "unlock" else []
    assert run(name, "--wait", "3", *extra, stdin="087426\n9876\n") == 0
    assert client.calls == [
        (
            name,
            dict(device="tablet", epoch="c" * 32, session="a" * 32)
            | ({"pin": "087426"} if extra else {}),
        ),
        *(
            (name + "-status", dict(device="tablet", epoch="c" * 32, id="b" * 32))
            for _ in range(2)
        ),
    ]
    output = capsys.readouterr()
    assert terminal in output.out and "087426" not in output.out + output.err
    assert not plans.exists()


def test_screen_cli_returns_receipt_at_wait_bound_and_can_query_later(
    screen_cli, capsys
):
    client, run, _ = screen_cli
    client.statuses = iter(["queued", "queued", "queued", "unlocked"])
    assert run("wake") == 3
    assert len(client.calls) == 1
    assert run("unlock", "--pin-stdin", "--wait", "1", stdin="0800\n") == 3
    assert [op for op, _ in client.calls] == ["wake", "unlock", "unlock-status"]
    assert run("unlock-status", "c" * 32, "b" * 32) == 0
    assert "0800" not in capsys.readouterr().out


@pytest.mark.parametrize(
    "flags, code",
    [
        ([], 2),
        (["--pin-stdin", "--wait", "121"], 2),
        (["--pin-stdin"], 1),
    ],
)
def test_unlock_cli_rejects_invalid_inputs_without_submitting(
    screen_cli, capsys, flags, code
):
    client, run, plans = screen_cli
    if code == 2:
        with pytest.raises(SystemExit) as error:
            run("unlock", *flags, stdin="0881password")
        assert error.value.code == 2
    else:
        assert run("unlock", *flags, stdin="0881password") == 1
    assert not client.calls and not plans.exists()
    assert "0881password" not in capsys.readouterr().err


@pytest.mark.parametrize("health", [dict(locked=True), dict(interactive=False)])
def test_lock_cli_is_idempotent(screen_cli, capsys, health):
    client, run, _ = screen_cli
    client.row.update(availability="ready", health=health)
    assert run("lock") == 0
    assert client.calls == [("status", {})]
    assert "already_locked" in capsys.readouterr().out


def test_lock_cli_selects_foreground_before_locking(
    screen_cli, client_code, monkeypatch
):
    client, run, _ = screen_cli
    client.row.update(availability="ready")
    effects = []

    def typed(device, plans, capability, arguments):
        effects.append((device.device, capability, arguments))
        return dict(status="executed", result=dict(package="site.rtime.fixture"))

    monkeypatch.setattr(client_code, "typed_command", typed)
    assert run("lock") == 0
    assert effects == [
        ("tablet", "ui.foreground", {}),
        (
            "tablet",
            "ui.global",
            dict(package="site.rtime.fixture", action="LOCK_SCREEN"),
        ),
    ]


@pytest.mark.parametrize(
    "status, code",
    [
        ("awake", 0),
        ("awake_locked", 0),
        ("unlocked", 0),
        ("already_unlocked", 0),
        ("already_locked", 0),
        ("queued", 3),
        ("dispatched", 3),
        ("unknown", 3),
        ("running", 3),
        ("failed", 1),
        ("pin_rejected", 1),
        ("still_locked", 1),
        ("disabled", 1),
        ("keypad_unavailable", 1),
        ("expired", 1),
        ("cancelled", 1),
    ],
)
def test_screen_command_exit_codes(client_code, status, code):
    assert client_code.command_exit({"status": status}) == code


def test_screen_cli_keeps_receipt_id_when_wait_poll_is_unavailable(screen_cli, capsys):
    client, run, plans = screen_cli
    client.statuses = iter(["queued", ValueError("unavailable"), "unlocked"])
    assert run("unlock", "--pin-stdin", stdin="0899\n") == 3
    output = capsys.readouterr()
    assert "status_unavailable" in output.out and "b" * 32 in output.out
    assert "0899" not in output.out + output.err and not plans.exists()
    assert run("unlock-status", "c" * 32, "b" * 32) == 0


def test_command_catalog_and_client_allow_headless_commands_while_locked(client_code):
    catalog_mod = client_code.command_catalog()
    device = dict(
        device="phone",
        active=False,
        headless_active=True,
        availability="standby_locked",
        session="a" * 32,
        health_age_seconds=2,
        health=dict(admin_ready=True, admin_enabled=True, version_code=25),
    )
    diag = catalog_mod.diagnosis({"devices": [device]}, "phone")
    by_id = {c["id"]: c for c in diag["commands"]}
    assert by_id["photos sync"]["readiness"] == "reported_ready"
    assert by_id["files list"]["readiness"] == "reported_ready"
    assert by_id["diagnose"]["readiness"] == "reported_ready"
    assert "standby_locked" in by_id["open"]["reasons"]
    assert "standby_locked" in by_id["do ui.tap"]["reasons"]

    class FakeClient(client_code.Client):
        def __init__(self):
            self.device = "phone"
            self.endpoint = "https://relay.example.com"

        def request(self, operation, body):
            assert operation == "status"
            return {"epoch": "e" * 32, "devices": [device]}

    c = FakeClient()
    assert c.active(capability="photos.sync") == {
        "epoch": "e" * 32,
        "session": "a" * 32,
    }
    assert c.active(capability="files.list") == {"epoch": "e" * 32, "session": "a" * 32}
    with pytest.raises(ValueError, match="standby_locked"):
        c.active(capability="ui.foreground")
