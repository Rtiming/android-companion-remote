# SPDX-License-Identifier: AGPL-3.0-only
"""只用合成回执和临时配置；不连接手机或生产relay。"""

import argparse
import hashlib
import importlib.util
import json
import os
import subprocess
import sys
import threading
from pathlib import Path

import pytest

TOOLS = Path(__file__).resolve().parents[1] / "apps/rtime-mobile/tools"


def load(name):
    spec = importlib.util.spec_from_file_location(
        "test_mobile_" + name, TOOLS / (name + ".py")
    )
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture
def cli(monkeypatch):
    module = load("control")
    monkeypatch.setattr(module.time, "sleep", lambda _: None)
    return module


class Phone:
    endpoint = "https://fixture.invalid"
    device = "fixture"

    def __init__(
        self,
        *,
        active=True,
        permission=True,
        remote_code=16,
        recording_code=10,
        uid=2000,
    ):
        self.calls = []
        self.plans = {}
        self.online = active
        self.permission = permission
        self.codes = (recording_code, remote_code)
        self.uid = uid
        self.lost = None
        self.queue_available = True

    def active(self):
        return dict(epoch="a" * 32, session="b" * 32)

    def request(self, operation, body):
        self.calls.append((operation, body.copy()))
        if operation == "status":
            return dict(
                devices=[
                    dict(
                        device=self.device,
                        active=self.online,
                        availability="ready" if self.online else "standby_locked",
                    )
                ]
            )
        if operation == "plan":
            self.plans[body["id"]] = body
        if operation == self.lost:
            raise ValueError("lost response")
        if operation == "plan":
            return dict(status="planned", id=body["id"])
        if operation == "apply":
            return dict(status="dispatched", id=body["id"])
        command = self.plans[body["id"]]
        if command["capability"] == "device.diagnostics":
            result = dict(
                admin_ready=self.permission,
                admin_enabled=self.permission,
                apps=[
                    dict(package=package, code=code)
                    for package, code in zip(
                        ("site.rtime.mobile", "site.rtime.mobile.control"), self.codes
                    )
                ],
            )
        elif command["capability"] == "recording.queue":
            if not self.queue_available:
                return dict(
                    status="refused",
                    id=body["id"],
                    result={"error": "device_command_unavailable"},
                )
            result = dict(
                items=[{"title": "PRIVATE FIXTURE"}], imports=[], paused=False
            )
        else:
            result = dict(
                uid=self.uid,
                backend="shizuku",
                exit_code=0,
                timed_out=False,
                stdout="synthetic process output",
            )
        return dict(status="executed", id=body["id"], result=result)


def check(cli, tmp_path, phone):
    return load("development").check(
        phone,
        tmp_path / "plans",
        cli.typed_command,
        cli.command_exit,
        cli.command_catalog().catalog(),
    )


def test_preflight_executes_only_reads_and_retains_receipts(cli, tmp_path):
    phone = Phone()
    result = check(cli, tmp_path, phone)
    assert result["status"] == "ready"
    assert result["command_channel_ready"] and result["recording_commands_ready"]
    assert [plan["capability"] for plan in phone.plans.values()] == [
        "device.diagnostics",
        "admin.status",
        "recording.queue",
    ]
    assert {row["id"] for row in result["checks"] if row.get("id")} == set(phone.plans)
    assert "synthetic process output" not in json.dumps(result)
    assert "PRIVATE FIXTURE" not in json.dumps(result)
    assert all(
        "args" not in cli.private_json(path)
        for path in (tmp_path / "plans").glob("*.json")
    )


def test_preflight_installed_version_does_not_imply_recording_provider_ready(
    cli, tmp_path
):
    phone = Phone()
    phone.queue_available = False
    result = check(cli, tmp_path, phone)
    assert result["status"] == "blocked"
    assert result["command_channel_ready"] and not result["recording_commands_ready"]
    assert any("先打开一次" in step for step in result["next"])


