# SPDX-License-Identifier: AGPL-3.0-only
"""Isolated clock/state and loopback HTTP tests; no real phones or credentials."""

import hashlib
import http.client
import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
from importlib.machinery import SourceFileLoader
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
loader = SourceFileLoader(
    "mobile_control_test", str(ROOT / "deploy/bin/rtime-mobile-control")
)
spec = importlib.util.spec_from_loader(loader.name, loader)
control = importlib.util.module_from_spec(spec)
sys.path.insert(0, str(ROOT / "deploy/bin"))
try:
    loader.exec_module(control)
finally:
    sys.path.pop(0)


@pytest.fixture
def relay():
    now = [100.0]
    relay = control.Relay(clock=lambda: now[0])
    relay.test_clock = now
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="a" * 32,
            packages=["site.rtime.test"],
            seconds=1800,
            consent="d" * 32,
            all_apps=False,
        ),
    )
    return relay


def binding(relay):
    return dict(epoch=relay.epoch, session="a" * 32)


def plan(relay, **changes):
    body = dict(
        **binding(relay),
        device="phone",
        id="b" * 32,
        capability="ui.snapshot",
        args={"package": "site.rtime.test"},
    )
    body.update(changes)
    return relay.dispatch("operator", None, "/v1/operator/plan", body)


def apply(relay):
    return relay.dispatch(
        "operator",
        None,
        "/v1/operator/apply",
        dict(**binding(relay), id="b" * 32, approved=True),
    )


def poll(relay):
    with relay.condition:
        return relay.poll("phone", binding(relay), wait=0)


def test_plan_requires_approval_and_claim_is_never_replayed(relay):
    assert plan(relay)["status"] == "planned"
    assert poll(relay) == {"idle": True}
    with pytest.raises(control.Refused):
        relay.dispatch(
            "operator",
            None,
            "/v1/operator/apply",
            dict(**binding(relay), id="b" * 32, approved=False),
        )
    assert apply(relay)["status"] == "queued"
    assert poll(relay)["id"] == "b" * 32
    assert poll(relay) == {"idle": True}
    assert apply(relay)["status"] == "dispatched"
    assert poll(relay) == {"idle": True}


def test_duplicate_id_with_other_content_and_unapproved_package_are_refused(relay):
    plan(relay)
    assert plan(relay)["status"] == "planned"
    with pytest.raises(control.Refused) as error:
        plan(relay, capability="ui.screenshot")
    assert error.value.reason == "id_conflict"
    with pytest.raises(control.Refused) as error:
        plan(relay, args={"package": "site.other.app"})
    assert error.value.reason == "package_not_allowed"
    with pytest.raises(control.Refused):
        plan(relay, capability="shell")


def test_expiry_close_and_restart_invalidate_old_authority(relay):
    plan(relay)
    apply(relay)
    poll(relay)
    relay.test_clock[0] += 61
    result = relay.dispatch(
        "operator", None, "/v1/operator/result", dict(**binding(relay), id="b" * 32)
    )
    assert result["status"] == "unknown"
    assert poll(relay) == {"idle": True}
    relay.dispatch("device", "phone", "/v1/device/close", binding(relay))
    with pytest.raises(control.Refused):
        poll(relay)
    restarted = control.Relay()
    with pytest.raises(control.Refused) as error:
        restarted.dispatch("device", "phone", "/v1/device/poll", binding(relay))
    assert error.value.reason == "epoch_changed"


def test_result_retry_is_idempotent_and_payload_expires(relay):
    plan(relay)
    apply(relay)
    poll(relay)
    body = dict(**binding(relay), id="b" * 32, status="executed", result={"nodes": []})
    first = relay.dispatch("device", "phone", "/v1/device/result", body)
    assert relay.dispatch("device", "phone", "/v1/device/result", body) == first
    with pytest.raises(control.Refused) as error:
        relay.dispatch(
            "device", "phone", "/v1/device/result", dict(body, result={"changed": True})
        )
    assert error.value.reason == "result_conflict"
    relay.test_clock[0] += 121
    receipt = relay.dispatch(
        "operator", None, "/v1/operator/result", dict(**binding(relay), id="b" * 32)
    )
    assert receipt["status"] == "executed" and receipt["result"] is None


def test_device_cannot_submit_operator_actions_or_another_device_result(relay):
    with pytest.raises(control.Refused) as error:
        relay.dispatch("device", "phone", "/v1/operator/status", {})
    assert error.value.status == 403
    plan(relay)
    apply(relay)
    poll(relay)
    relay.dispatch(
        "device",
        "other",
        "/v1/device/open",
        dict(
            session="a" * 32,
            packages=["site.rtime.test"],
            seconds=100,
            consent="d" * 32,
            all_apps=False,
        ),
    )
    with pytest.raises(control.Refused) as error:
        relay.dispatch(
            "device",
            "other",
            "/v1/device/result",
            dict(**binding(relay), id="b" * 32, status="executed", result={}),
        )
    assert error.value.reason == "wrong_device"


def test_new_session_does_not_inherit_old_commands(relay):
    plan(relay)
    apply(relay)
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="c" * 32,
            packages=["site.rtime.test"],
            seconds=100,
            consent="d" * 32,
            all_apps=False,
        ),
    )
    with pytest.raises(control.Refused):
        apply(relay)
    with relay.condition:
        assert relay.poll(
            "phone", dict(epoch=relay.epoch, session="c" * 32), wait=0
        ) == {"idle": True}


def test_payload_budget_and_idle_retention(relay, monkeypatch):
    monkeypatch.setattr(control, "MAX_RESULTS", 100)
    for letter in ("b", "c"):
        command_id = letter * 32
        plan(relay, id=command_id)
        relay.dispatch(
            "operator",
            None,
            "/v1/operator/apply",
            dict(**binding(relay), id=command_id, approved=True),
        )
        assert poll(relay)["id"] == command_id
        relay.dispatch(
            "device",
            "phone",
            "/v1/device/result",
            dict(
                **binding(relay),
                id=command_id,
                status="executed",
                result={"text": "x" * 70},
            ),
        )
        relay.test_clock[0] += 1
    assert relay.commands["b" * 32]["result"] is None
    assert relay.commands["c" * 32]["result"] is not None
    relay.test_clock[0] += 121
    # Server's regular service tick, without any request, drops expired bodies.
    server = control.Server(("127.0.0.1", 0), {}, relay)
    try:
        server.service_actions()
        assert relay.commands["c" * 32]["result"] is None
    finally:
        server.server_close()


