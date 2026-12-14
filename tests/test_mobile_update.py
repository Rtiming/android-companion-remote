# SPDX-License-Identifier: AGPL-3.0-only
"""Synthetic release metadata and fake transport only; no APK/device/network state."""

import argparse
import importlib.util
import json
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


def load(name):
    spec = importlib.util.spec_from_file_location(
        "mobile_" + name, ROOT / "apps/rtime-mobile/tools" / (name + ".py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def artifacts():
    return [
        dict(
            package=name, version="1.0-internal", code=10, bytes=1234, sha256=digit * 64
        )
        for name, digit in [
            ("site.rtime.mobile", "a"),
            ("site.rtime.mobile.control", "b"),
        ]
    ]


def receipt():
    return dict(
        sha="c" * 40,
        verdict="success",
        attempt_id="one",
        expected_attempt_id="one",
        gates={
            name: "pass"
            for name in ("format", "pytest", "import_contracts", "typecheck_ratchet")
        },
    )


def test_release_manifest_is_exact_source_and_only_the_two_owner_packages():
    release = load("release")
    answer = release.manifest(artifacts(), "c" * 40, receipt())
    assert answer["channel"] == "internal" and answer["schema"] == 1
    assert len(answer["packages"]) == 2
    for broken in (
        dict(receipt(), sha="d" * 40),
        dict(receipt(), verdict="pending"),
        dict(receipt(), expected_attempt_id="older"),
    ):
        with pytest.raises(ValueError, match="receipt"):
            release.manifest(artifacts(), "c" * 40, broken)
    bad = artifacts()
    bad[0]["package"] = "com.android.settings"
    with pytest.raises(ValueError, match="two owner"):
        release.manifest(bad, "c" * 40, receipt())
    bad = artifacts()
    bad[0]["bytes"] = 64 * 1024 * 1024 + 1
    with pytest.raises(ValueError, match="metadata"):
        release.manifest(bad, "c" * 40, receipt())


class FakeClient:
    device = "phone"
    endpoint = "https://test.invalid"

    def __init__(self, *, fail_apply=False):
        self.calls = []
        self.commands = {}
        self.fail_apply = fail_apply

    def active(self):
        return dict(epoch="a", session="b")

    def request(self, operation, body):
        self.calls.append((operation, body))
        if operation == "plan":
            self.commands[body["id"]] = body
            return dict(id=body["id"], status="planned")
        if operation == "apply":
            if self.fail_apply:
                raise ValueError("outcome unknown")
            return dict(id=body["id"], status="dispatched")
        command = self.commands[body["id"]]
        result = (
            dict(available=True, candidate=artifacts()[1], silent_supported=True)
            if command["capability"] == "app.update_check"
            else dict(
                accepted=True,
                installed=False,
                attempt=dict(id=body["id"], state="permission_required"),
            )
        )
        return dict(id=body["id"], status="executed", result=result)


def test_unknown_apply_has_one_submission_and_a_recoverable_original_id(
    tmp_path, monkeypatch
):
    client_module = load("control")
    monkeypatch.setattr(client_module.time, "sleep", lambda _: None)
    client = FakeClient(fail_apply=True)
    with pytest.raises(ValueError, match="Command ID") as error:
        client_module.typed_command(
            client,
            tmp_path,
            "app.update",
            {"package": "site.rtime.mobile.control", "sha256": "b" * 64},
        )
    assert [op for op, _ in client.calls] == ["plan", "apply"]
    saved = list(tmp_path.glob("*.json"))
    assert len(saved) == 1
    record = json.loads(saved[0].read_text())
    assert record["id"] in str(error.value) and "args" not in record
    assert saved[0].stat().st_mode & 0o777 == 0o600


def test_one_command_preview_never_installs_and_approved_write_binds_digest(
    tmp_path, monkeypatch
):
    client_module = load("control")
    monkeypatch.setattr(client_module.time, "sleep", lambda _: None)
    args = argparse.Namespace(
        app="remote", status_only=False, approve=False, plans=tmp_path
    )
    client = FakeClient()
    assert (
        client_module.update(client, args)["next"] == "review_then_update_with_approve"
    )
    assert [body["capability"] for op, body in client.calls if op == "plan"] == [
        "app.update_check"
    ]
    args.approve = True
    client = FakeClient()
    result = client_module.update(client, args)
    plans = [body for op, body in client.calls if op == "plan"]
    assert [p["capability"] for p in plans] == ["app.update_check", "app.update_silent"]
    assert plans[1]["args"] == {
        "package": "site.rtime.mobile.control",
        "sha256": "b" * 64,
    }
    assert result["result"]["installed"] is False


def test_update_rechecks_existing_task_without_submitting_another_install(
    tmp_path, monkeypatch
):
    module = load("control")
    monkeypatch.setattr(module.time, "sleep", lambda _: None)
    client = FakeClient()
    request = client.request

    def pending(operation, body):
        result = request(operation, body)
        if operation == "result":
            result["result"]["attempt"] = {"id": "old", "state": "unknown"}
        return result

    client.request = pending
    args = argparse.Namespace(
        app="remote", status_only=False, approve=True, plans=tmp_path
    )
    answer = module.update(client, args)
    assert answer["next"] == "existing_update_use_status_only"
    assert answer["result"]["attempt"]["id"] == "old"
    assert [body["capability"] for op, body in client.calls if op == "plan"] == [
        "app.update_check"
    ]


@pytest.mark.parametrize("interactive", [False, True])
def test_old_bridge_never_silently_falls_back_to_installer_ui(
    tmp_path, monkeypatch, interactive
):
    module = load("control")
    monkeypatch.setattr(module.time, "sleep", lambda _: None)
    client = FakeClient()
    request = client.request

    def old(operation, body):
        result = request(operation, body)
        if "result" in result:
            result["result"].pop("silent_supported", None)
        return result

    client.request = old
    args = argparse.Namespace(
        app="remote",
        status_only=False,
        approve=True,
        plans=tmp_path,
        interactive=interactive,
    )
    result = module.update(client, args)
    plans = [body["capability"] for op, body in client.calls if op == "plan"]
    assert plans == (
        ["app.update_check", "app.update"] if interactive else ["app.update_check"]
    )
    if not interactive:
        assert result["next"].startswith("silent_update_requires")
        assert module.update_exit(result, 30) == 3


def test_default_resume_does_not_open_a_saved_system_confirmation(
    tmp_path, monkeypatch
):
    module = load("control")
    monkeypatch.setattr(module.time, "sleep", lambda _: None)
    client = FakeClient()
    args = argparse.Namespace(
        app="remote", approve=True, plans=tmp_path, resume="a" * 32, cancel=None
    )
    result = module.update(client, args)
    assert result["next"] == "interactive_task_requires_explicit_interactive"
    assert [b["capability"] for op, b in client.calls if op == "plan"] == [
        "app.update_status"
    ]


def test_wait_reconnects_by_query_only_and_script_exit_distinguishes_pending(
    monkeypatch,
):
    module = load("control")
    calls = []
    clock = [0.0]
    monkeypatch.setattr(module.time, "monotonic", lambda: clock[0])
    monkeypatch.setattr(
        module.time, "sleep", lambda seconds: clock.__setitem__(0, clock[0] + seconds)
    )

    def read(*args):
        calls.append(args[2])
        if len(calls) == 1:
            raise ValueError("self update disconnected")
        return dict(
            status="executed", result=dict(attempt=dict(id="same", state="installed"))
        )

    monkeypatch.setattr(module, "typed_command", read)
    pending = dict(
        status="executed", result=dict(attempt=dict(id="same", state="unknown"))
    )
    done = module.wait_update(
        None,
        argparse.Namespace(wait=15, plans=None),
        "site.rtime.mobile.control",
        pending,
    )
    assert calls == ["app.update_status", "app.update_status"]
    assert module.update_exit(done, 15) == 0
    assert module.update_exit(pending, 15) == 3
    assert module.update_exit(dict(status="refused"), 15) == 1
    assert module.command_exit(dict(status="unknown")) == 3
    assert module.command_exit(dict(status="refused")) == 1
    assert module.command_exit(dict(status="executed")) == 0
    assert (
        module.update_exit(dict(done, next="update_task_changed_use_original_id"), 15)
        == 3
    )