def test_preflight_old_apps_distinguishes_command_control_from_recording(cli, tmp_path):
    result = check(cli, tmp_path, Phone(remote_code=9, recording_code=5))
    assert result["status"] == "blocked" and cli.command_exit(result) == 1
    assert result["command_channel_ready"] and not result["recording_commands_ready"]
    failures = {row["check"] for row in result["checks"] if not row["passed"]}
    assert failures == {"remote_version", "recording_version"}


def test_preflight_locked_or_missing_permission_never_submits_privileged_work(
    cli, tmp_path
):
    locked = Phone(active=False)
    assert check(cli, tmp_path, locked)["status"] == "blocked"
    assert [call[0] for call in locked.calls] == ["status"]
    denied = Phone(permission=False)
    assert not check(cli, tmp_path, denied)["command_channel_ready"]
    assert [p["capability"] for p in denied.plans.values()] == ["device.diagnostics"]


def test_preflight_checks_actual_shell_identity_not_only_permission_flag(cli, tmp_path):
    result = check(cli, tmp_path, Phone(uid=0))
    assert result["status"] == "blocked" and not result["command_channel_ready"]


def test_preflight_unknown_apply_stops_with_original_id_without_replay(cli, tmp_path):
    phone = Phone()
    phone.lost = "apply"
    result = check(cli, tmp_path, phone)
    assert result["status"] == "unknown" and cli.command_exit(result) == 3
    assert len(phone.plans) == 1
    assert [call[0] for call in phone.calls].count("apply") == 1
    assert next(iter(phone.plans)) in result["next"][0]


def test_plan_response_loss_preserves_original_id_before_network_and_no_content(
    cli, tmp_path, monkeypatch
):
    phone = Phone()
    phone.lost = "plan"
    monkeypatch.setattr(cli, "Client", lambda _: phone)
    config = tmp_path / "operator.json"
    cli.private_write(config, b"{}")
    body = tmp_path / "arguments.json"
    body.write_text(
        json.dumps(dict(package="site.rtime.fixture", text="PRIVATE FIXTURE"))
    )
    args = argparse.Namespace(
        operation="plan",
        config=config,
        plans=tmp_path / "plans",
        capability="ui.text",
        args_file=str(body),
    )
    with pytest.raises(cli.CommandError) as error:
        cli.run(args)
    command_id = error.value.command_id
    assert command_id in phone.plans
    saved = cli.private_json(args.plans / (command_id + ".json"))
    assert saved["id"] == command_id and "args" not in saved
    assert "PRIVATE FIXTURE" not in json.dumps(saved)
    assert [call[0] for call in phone.calls] == ["plan"]


@pytest.mark.parametrize(
    ("payload", "expected"),
    [
        ({"exit_code": 1}, 1),
        ({"exit_code": 0, "output_limited": True}, 1),
        ({"exit_code": None, "timed_out": True}, 3),
        ({"apps": [{"package": "site.rtime.mobile", "exit_code": 2}]}, 1),
        ({"apps": [{"package": "site.rtime.mobile", "timed_out": True}]}, 3),
        ({"exit_code": 0, "timed_out": False, "output_limited": False}, 0),
        ({"apps": ["site.rtime.fixture"]}, 0),
    ],
)
def test_executor_receipt_is_not_a_successful_process_exit(cli, payload, expected):
    assert cli.command_exit(dict(status="executed", result=payload)) == expected


def binding(cli, tmp_path):
    path = tmp_path / "config/client.json"
    data = dict(
        device="phone",
        script=str(tmp_path / "removed/tools/control.py"),
        python=sys.executable,
        sha256="old",
        extra="preserve",
        dependencies={},
    )
    cli.private_write(path, json.dumps(data).encode())
    return path, data