def test_capacity_and_oversize_arguments_do_not_create_commands(relay):
    with pytest.raises(control.Refused):
        plan(relay, args={"package": "site.rtime.test", "text": "x" * 16384})
    assert not relay.commands
    relay.commands = {str(i): {} for i in range(1024)}
    with pytest.raises(control.Refused) as error:
        # Direct plan avoids pruning the synthetic capacity fixture.
        relay.plan(
            dict(
                **binding(relay),
                device="phone",
                id="b" * 32,
                capability="ui.snapshot",
                args={"package": "site.rtime.test"},
            )
        )
    assert error.value.reason == "command_limit"


def test_protocol_names_match_the_android_policy():
    names = set()
    for filename in (
        "remote-ui/src/RemotePolicy.kt",
        "app-update/src/UpdatePolicy.kt",
        "privilege-shizuku/src/AdminPolicy.kt",
        "device-commands/src/DevicePolicy.kt",
    ):
        source = (ROOT / "apps/rtime-mobile/modules/adapter" / filename).read_text()
        literal = re.search(r"val capabilities = setOf\((.*?)\)", source, re.S).group(1)
        names.update(re.findall(r'"([a-z._]+)"', literal))
    assert names == control.CAPABILITIES


def test_device_commands_refuse_scope_paths_and_unbounded_chunks(relay):
    query = {"package": "site.rtime.mobile", "offset": "0"}
    with pytest.raises(control.Refused):
        plan(relay, capability="recording.library", args=query)
    relay.sessions["phone"]["all_apps"] = True
    assert (
        plan(relay, capability="recording.library", args=query)["status"] == "planned"
    )
    for capability, args in (
        (
            "files.list",
            dict(
                package="site.rtime.mobile.control",
                root="inbox",
                path="../private",
                offset="0",
            ),
        ),
        (
            "files.list",
            dict(
                package="site.rtime.mobile.control", root="private", path="", offset="0"
            ),
        ),
        (
            "files.list",
            dict(
                package="site.rtime.mobile.control",
                root="inbox",
                path="/sdcard",
                offset="0",
            ),
        ),
        (
            "recording.upload",
            dict(
                package="site.rtime.mobile",
                root="inbox",
                path="one.mp3",
                version="a" * 64,
            ),
        ),
        ("device.logs", dict(package="com.android.settings")),
        ("device.diagnostics", dict(package="site.rtime.mobile.control", command="id")),
    ):
        with pytest.raises(control.Refused):
            control.device_arguments(capability, args)
    chunk = dict(
        package="site.rtime.mobile.control",
        path="owned.bin",
        transfer="c" * 32,
        sha256="d" * 64,
        bytes="65536",
        offset="0",
        data="e" * 87384,
    )
    assert (
        plan(relay, id="c" * 32, capability="files.write", args=chunk)["status"]
        == "planned"
    )
    for bad in (
        dict(chunk, data="e" * 87385),
        dict(chunk, path="a/b"),
        dict(chunk, bytes="16777217"),
        dict(chunk, offset="-1"),
    ):
        with pytest.raises(control.Refused):
            control.device_arguments("files.write", bad)


@pytest.mark.parametrize("capability", ["device.app_info", "device.app_crashes"])
def test_app_diagnostics_keep_target_scope_and_typed_arguments(relay, capability):
    assert plan(relay, capability=capability)["status"] == "planned"
    with pytest.raises(control.Refused) as error:
        plan(
            relay,
            id="c" * 32,
            capability=capability,
            args={"package": "com.miui.passwords"},
        )
    assert error.value.reason == "package_not_allowed"
    for args in (
        {"package": "com.app", "command": "id"},
        {"package": "com.app;id"},
        {"package": "x." + "a" * 241},
    ):
        with pytest.raises(control.Refused):
            control.device_arguments(capability, args)
    with pytest.raises(control.Refused):
        control.device_arguments("device.auth_status", {"package": "com.app"})


def test_shared_storage_filters_keep_typed_scope_and_time_boundaries():
    request = dict(
        package="site.rtime.mobile.control",
        root="shared",
        path="DCIM/Camera",
        offset="0",
        kind="images",
        since="1777132800000",
        until="1777651200000",
    )
    control.device_arguments("files.list", request)
    control.device_arguments("files.list", dict(request, path="Pictures/.hidden"))
    for bad in (
        dict(request, path="../data"),
        dict(request, path="/data/data"),
        dict(request, root="private"),
        dict(request, kind="shell"),
        dict(request, until=request["since"]),
        dict(request, since="-1"),
        dict(request, offset="20001"),
        {key: value for key, value in request.items() if key != "until"},
    ):
        with pytest.raises(control.Refused):
            control.device_arguments("files.list", bad)


def test_background_recording_commands_keep_fixed_roots_and_fields(relay):
    relay.sessions["phone"]["all_apps"] = True
    selected = dict(
        package="site.rtime.mobile.control",
        root="inbox",
        path="sample.wav",
        version="a" * 64,
    )
    assert (
        plan(relay, capability="files.recording_copy", args=selected)["status"]
        == "planned"
    )
    for changed in (
        dict(selected, root="recordings"),
        dict(selected, destination="elsewhere"),
        dict(selected, path="../one.wav"),
    ):
        with pytest.raises(control.Refused):
            control.device_arguments("files.recording_copy", changed)
    control.device_arguments("recording.check", {"package": "site.rtime.mobile"})
    with pytest.raises(control.Refused):
        control.device_arguments(
            "recording.check", {"package": "site.rtime.mobile", "enable": "true"}
        )


def test_update_continuation_binds_existing_task(relay):
    relay.sessions["phone"]["all_apps"] = True
    args = dict(package="site.rtime.mobile.control", id="d" * 32)
    assert plan(relay, capability="app.update_resume", args=args)["status"] == "planned"
    with pytest.raises(control.Refused):
        plan(relay, id="c" * 32, capability="app.update_cancel", args=dict(args, id=""))


@pytest.mark.parametrize("capability", ["app.update", "app.update_silent"])
def test_updates_retain_owner_scope_and_bind_only_fixed_package_and_digest(
    relay, capability
):
    with pytest.raises(control.Refused):
        plan(
            relay, capability="app.update_status", args={"package": "site.rtime.mobile"}
        )
    relay.sessions["phone"]["all_apps"] = True
    assert (
        plan(
            relay, capability="app.update_check", args={"package": "site.rtime.mobile"}
        )["status"]
        == "planned"
    )
    for args in (
        {"package": "com.android.settings", "sha256": "a" * 64},
        {"package": "site.rtime.mobile", "sha256": "bad"},
        {
            "package": "site.rtime.mobile",
            "sha256": "a" * 64,
            "url": "https://other.invalid/apk",
        },
    ):
        with pytest.raises(control.Refused):
            plan(relay, id="c" * 32, capability=capability, args=args)
    assert (
        plan(
            relay,
            id="d" * 32,
            capability=capability,
            args={"package": "site.rtime.mobile", "sha256": "a" * 64},
        )["status"]
        == "planned"
    )