def test_binding_preview_apply_backup_and_idempotence(cli, tmp_path):
    module = load("bind-client")
    config, original = binding(cli, tmp_path)
    bins = tmp_path / "bin"
    assert module.bind(config, bins)["changed"] and not bins.exists()
    result = module.bind(config, bins, apply=True)
    assert result["applied"]
    assert json.loads(Path(result["backup"]).read_text()) == original
    bound = cli.private_json(config)
    assert bound["schema"] == 2 and bound["default_device"] == "phone"
    assert "device" not in bound and bound["extra"] == "preserve"
    assert bound["python"] == sys.executable
    assert bound["devices"] == {
        "phone": {"config": str(config.with_name("operator.json"))}
    }
    assert (
        hashlib.sha256(Path(bound["script"]).read_bytes()).hexdigest()
        == bound["sha256"]
    )
    for path, digest in bound["dependencies"].items():
        assert hashlib.sha256(Path(path).read_bytes()).hexdigest() == digest
    assert set(Path(name).name for name in bound["dependencies"]) == {
        "command_catalog.py",
        "development.py",
        "workflow.py",
        "file_mailbox.py",
        "command-catalog.json",
    }
    assert (bins / "rtime-phone").resolve() == TOOLS / "rtime-phone"
    assert not module.bind(config, bins, apply=True)["changed"]
    assert os.stat(config).st_mode & 0o777 == 0o600


def test_binding_preserves_existing_device_entries_when_adding_and_updating(
    cli, tmp_path
):
    module = load("bind-client")
    config, _ = binding(cli, tmp_path)
    bins = tmp_path / "bin"
    assert module.bind(config, bins, device="tablet", apply=True)["applied"]
    original = cli.private_json(config)
    assert original["devices"]["tablet"]["config"] == str(
        config.with_name("operator-tablet.json")
    )
    custom_path = tmp_path / "custom-tablet.json"
    module.bind(config, bins, device="tablet", operator_config=custom_path, apply=True)
    updated = cli.private_json(config)
    assert updated["default_device"] == original["default_device"]
    assert updated["devices"]["phone"] == original["devices"]["phone"]
    assert updated["devices"]["tablet"] == {"config": str(custom_path)}
    assert updated["dependencies"] == original["dependencies"]


@pytest.mark.parametrize(
    "name,env_device,args,expected",
    [
        ("rtime-phone", "", ["status"], "phone"),
        ("rtime-phone", "tablet", ["status"], "tablet"),
        ("rtime-phone", "phone", ["--device", "tablet", "status"], "tablet"),
        ("rtime-tablet", "", ["status"], "tablet"),
        ("rtime-tablet", "phone", ["status"], "phone"),
        ("rtime-phone", "", ["--device", "Tablet_1", "status"], None),
        ("rtime-phone", "", ["--device"], None),
    ],
)
def test_shortcut_routes_device_to_the_pinned_client(
    tmp_path, name, env_device, args, expected
):
    # 用假的control.py替身验证：快捷入口解析设备、校验绑定哈希后带对应operator配置执行。
    client = tmp_path / "client"
    client.mkdir()
    script = client / "control.py"
    script.write_text("import json,sys\nprint(json.dumps(sys.argv[1:]))\n")
    mailbox = client / "file_mailbox.py"
    mailbox.write_text("")
    configs = {}
    for device in ("phone", "tablet"):
        path = tmp_path / f"operator-{device}.json"
        path.write_text(json.dumps({"device": device}))
        path.chmod(0o600)
        configs[device] = {"config": str(path)}
    binding = tmp_path / "client.json"
    binding.write_text(
        json.dumps(
            {
                "schema": 2,
                "default_device": "phone",
                "devices": configs,
                "script": str(script),
                "sha256": hashlib.sha256(script.read_bytes()).hexdigest(),
                "python": sys.executable,
                "dependencies": {
                    str(mailbox): hashlib.sha256(mailbox.read_bytes()).hexdigest()
                },
            }
        )
    )
    binding.chmod(0o600)
    shortcut = tmp_path / name
    shortcut.symlink_to(TOOLS / "rtime-phone")
    run = subprocess.run(
        [str(shortcut), *args],
        env=dict(
            os.environ,
            HOME=str(tmp_path),
            RTIME_PHONE_DEVICE=env_device,
            COMPANION_CLIENT_BINDING=str(binding),
        ),
        capture_output=True,
        text=True,
        check=False,
    )
    if expected is None:
        assert run.returncode == 2 and not run.stdout
    else:
        assert run.returncode == 0, run.stderr
        assert json.loads(run.stdout) == [
            "--config",
            configs[expected]["config"],
            "status",
        ]


def test_binding_replaces_a_known_legacy_copy_of_the_shortcut(cli, tmp_path):
    module = load("bind-client")
    config, original = binding(cli, tmp_path)
    old_wrapper = Path(original["script"]).with_name("rtime-phone")
    old_wrapper.parent.mkdir(parents=True)
    old_wrapper.write_text("#!/bin/sh\n# Known legacy launcher\n")
    bins = tmp_path / "bin"
    bins.mkdir()
    target = bins / "rtime-phone"
    target.write_bytes(old_wrapper.read_bytes())

    assert module.bind(config, bins, apply=True)["applied"]
    assert target.is_symlink() and target.resolve() == TOOLS / "rtime-phone"


def test_control_cli_selects_the_device_from_each_config(
    cli, tmp_path, monkeypatch, capsys
):
    routed = []

    def request(client, operation, body):
        routed.append((client.device, operation, body))
        return {"device": client.device}

    monkeypatch.setattr(cli.Client, "request", request)
    for device, name in (
        ("phone", "operator.json"),
        ("tablet", "operator-tablet.json"),
    ):
        config = tmp_path / name
        cli.private_write(
            config,
            json.dumps(
                dict(endpoint="https://fixture.invalid", device=device, token="")
            ).encode(),
        )
        monkeypatch.setattr(
            sys, "argv", ["control.py", "--config", str(config), "stability"]
        )
        assert cli.main() == 0
        assert json.loads(capsys.readouterr().out)["device"] == device
    assert routed == [
        ("phone", "stability", {"device": "phone", "hours": 24}),
        ("tablet", "stability", {"device": "tablet", "hours": 24}),
    ]


def test_binding_refuses_other_program_before_changing_configuration(cli, tmp_path):
    module = load("bind-client")
    config, original = binding(cli, tmp_path)
    bins = tmp_path / "bin"
    bins.mkdir()
    (bins / "rtime-phone").write_text("unrelated program")
    with pytest.raises(ValueError, match="another program"):
        module.bind(config, bins, apply=True)
    assert json.loads(config.read_text()) == original
    assert not list(config.parent.glob("*.before-*"))


def test_binding_does_not_discard_or_trust_changed_additional_dependency(cli, tmp_path):
    module = load("bind-client")
    config, data = binding(cli, tmp_path)
    dependency = tmp_path / "extra.py"
    dependency.write_text("changed")
    data["dependencies"] = {str(dependency): "0" * 64}
    cli.replace_private(config, data)
    with pytest.raises(ValueError, match="additional pinned"):
        module.bind(config, tmp_path / "bin", apply=True)
    assert json.loads(config.read_text()) == data


def test_stale_shortcut_migration_requires_the_original_private_binding(cli, tmp_path):
    module = load("bind-client")
    config, data = binding(cli, tmp_path)
    old = tmp_path / "old.json"
    cli.private_write(old, json.dumps(data).encode())
    bins = tmp_path / "bin"
    bins.mkdir()
    (bins / "rtime-phone").symlink_to(Path(data["script"]).with_name("rtime-phone"))
    data["script"] = str(TOOLS / "control.py")
    cli.replace_private(config, data)
    with pytest.raises(ValueError, match="another program"):
        module.bind(config, bins, apply=True)
    assert module.bind(config, bins, apply=True, previous_binding=old)["applied"]
    assert (bins / "rtime-phone").resolve() == TOOLS / "rtime-phone"