def test_admin_commands_are_typed_and_remain_bound_to_scope(relay):
    assert plan(relay, capability="admin.status", args={})["status"] == "planned"
    for capability, args in (
        ("admin.status", {"shell": "id"}),
        ("admin.shell", {"package": "site.rtime.test", "command": "id"}),
        ("admin.app_launch", {"package": "site.rtime.other"}),
        ("admin.app_launch", {"package": "site.rtime.test;id"}),
        ("admin.key", {"package": "site.rtime.test", "key": "POWER"}),
        ("admin.app_stop", {"package": "site.rtime.test", "shell": "id"}),
    ):
        with pytest.raises(control.Refused):
            plan(relay, id="e" * 32, capability=capability, args=args)


def test_all_apps_scope_is_explicit_and_discovery_has_no_arbitrary_arguments(relay):
    assert plan(relay, capability="ui.foreground", args={})["status"] == "planned"
    with pytest.raises(control.Refused):
        plan(relay, id="c" * 32, capability="app.list", args={"shell": "invalid"})
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="e" * 32,
            packages=["site.rtime.test"],
            seconds=1800,
            consent="d" * 32,
            all_apps=True,
        ),
    )
    assert (
        plan(relay, session="e" * 32, args={"package": "site.other.app"})["status"]
        == "planned"
    )
    with pytest.raises(control.Refused):
        plan(relay, session="e" * 32, id="f" * 32, args={"package": "*"})


def test_sleep_resume_preserves_consent_but_never_old_commands(relay):
    plan(relay)
    apply(relay)
    relay.dispatch("device", "phone", "/v1/device/close", binding(relay))
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="c" * 32,
            packages=["site.rtime.test"],
            seconds=1800,
            consent="d" * 32,
            all_apps=False,
        ),
    )
    assert relay.status()["devices"][0]["active"]
    assert not relay.commands
    with pytest.raises(control.Refused):
        apply(relay)


def test_remote_stop_survives_sleep_service_restart_and_automatic_renewal(
    relay, tmp_path
):
    # Fake clock and one private temporary metadata file; no devices or external network.
    path = tmp_path / "revocations.json"
    relay.revocations = control.Revocations(path)
    relay.test_clock[0] += 1801
    assert not relay.status()["devices"][0]["active"]
    relay.dispatch(
        "operator", None, "/v1/operator/stop", dict(device="phone", **binding(relay))
    )
    assert path.stat().st_mode & 0o777 == 0o600
    restarted = control.Relay(revocations=control.Revocations(path))
    attempt = dict(
        session="c" * 32,
        packages=["site.rtime.test"],
        seconds=1800,
        consent="d" * 32,
        all_apps=True,
    )
    with pytest.raises(control.Refused) as error:
        restarted.dispatch("device", "phone", "/v1/device/open", attempt)
    assert error.value.reason == "remote_disabled"
    assert restarted.sessions == {}
    # Only a new explicit phone activation creates a new consent.
    restarted.dispatch(
        "device", "phone", "/v1/device/open", dict(attempt, consent="e" * 32)
    )
    assert restarted.status()["devices"][0]["active"]


def test_failed_stop_persistence_does_not_claim_disabled(relay, monkeypatch):
    def fail(*args):
        raise OSError("synthetic disk failure")

    monkeypatch.setattr(relay.revocations, "add", fail)
    with pytest.raises(OSError):
        relay.dispatch(
            "operator",
            None,
            "/v1/operator/stop",
            dict(device="phone", **binding(relay)),
        )
    assert relay.status()["devices"][0]["active"]


def test_http_auth_roles_and_body_boundary(relay):
    token = "synthetic-device-token"
    config = {
        "credentials": [
            dict(
                role="device",
                device="phone",
                sha256=hashlib.sha256(token.encode()).hexdigest(),
            )
        ]
    }
    server = control.Server(("127.0.0.1", 0), config, relay)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()

    def request(path, body, auth=None):
        connection = http.client.HTTPConnection(*server.server_address, timeout=3)
        try:
            headers = {} if auth is None else {"Authorization": "Bearer " + auth}
            connection.request("POST", path, json.dumps(body), headers)
            response = connection.getresponse()
            data = json.loads(response.read())
            return response.status, data
        finally:
            connection.close()

    try:
        assert request("/v1/operator/status", {})[0] == 401
        assert request("/v1/operator/status", {}, "incorrect")[0] == 401
        assert request("/v1/operator/status", {}, token)[0] == 403
        assert request("/v1/device/open?token=x", {}, token)[0] == 400
        connection = http.client.HTTPConnection(*server.server_address, timeout=3)
        try:
            connection.putrequest("POST", "/v1/device/result")
            connection.putheader("Authorization", "Bearer " + token)
            connection.putheader("Content-Length", str(control.MAX_BODY + 1))
            connection.endheaders()
            assert connection.getresponse().status == 413
        finally:
            connection.close()
        status, body = request("/v1/device/close", binding(relay), token)
        assert status == 200 and body == {"closed": True}
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)
    assert not thread.is_alive()


def test_operator_transport_has_no_write_retries_or_credential_leaks():
    spec = importlib.util.spec_from_file_location(
        "mobile_operator", ROOT / "apps/rtime-mobile/tools/control.py"
    )
    client_module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(client_module)
    import urllib.error

    class Failure:
        calls = 0

        def open(self, *args, **kwargs):
            self.calls += 1
            raise urllib.error.URLError("synthetic-sensitive-detail")

    client = object.__new__(client_module.Client)
    client.endpoint, client.token = "https://test.invalid", "synthetic-sensitive-token"
    client.opener = Failure()
    client.next_request_at = 0
    with pytest.raises(ValueError) as error:
        client.request("apply", {})
    assert client.opener.calls == 1
    assert "unknown" in str(error.value)
    assert "sensitive" not in str(error.value)
    assert (
        client_module.NoRedirect().redirect_request(None, None, None, None, None)
        is None
    )


def health_body(**changes):
    values = {k: True for k in control.validate_health.__globals__["BOOLS"]}
    values.update(
        locked=False,
        battery=70,
        boot=3,
        uptime_seconds=400,
        version_code=6,
        sessions=1,
        network_failures=0,
        network="wifi",
        last_error="none",
    )
    values.update(changes)
    return dict(instance="f" * 32, consent="d" * 32, health=values)


def heartbeat(relay, **changes):
    return relay.dispatch(
        "device", "phone", "/v1/device/health", health_body(**changes)
    )


def test_stale_lease_refuses_new_actions_but_poll_can_recover(relay):
    plan(relay)
    relay.test_clock[0] += 46
    assert relay.status()["devices"][0]["availability"] == "stale"
    with pytest.raises(control.Refused) as error:
        apply(relay)
    assert error.value.reason == "device_not_ready"
    assert poll(relay) == {"idle": True}
    assert apply(relay)["status"] == "queued"
    assert poll(relay)["id"] == "b" * 32