class WorkflowPhone(Phone):
    def __init__(self):
        super().__init__(remote_code=11, recording_code=9)
        self.current = set()
        self.attempts = {}
        self.checked = 1
        self.waiting = 0
        self.pending = 0
        self.paused = False
        self.folder_granted = True
        self.lose_check = False
        self.completed_checks = set()

    def request(self, operation, body):
        if operation in {"plan", "apply", "status"}:
            if (
                operation == "apply"
                and self.lose_check
                and self.plans[body["id"]]["capability"] == "recording.check"
            ):
                self.calls.append((operation, body.copy()))
                raise ValueError("lost after apply")
            return super().request(operation, body)
        command = self.plans[body["id"]]
        capability = command["capability"]
        if capability not in {
            "app.update_check",
            "app.update_status",
            "app.update_silent",
            "recording.check",
            "recording.queue",
        }:
            return super().request(operation, body)
        self.calls.append((operation, body.copy()))
        package = command["args"]["package"]
        if capability.startswith("app.update"):
            if capability == "app.update_silent":
                self.current.add(package)
                self.attempts[package] = dict(
                    id=body["id"], state="installed", mode="silent"
                )
                self.codes = (
                    10 if "site.rtime.mobile" in self.current else 9,
                    16 if "site.rtime.mobile.control" in self.current else 11,
                )
            payload = dict(
                available=package not in self.current,
                silent_supported=True,
                candidate={"sha256": "d" * 64},
                attempt=self.attempts.get(package),
            )
        else:
            if (
                capability == "recording.check"
                and body["id"] not in self.completed_checks
            ):
                self.completed_checks.add(body["id"])
                self.checked += 1
            payload = dict(
                items=[dict(title="PRIVATE FIXTURE", state="verified")],
                imports=[],
                paused=self.paused,
                queue_total=201,
                queue_pending=self.pending,
                imports_pending=0,
                automatic_return=dict(
                    enabled=True,
                    folder_granted=self.folder_granted,
                    command_sync_supported=True,
                    since=1,
                    last_checked=self.checked,
                    waiting=self.waiting,
                    failed=0,
                    problem="",
                ),
            )
        return dict(status="executed", id=body["id"], result=payload)


def workflow_args(tmp_path, **overrides):
    return argparse.Namespace(
        **dict(
            dict(plans=tmp_path / "plans", approve=True, resume=None, wait=0),
            **overrides,
        )
    )


def test_silent_workflow_updates_checks_and_verifies_without_interface_commands(
    cli, tmp_path
):
    phone = WorkflowPhone()
    result = load("workflow").run(phone, workflow_args(tmp_path), cli, "ready")
    assert result["status"] == "complete" and result["silent"]
    writes = [
        plan["capability"]
        for plan in phone.plans.values()
        if plan["capability"] in {"app.update_silent", "recording.check"}
    ]
    assert writes == ["app.update_silent", "app.update_silent", "recording.check"]
    assert all(
        not plan["capability"].startswith("ui.")
        and plan["capability"] != "admin.app_launch"
        for plan in phone.plans.values()
    )
    assert result["recording"]["total"] == 201
    assert "PRIVATE FIXTURE" not in json.dumps(result)
    saved = cli.private_json(tmp_path / "workflows" / (result["workflow_id"] + ".json"))
    assert "PRIVATE FIXTURE" not in json.dumps(saved)
    assert len(saved["writes"]) == 3


def test_workflow_preview_has_no_network_and_paused_or_ungranted_never_writes(
    cli, tmp_path
):
    module, phone = load("workflow"), WorkflowPhone()
    assert module.run(phone, workflow_args(tmp_path, approve=False), cli, "ready")[
        "read_only"
    ]
    assert not phone.calls
    phone.paused = True
    assert (
        module.run(phone, workflow_args(tmp_path), cli, "sync")["status"] == "blocked"
    )
    phone.paused, phone.folder_granted = False, False
    assert (
        module.run(phone, workflow_args(tmp_path), cli, "sync")["next"]
        == "automatic_folder_permission_required"
    )
    assert all(plan["capability"] == "recording.queue" for plan in phone.plans.values())


def test_workflow_unknown_check_recovers_original_write_without_reapply(cli, tmp_path):
    module, phone = load("workflow"), WorkflowPhone()
    phone.lose_check = True
    args = workflow_args(tmp_path)
    first = module.run(phone, args, cli, "sync")
    assert first["status"] == "unknown"
    original = first["command_id"]
    assert original and first["writes"]["recording.check:site.rtime.mobile"] == original
    phone.lose_check = False
    args.resume = "latest"
    resumed = module.run(phone, args, cli, "sync")
    assert resumed["status"] == "complete"
    assert [
        body["id"] for operation, body in phone.calls if operation == "apply"
    ].count(original) == 1
    assert (
        len([p for p in phone.plans.values() if p["capability"] == "recording.check"])
        == 1
    )


@pytest.mark.parametrize("field", ["waiting", "pending"])
def test_workflow_does_not_claim_completion_from_truncated_or_unstable_queue(
    cli, tmp_path, field
):
    module, phone = load("workflow"), WorkflowPhone()
    setattr(phone, field, 1)
    args = workflow_args(tmp_path)
    first = module.run(phone, args, cli, "sync")
    assert first["status"] == "unknown" and cli.command_exit(first) == 3
    setattr(phone, field, 0)
    resumed = module.run(phone, args, cli, "sync")
    assert (
        resumed["status"] == "complete"
        and first["workflow_id"] == resumed["workflow_id"]
    )
    assert (
        len([p for p in phone.plans.values() if p["capability"] == "recording.check"])
        == 1
    )


def test_workflow_rejects_other_device_resume(cli, tmp_path):
    module, phone = load("workflow"), WorkflowPhone()
    phone.waiting = 1
    args = workflow_args(tmp_path)
    result = module.run(phone, args, cli, "sync")
    phone.device = "other"
    args.resume = result["workflow_id"]
    with pytest.raises(ValueError, match="another device"):
        module.run(phone, args, cli, "sync")


def test_workflow_original_install_result_can_recover_from_persistent_update_task(
    cli, tmp_path
):
    module, phone = load("workflow"), WorkflowPhone()
    journal = module.Journal(phone, workflow_args(tmp_path), cli, "ready")
    target = {"package": "site.rtime.mobile.control", "sha256": "d" * 64}
    first = journal.execute(phone, tmp_path / "plans", "app.update_silent", target)
    original = first["id"]
    request = phone.request

    def dropped(operation, body):
        if operation == "result" and body["id"] == original:
            raise ValueError("relay result evicted")
        return request(operation, body)

    phone.request = dropped
    result = journal.execute(phone, tmp_path / "plans", "app.update_silent", target)
    assert result["result"]["attempt"]["id"] == original
    assert (
        len([p for p in phone.plans.values() if p["capability"] == "app.update_silent"])
        == 1
    )
    with pytest.raises(ValueError, match="Candidate changed"):
        journal.execute(
            phone,
            tmp_path / "plans",
            "app.update_silent",
            dict(target, sha256="e" * 64),
        )