def test_locked_health_closes_commands_without_changing_consent(relay):
    heartbeat(relay)
    plan(relay)
    apply(relay)
    poll(relay)
    heartbeat(relay, interactive=False, locked=True)
    state = relay.status()["devices"][0]
    assert not state["active"] and state["availability"] == "standby_locked"
    assert relay.commands["b" * 32]["status"] == "unknown"
    assert not relay.revocations.contains("phone", "d" * 32)
    relay.test_clock[0] += 151
    assert relay.status()["devices"][0]["availability"] == "stale"


def test_presence_after_restart_is_stoppable_but_never_command_authority(tmp_path):
    relay = control.Relay(
        revocations=control.Revocations(tmp_path / "revocations.json")
    )
    heartbeat(relay, locked=True)
    state = relay.status()["devices"][0]
    assert state["session"] == "f" * 32
    with pytest.raises(control.Refused):
        plan(relay, session="f" * 32)
    relay.dispatch(
        "operator",
        None,
        "/v1/operator/stop",
        dict(device="phone", epoch=relay.epoch, session="f" * 32),
    )
    with pytest.raises(control.Refused) as error:
        heartbeat(relay)
    assert error.value.reason == "remote_disabled"
    restarted = control.Relay(
        revocations=control.Revocations(tmp_path / "revocations.json")
    )
    with pytest.raises(control.Refused):
        heartbeat(restarted)


@pytest.mark.parametrize(
    "changes",
    [
        dict(network="secret-ssid"),
        dict(battery=True),
        dict(boot="3"),
        dict(raw_text="private"),
        dict(last_error="private URL"),
    ],
)
def test_health_rejects_content_and_unbounded_values(relay, changes):
    with pytest.raises(control.Refused):
        heartbeat(relay, **changes)
    assert not relay.presence


def test_health_store_records_offline_time_and_reports_gaps(tmp_path):
    wall = [100000]
    store = control.HealthStore(tmp_path / "health.sqlite3", wall=lambda: wall[0])
    relay = control.Relay(clock=lambda: wall[0], health_store=store, devices={"phone"})
    server = control.Server(("127.0.0.1", 0), {}, relay)
    try:
        server.service_actions()
        wall[0] += 60
        heartbeat(relay, interactive=False, locked=True)
        server.service_actions()
        wall[0] += 120
        report = store.report("phone", 1)
        assert report["state_seconds"] == {"unseen": 60, "standby_locked": 60}
        assert (
            report["observed_seconds"] == 120 and report["unobserved_seconds"] == 3480
        )
        store.close()
        store = control.HealthStore(tmp_path / "health.sqlite3", wall=lambda: wall[0])
        assert store.report("phone", 1)["samples"] == 2
        wall[0] += 72 * 3600 + 1
        store.sample(relay.epoch, relay.status()["devices"], wall[0])
        assert store.db.execute("SELECT COUNT(*) FROM samples").fetchone()[0] == 1
        assert (tmp_path / "health.sqlite3").stat().st_mode & 0o777 == 0o600
    finally:
        server.server_close()
        store.close()


def test_health_store_rejects_symlink_or_public_file(tmp_path):
    path = tmp_path / "health.sqlite3"
    path.write_text("")
    path.chmod(0o644)
    with pytest.raises(ValueError):
        control.HealthStore(path)
    link = tmp_path / "linked"
    link.symlink_to(path)
    with pytest.raises(OSError):
        control.HealthStore(link)


def test_file_routes_use_device_credential_binding_and_need_no_ui_session(tmp_path):
    import base64

    store = control.FileInbox(tmp_path / "mailbox")
    relay = control.Relay(devices={"phone", "other"}, file_store=store)
    data = b"synthetic HTTP transfer"
    identity = "a" * 32
    opened = dict(
        id=identity,
        name="fixture.bin",
        bytes=len(data),
        sha256=hashlib.sha256(data).hexdigest(),
    )
    credentials = [
        dict(
            role="device",
            device="phone",
            sha256=hashlib.sha256(b"fixture-device").hexdigest(),
        ),
        dict(role="operator", sha256=hashlib.sha256(b"fixture-operator").hexdigest()),
    ]
    server = control.Server(("127.0.0.1", 0), dict(credentials=credentials), relay)
    worker = threading.Thread(target=server.serve_forever, daemon=True)
    worker.start()

    def request(role, route, body):
        connection = http.client.HTTPConnection(*server.server_address, timeout=3)
        try:
            connection.request(
                "POST",
                route,
                json.dumps(body),
                {
                    "Authorization": "Bearer fixture-" + role,
                    "Content-Type": "application/json",
                },
            )
            response = connection.getresponse()
            return response.status, json.loads(response.read())
        finally:
            connection.close()

    try:
        assert request("device", "/v1/device/files/open", opened)[0] == 200
        assert (
            request(
                "device",
                "/v1/device/files/chunk",
                dict(
                    id=identity,
                    offset=0,
                    data=base64.b64encode(data).decode(),
                    sha256=hashlib.sha256(data).hexdigest(),
                ),
            )[0]
            == 200
        )
        assert (
            request("device", "/v1/device/files/complete", dict(id=identity))[1][
                "state"
            ]
            == "ready"
        )
        assert request(
            "operator",
            "/v1/operator/files/read",
            dict(device="phone", id=identity, offset=0),
        )[1]["eof"]
        assert (
            request(
                "operator",
                "/v1/operator/files/status",
                dict(device="other", id=identity),
            )[0]
            == 409
        )
        assert (
            request("operator", "/v1/operator/files/list", dict(device="unknown"))[0]
            == 403
        )
        assert (
            request("device", "/v1/operator/files/list", dict(device="other"))[0] == 403
        )
        assert (
            request(
                "device", "/v1/device/files/status", dict(device="other", id=identity)
            )[0]
            == 409
        )
        assert request(
            "operator", "/v1/operator/files/delete", dict(device="phone", id=identity)
        )[1]["deleted"]
    finally:
        server.shutdown()
        server.server_close()
        worker.join(timeout=3)


@pytest.mark.parametrize(
    "capability,args",
    [
        (
            "ui.gesture",
            dict(snapshot="a" * 32, x1="0", y1="0", x2="10001", y2="0", duration="100"),
        ),
        (
            "ui.gesture",
            dict(snapshot="a" * 32, x1="NaN", y1="0", x2="1", y2="0", duration="100"),
        ),
        ("ui.drag", dict(snapshot="a" * 32, node="1", to_node="2", duration="0")),
        ("ui.swipe", dict(snapshot="a" * 32, node="1", direction="diagonal")),
        ("ui.editor_action", dict(snapshot="a" * 32, node="1", action="SHELL")),
        ("ui.select_text", dict(snapshot="a" * 32, node="1", start="4", end="2")),
        ("ui.global", dict(action="UNLOCK")),
        ("ui.tap", dict(snapshot="a" * 32, node="1", x="0")),
    ],
)
def test_new_ui_shapes_are_refused_before_queueing(relay, capability, args):
    with pytest.raises(control.Refused):
        plan(relay, capability=capability, args=dict(package="site.rtime.test", **args))
    assert not relay.commands


def test_file_cleanup_failure_does_not_stop_ui_relay(tmp_path):
    directory = tmp_path / "mailbox"
    store = control.FileInbox(directory)
    (directory / ("a" * 32 + ".json")).write_text("damaged synthetic checkpoint")
    events = []
    relay = control.Relay(file_store=store, audit=events.append)
    server = control.Server(("127.0.0.1", 0), {}, relay)
    try:
        server.service_actions()
        assert (
            relay.dispatch("operator", None, "/v1/operator/status", {})["devices"] == []
        )
        assert len(events) == 1 and events[0]["event"] == "file_store_cleanup_failed"
        server.service_actions()
        assert len(events) == 1
        assert "damaged" not in json.dumps(events)
    finally:
        server.server_close()


def test_two_device_sessions_only_dispatch_their_own_ui_commands(relay):
    tablet = dict(epoch=relay.epoch, session="e" * 32)
    relay.dispatch(
        "device",
        "tablet",
        "/v1/device/open",
        dict(
            session=tablet["session"],
            packages=["site.rtime.test"],
            seconds=1800,
            consent="f" * 32,
            all_apps=False,
        ),
    )
    phone_command = dict(binding(relay), id="b" * 32)
    tablet_command = dict(tablet, id="c" * 32)
    assert plan(relay)["status"] == "planned"
    assert plan(relay, device="tablet", **tablet_command)["status"] == "planned"
    for command in (phone_command, tablet_command):
        assert (
            relay.dispatch(
                "operator", None, "/v1/operator/apply", dict(command, approved=True)
            )["status"]
            == "queued"
        )

    assert {row["device"] for row in relay.status()["devices"] if row["active"]} == {
        "phone",
        "tablet",
    }
    with relay.condition:
        assert relay.poll("tablet", tablet, wait=0)["id"] == tablet_command["id"]
        assert relay.poll("tablet", tablet, wait=0) == {"idle": True}
    assert poll(relay)["id"] == phone_command["id"]
    with pytest.raises(control.Refused):
        relay.dispatch(
            "device",
            "tablet",
            "/v1/device/result",
            dict(phone_command, status="executed", result={}),
        )
    for device, command in (("phone", phone_command), ("tablet", tablet_command)):
        relay.dispatch(
            "device",
            device,
            "/v1/device/result",
            dict(command, status="executed", result={"nodes": []}),
        )
        assert (
            relay.dispatch("operator", None, "/v1/operator/result", command)["status"]
            == "executed"
        )


@pytest.mark.parametrize(
    "size, options, accepted",
    [
        (1, {}, False),
        (8, {}, True),
        (9, {}, False),
        (3, {"max_identities": 2}, False),
        (9, {"max_identities": 9}, True),
        (2, {"max_identities": True}, False),
        (2, {"max_identities": "9"}, False),
        (2, {"max_identities": 1}, False),
    ],
)
def test_relay_identity_count_is_configured_with_original_default(
    tmp_path, size, options, accepted
):
    config = tmp_path / "config.json"
    identities = [
        dict(role="device", device=f"fixture-{index}", sha256=f"{index:064x}")
        for index in range(size)
    ]
    config.write_text(
        json.dumps(dict(bind="127.0.0.1", credentials=identities, **options))
    )
    config.chmod(0o600)
    if accepted:
        assert control.load_config(config)[1]["credentials"] == identities
    else:
        with pytest.raises(control.Refused):
            control.load_config(config)


def test_issue_preview_keeps_credential_out_of_output(tmp_path):
    script = ROOT / "apps/rtime-mobile/tools/issue-device-identity.py"
    # CI可把pytest临时目录放在检出内，身份工具明确要求在源码之外生成文件。
    base = ROOT.parent if tmp_path.is_relative_to(ROOT) else tmp_path
    with tempfile.TemporaryDirectory(dir=base) as directory:
        tmp_path = Path(directory)
        isolated = dict(os.environ, TMPDIR=str(tmp_path))
        bad = subprocess.run(
            [sys.executable, script, "Tablet_1"], env=isolated, capture_output=True
        )
        assert bad.returncode == 2 and not list(tmp_path.iterdir())

        issued = subprocess.run(
            [sys.executable, script, "tablet"],
            env=isolated,
            capture_output=True,
            check=True,
        )
        (credential_file,) = tmp_path.iterdir()
        assert credential_file.stat().st_mode & 0o777 == 0o600
        credential = credential_file.read_bytes()
        assert re.fullmatch(rb"[A-Za-z0-9_-]{43}", credential)
        if credential in issued.stdout or credential in issued.stderr:
            pytest.fail("Credential was printed by the preview script", pytrace=False)
        assert str(credential_file).encode() in issued.stderr
        assert json.loads(issued.stdout) == dict(
            role="device",
            device="tablet",
            sha256=hashlib.sha256(credential).hexdigest(),
        )


def test_locked_screen_wake_never_opens_lease_or_replays():
    now = [100.0]
    relay = control.Relay(clock=lambda: now[0], devices={"tablet", "phone"})
    body = health_body(locked=True, interactive=False, version_code=19)

    def beat():
        return relay.dispatch("device", "tablet", "/v1/device/health", body)

    def operator(name, request):
        return relay.dispatch("operator", None, "/v1/operator/" + name, request)

    assert beat() == {"received": True}
    bind = dict(device="tablet", epoch=relay.epoch, session=body["instance"])
    first = operator("wake", bind)
    assert operator("wake", bind)["id"] == first["id"]
    assert not relay.sessions
    offer = beat()["screen_wake"]
    assert offer["id"] == first["id"] and offer["status"] == "dispatched"
    assert "screen_wake" not in beat()
    result = dict(
        epoch=relay.epoch,
        id=offer["id"],
        instance=body["instance"],
        consent=body["consent"],
        status="awake_locked",
    )
    with pytest.raises(control.Refused):
        relay.dispatch("device", "phone", "/v1/device/wake-result", result)
    relay.dispatch("device", "tablet", "/v1/device/wake-result", result)
    assert (
        operator(
            "wake-status", dict(device="tablet", epoch=relay.epoch, id=first["id"])
        )["status"]
        == "awake_locked"
    )
    second = operator("wake", bind)
    now[0] += 1801
    assert "screen_wake" not in beat()
    assert (
        operator(
            "wake-status", dict(device="tablet", epoch=relay.epoch, id=second["id"])
        )["status"]
        == "expired"
    )
    operator("wake", bind)
    operator("stop", bind)
    with pytest.raises(control.Refused):
        beat()
    with pytest.raises(control.Refused):
        operator("wake", bind)