def test_workflow_concurrent_process_is_refused_before_network(cli, tmp_path):
    import fcntl

    directory = tmp_path / "workflows"
    directory.mkdir()
    phone = WorkflowPhone()
    with (directory / f".{phone.device}.lock").open("w") as stream:
        fcntl.flock(stream.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        result = load("workflow").run(phone, workflow_args(tmp_path), cli, "sync")
    assert result["next"] == "another_workflow_is_running" and not phone.calls


@pytest.mark.parametrize("resume", [None, "latest"])
def test_workflow_phone_uses_legacy_latest_and_tablet_starts_fresh(
    cli, tmp_path, resume
):
    module = load("workflow")
    phone, tablet = WorkflowPhone(), WorkflowPhone()
    phone.device, tablet.device = "phone", "tablet"
    args = workflow_args(tmp_path)
    old = module.Journal(phone, args, cli, "sync")
    directory = tmp_path / "workflows"
    latest = directory / "sync-phone-latest.json"
    legacy = directory / "sync-latest.json"
    latest.rename(legacy)

    new = module.Journal(tablet, args, cli, "sync")
    assert new.state["id"] != old.state["id"]
    args.resume = resume
    migrated = module.Journal(phone, args, cli, "sync")
    assert migrated.state["id"] == old.state["id"]
    assert cli.private_json(latest) == cli.private_json(legacy)
    assert cli.private_json(directory / "sync-tablet-latest.json") == {
        "id": new.state["id"]
    }


def test_workflow_devices_run_concurrently_without_sharing_latest(
    cli, tmp_path, monkeypatch
):
    module = load("workflow")
    phone, tablet = WorkflowPhone(), WorkflowPhone()
    phone.device, tablet.device = "phone", "tablet"
    args = workflow_args(tmp_path)
    entered, release = threading.Event(), threading.Event()
    run = module._run

    def hold_phone(client, *options):
        if client is phone:
            entered.set()
            assert release.wait(5)
        return run(client, *options)

    monkeypatch.setattr(module, "_run", hold_phone)
    results = []
    thread = threading.Thread(
        target=lambda: results.append(module.run(phone, args, cli, "sync"))
    )
    thread.start()
    try:
        assert entered.wait(5)
        assert (
            module.run(phone, args, cli, "sync")["next"]
            == "another_workflow_is_running"
        )
        tablet_result = module.run(tablet, args, cli, "sync")
        assert "workflow_id" in tablet_result
    finally:
        release.set()
        thread.join(timeout=5)
    assert not thread.is_alive()
    assert results[0]["workflow_id"] != tablet_result["workflow_id"]
    for device, result in (("phone", results[0]), ("tablet", tablet_result)):
        latest = tmp_path / "workflows" / f"sync-{device}-latest.json"
        assert cli.private_json(latest) == {"id": result["workflow_id"]}


def test_client_spaces_requests_for_a_continuous_action_stream(cli, monkeypatch):
    from io import BytesIO

    starts = []
    now = [10.0]
    monkeypatch.setattr(cli.time, "monotonic", lambda: now[0])

    def sleep(delay):
        now[0] += delay

    monkeypatch.setattr(cli.time, "sleep", sleep)

    def open_response(*args, **kwargs):
        starts.append(now[0])
        now[0] += 0.05
        return BytesIO(b"{}")

    client = cli.Client(
        dict(endpoint="https://fixture.invalid", device="tablet", token="")
    )
    monkeypatch.setattr(client.opener, "open", open_response)
    for operation in ("status", "plan", "apply", "result"):
        client.request(operation, {})
    assert starts == pytest.approx([10.0, 10.2, 10.4, 10.6])


def test_typed_command_backs_off_only_while_pending_and_keeps_original_id(
    cli, tmp_path, monkeypatch
):
    phone = Phone()
    delays = []
    monkeypatch.setattr(cli.time, "sleep", delays.append)
    pending = iter(["queued", "queued", "dispatched", "executed"])

    def request(operation, body):
        phone.calls.append((operation, body))
        if operation == "plan":
            return {"status": "planned"}
        if operation == "apply":
            return {"status": "queued"}
        return {"status": next(pending)}

    phone.request = request
    assert (
        cli.typed_command(phone, tmp_path / "plans", "ui.foreground", {})["status"]
        == "executed"
    )
    assert [operation for operation, _ in phone.calls] == ["plan", "apply"] + [
        "result"
    ] * 4
    assert delays == [0.2, 0.4, 0.6, 0.2]
    assert len({body["id"] for _, body in phone.calls}) == 1