def test_wake_bound_to_activation_and_current_apk():
    relay = control.Relay(devices={"tablet"})
    body = health_body(locked=True)
    relay.dispatch("device", "tablet", "/v1/device/health", body)
    bind = dict(device="tablet", epoch=relay.epoch, session=body["instance"])
    with pytest.raises(control.Refused):
        relay.dispatch("operator", None, "/v1/operator/wake", bind)
    body["health"]["version_code"] = 19
    relay.dispatch("device", "tablet", "/v1/device/health", body)
    old = relay.dispatch("operator", None, "/v1/operator/wake", bind)
    body["instance"] = "1" * 32
    assert "screen_wake" not in relay.dispatch(
        "device", "tablet", "/v1/device/health", body
    )
    assert relay.wakes["tablet"]["status"] == "cancelled"
    assert not relay.sessions and old["status"] == "queued"


@pytest.fixture
def unlock_relay():
    now, events = [100.0], []
    relay = control.Relay(
        clock=lambda: now[0], audit=events.append, devices={"phone", "tablet"}
    )
    relay.test_clock, relay.events = now, events
    heartbeat(relay, version_code=21, locked=True, interactive=False)
    return relay


def unlock_request(relay, **changes):
    body = dict(device="phone", epoch=relay.epoch, session="f" * 32, pin="023974")
    return relay.dispatch("operator", None, "/v1/operator/unlock", body | changes)


def unlock_status(relay, receipt):
    return relay.dispatch(
        "operator",
        None,
        "/v1/operator/unlock-status",
        dict(device="phone", epoch=receipt["epoch"], id=receipt["id"]),
    )


def unlock_poll(relay, *, device="phone", instance="f" * 32, consent="d" * 32):
    with relay.condition:
        return relay.unlock_poll(
            device, dict(instance=instance, consent=consent), wait=0
        )


def unlock_result(relay, receipt, status, **changes):
    value = (
        dict(
            epoch=receipt["epoch"],
            id=receipt["id"],
            instance="f" * 32,
            consent="d" * 32,
            status=status,
            method="accessibility",
        )
        | changes
    )
    return relay.dispatch("device", "phone", "/v1/device/unlock-result", value)


def test_unlock_is_single_delivery_and_audit_contains_only_metadata(unlock_relay):
    relay = unlock_relay
    receipt = unlock_request(relay)
    assert receipt == dict(
        epoch=relay.epoch,
        id=receipt["id"],
        status="queued",
        method=None,
        error=None,
        remaining_seconds=60,
    )
    assert receipt == unlock_status(relay, receipt)
    with pytest.raises(control.Refused) as error:
        unlock_result(relay, receipt, "unlocked")
    assert error.value.reason == "unlock_finished"
    with pytest.raises(control.Refused) as error:
        unlock_request(relay)
    assert (error.value.status, error.value.reason) == (409, "unlock_in_progress")
    assert heartbeat(relay, version_code=21, locked=True) == dict(
        received=True, unlock_pending=True
    )
    assert unlock_poll(relay, device="tablet") == {"idle": True}
    assert unlock_poll(relay, consent="a" * 32) == {"idle": True}
    assert unlock_poll(relay, instance="a" * 32) == {"idle": True}
    assert unlock_poll(relay)["pin"] == "023974"
    assert relay.unlocks["phone"]["pin"] is None
    assert unlock_status(relay, receipt)["status"] == "dispatched"
    assert unlock_poll(relay) == {"idle": True}
    with pytest.raises(control.Refused) as error:
        unlock_request(relay)
    assert error.value.reason == "unlock_in_progress"
    answer = unlock_result(relay, receipt, "unlocked", error="secret_023974")
    assert answer["status"] == "unlocked" and answer["error"] is None
    assert unlock_result(relay, receipt, "unlocked") == answer
    assert not relay.sessions
    assert [event["event"] for event in relay.events] == [
        "screen_unlock_queued",
        "screen_unlock_dispatched",
        "screen_unlock_result",
    ]
    assert all(
        event["device"] == "phone" and event["command"] == receipt["id"]
        for event in relay.events
    )
    assert "023974" not in json.dumps(
        [relay.events, relay.unlocks, relay.status(), answer]
    )


def test_unlock_enqueue_notifies_long_poll(unlock_relay, monkeypatch):
    from concurrent.futures import ThreadPoolExecutor

    waiting = threading.Event()
    original = unlock_relay.condition.wait

    def wait(timeout):
        waiting.set()
        return original(timeout)

    monkeypatch.setattr(unlock_relay.condition, "wait", wait)
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(
            unlock_relay.dispatch,
            "device",
            "phone",
            "/v1/device/unlock-poll",
            dict(instance="f" * 32, consent="d" * 32),
        )
        assert waiting.wait(2)
        receipt = unlock_request(unlock_relay)
        assert pending.result(timeout=2)["id"] == receipt["id"]


@pytest.mark.parametrize(
    "pin", [None, 1234, "123", "1" * 17, "１２３４", "1234\n", "1234;"]
)
def test_unlock_rejects_invalid_pin_without_recording_it(unlock_relay, pin):
    with pytest.raises(control.Refused) as error:
        unlock_request(unlock_relay, pin=pin)
    assert (error.value.status, error.value.reason) == (400, "invalid_pin")
    assert not unlock_relay.unlocks and not unlock_relay.events


@pytest.mark.parametrize(
    "change, reason",
    [
        (dict(device="bad"), "wrong_device"),
        (dict(device="tablet"), "unlock_not_supported"),
        (dict(epoch="a" * 32), "epoch_changed"),
        (dict(session="a" * 32), "session_closed"),
    ],
)
def test_unlock_checks_presence_and_identity(unlock_relay, change, reason):
    with pytest.raises(control.Refused) as error:
        unlock_request(unlock_relay, **change)
    assert error.value.reason == reason


def test_unlock_requires_upgrade_and_enabled_presence(unlock_relay):
    relay = unlock_relay
    heartbeat(relay, version_code=20, locked=True)
    with pytest.raises(control.Refused) as error:
        unlock_request(relay)
    assert error.value.reason == "unlock_not_supported"
    heartbeat(relay, version_code=21, locked=True, notifications=False)
    with pytest.raises(control.Refused) as error:
        unlock_request(relay)
    assert error.value.reason == "remote_disabled"


@pytest.mark.parametrize("taken, terminal", [(False, "expired"), (True, "unknown")])
def test_unlock_prune_clears_pin_at_deadline(unlock_relay, taken, terminal):
    relay = unlock_relay
    receipt = unlock_request(relay)
    if taken:
        unlock_poll(relay)
    relay.test_clock[0] += 60
    relay.prune()
    assert relay.unlocks["phone"]["pin"] is None
    assert unlock_status(relay, receipt)["status"] == terminal
    assert unlock_poll(relay) == {"idle": True}


@pytest.mark.parametrize("status", ["still_locked", "pin_rejected"])
def test_unlock_cooldown_ends_by_time_or_new_ready_session(unlock_relay, status):
    relay = unlock_relay

    def fail():
        receipt = unlock_request(relay)
        unlock_poll(relay)
        unlock_result(relay, receipt, status)
        relay.test_clock[0] += 299
        unlock_result(
            relay, receipt, status
        )  # Receipt retry does not extend the cooldown.
        with pytest.raises(control.Refused) as error:
            unlock_request(relay)
        assert (error.value.status, error.value.reason) == (429, "unlock_cooldown")

    fail()
    relay.test_clock[0] += 1
    fail()
    heartbeat(relay, version_code=21, locked=False)
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="a" * 32,
            consent="d" * 32,
            packages=["site.rtime.test"],
            all_apps=False,
            seconds=60,
        ),
    )
    assert unlock_request(relay, session="a" * 32)["status"] == "queued"


@pytest.mark.parametrize(
    "changes",
    [
        dict(instance="a" * 32),
        dict(consent="b" * 32),
        dict(method="shell"),
        dict(epoch="a" * 32),
        dict(id="a" * 32),
        dict(error="raw error"),
        dict(error="x" * 65),
    ],
)
def test_unlock_result_requires_bound_typed_receipt(unlock_relay, changes):
    receipt = unlock_request(unlock_relay)
    unlock_poll(unlock_relay)
    with pytest.raises(control.Refused):
        unlock_result(unlock_relay, receipt, "unlocked", **changes)
    assert unlock_status(unlock_relay, receipt)["status"] == "dispatched"


@pytest.mark.parametrize(
    "replacement", [dict(instance="a" * 32), dict(consent="b" * 32), dict()]
)
def test_unlock_cancellation_drops_queued_credential(unlock_relay, replacement):
    relay = unlock_relay
    receipt = unlock_request(relay)
    if replacement:
        relay.dispatch(
            "device",
            "phone",
            "/v1/device/health",
            health_body(version_code=21, locked=True) | replacement,
        )
    else:
        relay.dispatch(
            "operator",
            None,
            "/v1/operator/stop",
            dict(device="phone", epoch=relay.epoch, session="f" * 32),
        )
        with pytest.raises(control.Refused) as error:
            unlock_poll(relay)
        assert error.value.reason == "remote_disabled"
    assert unlock_status(relay, receipt)["status"] == "cancelled"
    assert relay.unlocks["phone"]["pin"] is None


def test_older_failed_unlock_result_does_not_reverse_new_ready_session(unlock_relay):
    relay = unlock_relay
    receipt = unlock_request(relay)
    unlock_poll(relay)
    heartbeat(relay, version_code=21, locked=False)
    relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="a" * 32,
            consent="d" * 32,
            packages=["site.rtime.test"],
            all_apps=False,
            seconds=60,
        ),
    )
    assert unlock_result(relay, receipt, "still_locked")["status"] == "still_locked"
    assert unlock_request(relay, session="a" * 32)["status"] == "queued"


def test_screen_off_capabilities_match_the_android_policy():
    names = set()
    for filename in (
        "app-update/src/UpdatePolicy.kt",
        "privilege-shizuku/src/AdminPolicy.kt",
        "device-commands/src/DevicePolicy.kt",
    ):
        source = (ROOT / "apps/rtime-mobile/modules/adapter" / filename).read_text()
        if "val screenOffCapabilities = capabilities" in source:
            literal = re.search(
                r"val capabilities = setOf\((.*?)\)", source, re.S
            ).group(1)
        else:
            literal = re.search(
                r"val screenOffCapabilities = setOf\((.*?)\)", source, re.S
            ).group(1)
        names.update(re.findall(r'"([a-z._]+)"', literal))
    ui_source = (
        ROOT / "apps/rtime-mobile/modules/adapter/remote-ui/src/RemotePolicy.kt"
    ).read_text()
    ui_literal = re.search(r"val capabilities = setOf\((.*?)\)", ui_source, re.S).group(
        1
    )
    ui_names = set(re.findall(r'"([a-z._]+)"', ui_literal))
    assert names == control.SCREEN_OFF_CAPABILITIES
    assert names.isdisjoint(ui_names)
    assert "admin.key" not in names and "admin.app_launch" not in names
    assert "app.update" not in names


def test_headless_lease_allows_screen_off_commands_and_blocks_ui(tmp_path):
    now = [1000.0]
    relay = control.Relay(
        devices={"phone"},
        revocations=control.Revocations(tmp_path / "revocations.json"),
        clock=lambda: now[0],
    )
    opened = relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="a" * 32,
            packages=["site.rtime.mobile.control", "site.rtime.mobile"],
            seconds=600,
            consent="d" * 32,
            all_apps=True,
            headless=True,
        ),
    )
    assert opened["epoch"] == relay.epoch
    heartbeat(relay, version_code=25, interactive=True, locked=False)
    # Queue an interactive command, then lock screen -> interactive command invalidated, headless session stays open
    plan(relay, id="1" * 32, capability="ui.foreground", args={})
    relay.dispatch(
        "operator",
        None,
        "/v1/operator/apply",
        dict(**binding(relay), id="1" * 32, approved=True),
    )
    poll(relay)
    heartbeat(relay, version_code=25, interactive=False, locked=True)
    state = relay.status()["devices"][0]
    assert state["availability"] == "standby_locked"
    assert state["active"] is False
    assert state["headless_active"] is True
    assert relay.commands["1" * 32]["status"] == "unknown"

    # UI / interactive commands must be refused while screen off
    for cap, args in (
        ("ui.foreground", {}),
        ("app.launch", {"package": "site.rtime.mobile.control"}),
        ("admin.key", {"package": "site.rtime.mobile.control", "key": "HOME"}),
        ("admin.app_launch", {"package": "site.rtime.mobile.control"}),
    ):
        with pytest.raises(control.Refused) as err:
            plan(relay, id="2" * 32, capability=cap, args=args)
        assert err.value.reason == "device_not_ready"

    # Headless commands (photos, files, diagnostics, admin.status) must work while screen off
    for idx, (cap, args) in enumerate(
        (
            ("photos.status", {"package": "site.rtime.mobile.control"}),
            (
                "photos.sync",
                {
                    "package": "site.rtime.mobile.control",
                    "folders": "DCIM/Camera",
                    "kind": "images",
                    "limit": "0",
                    "since": "0",
                },
            ),
            ("device.diagnostics", {"package": "site.rtime.mobile.control"}),
            (
                "files.list",
                {
                    "package": "site.rtime.mobile.control",
                    "root": "shared",
                    "path": "DCIM",
                    "offset": "0",
                },
            ),
            ("admin.status", {}),
        ),
        start=3,
    ):
        cid = f"{idx}" * 32
        assert plan(relay, id=cid, capability=cap, args=args)["status"] == "planned"
        assert (
            relay.dispatch(
                "operator",
                None,
                "/v1/operator/apply",
                dict(**binding(relay), id=cid, approved=True),
            )["status"]
            == "queued"
        )
        dispatched = poll(relay)
        assert dispatched["id"] == cid and dispatched["capability"] == cap
        done = relay.dispatch(
            "device",
            "phone",
            "/v1/device/result",
            dict(
                epoch=relay.epoch,
                session="a" * 32,
                id=cid,
                status="executed",
                result={"ok": True},
            ),
        )
        assert done["status"] == "executed"

    # Wake request interrupts headless poll immediately with health_needed=True
    wake = relay.dispatch(
        "operator",
        None,
        "/v1/operator/wake",
        dict(device="phone", epoch=relay.epoch, session="a" * 32),
    )
    assert wake["status"] == "queued"
    polled = poll(relay)
    assert polled == {"idle": True, "health_needed": True}


def test_superseded_poll_from_newer_poll_does_not_steal_command(relay, monkeypatch):
    from concurrent.futures import ThreadPoolExecutor

    first_waiting = threading.Event()
    second_waiting = threading.Event()
    original = relay.condition.wait
    calls = 0

    def wait(timeout):
        nonlocal calls
        calls += 1
        if calls == 1:
            first_waiting.set()
        elif calls == 2:
            second_waiting.set()
        return original(timeout)

    monkeypatch.setattr(relay.condition, "wait", wait)
    with ThreadPoolExecutor(2) as pool:
        stale = pool.submit(
            relay.dispatch, "device", "phone", "/v1/device/poll", binding(relay)
        )
        assert first_waiting.wait(2)
        fresh = pool.submit(
            relay.dispatch, "device", "phone", "/v1/device/poll", binding(relay)
        )
        assert stale.result(timeout=2) == {"idle": True}
        assert second_waiting.wait(2)
        cid = "9" * 32
        assert (
            plan(relay, id=cid, capability="ui.foreground", args={})["status"]
            == "planned"
        )
        assert (
            relay.dispatch(
                "operator",
                None,
                "/v1/operator/apply",
                dict(**binding(relay), id=cid, approved=True),
            )["status"]
            == "queued"
        )
        dispatched = fresh.result(timeout=2)
        assert dispatched["id"] == cid
        assert dispatched["capability"] == "ui.foreground"


def test_health_retires_orphaned_poll_before_next_command(relay, monkeypatch):
    from concurrent.futures import ThreadPoolExecutor

    waiting = threading.Event()
    original = relay.condition.wait

    def wait(timeout):
        waiting.set()
        return original(timeout)

    monkeypatch.setattr(relay.condition, "wait", wait)
    with ThreadPoolExecutor(1) as pool:
        orphaned = pool.submit(
            relay.dispatch, "device", "phone", "/v1/device/poll", binding(relay)
        )
        assert waiting.wait(2)
        # 模拟端侧取消旧poll后先上报新health（如解锁后ACTION_USER_PRESENT触发）
        heartbeat(relay, interactive=True, locked=False)
        assert orphaned.result(timeout=2) == {"idle": True}

    cid = "8" * 32
    assert (
        plan(relay, id=cid, capability="ui.foreground", args={})["status"] == "planned"
    )
    assert (
        relay.dispatch(
            "operator",
            None,
            "/v1/operator/apply",
            dict(**binding(relay), id=cid, approved=True),
        )["status"]
        == "queued"
    )
    dispatched = poll(relay)
    assert dispatched["id"] == cid


def test_health_and_newer_unlock_poll_retire_orphaned_unlock_poll(
    unlock_relay, monkeypatch
):
    from concurrent.futures import ThreadPoolExecutor

    waiting = threading.Event()
    original = unlock_relay.condition.wait

    def wait(timeout):
        waiting.set()
        return original(timeout)

    monkeypatch.setattr(unlock_relay.condition, "wait", wait)
    with ThreadPoolExecutor(1) as pool:
        orphaned = pool.submit(
            unlock_relay.dispatch,
            "device",
            "phone",
            "/v1/device/unlock-poll",
            dict(instance="f" * 32, consent="d" * 32),
        )
        assert waiting.wait(2)
        heartbeat(unlock_relay, version_code=25, locked=True)
        assert orphaned.result(timeout=2) == {"idle": True}

    receipt = unlock_request(unlock_relay)
    dispatched = unlock_relay.dispatch(
        "device",
        "phone",
        "/v1/device/unlock-poll",
        dict(instance="f" * 32, consent="d" * 32),
    )
    assert dispatched["id"] == receipt["id"]


def test_waking_waiting_poll_does_not_falsely_refresh_last_seen(
    unlock_relay, monkeypatch
):
    from concurrent.futures import ThreadPoolExecutor

    now = [1000.0]
    unlock_relay.clock = lambda: now[0]
    heartbeat(unlock_relay, version_code=25, interactive=False, locked=True)
    unlock_relay.dispatch(
        "device",
        "phone",
        "/v1/device/open",
        dict(
            session="c" * 32,
            packages=["site.rtime.mobile.control"],
            seconds=1800,
            consent="d" * 32,
            all_apps=False,
            headless=True,
        ),
    )
    waiting = threading.Event()
    original = unlock_relay.condition.wait

    def wait(timeout):
        waiting.set()
        return original(timeout)

    monkeypatch.setattr(unlock_relay.condition, "wait", wait)
    with ThreadPoolExecutor(1) as pool:
        poll_future = pool.submit(
            unlock_relay.dispatch,
            "device",
            "phone",
            "/v1/device/poll",
            dict(epoch=unlock_relay.epoch, session="c" * 32),
        )
        assert waiting.wait(2)
        assert unlock_relay.sessions["phone"]["last_seen"] == 1000.0
        # 模拟对端 socket 在等待期间已静默断开，15 秒后控制端发解锁唤醒该等待线程；
        # last_seen 必须保持最初请求到达时间（1000.0），不能被唤醒循环伪刷新为 1015.0。
        now[0] = 1015.0
        unlock_request(unlock_relay, session="c" * 32)
        assert poll_future.result(timeout=2) == {"idle": True, "health_needed": True}
    assert unlock_relay.sessions["phone"]["last_seen"] == 1000.0
