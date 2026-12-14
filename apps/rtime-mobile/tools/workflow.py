# SPDX-License-Identifier: AGPL-3.0-only
"""Silent preparation and recording repair, with durable identities for every write."""

import argparse
import fcntl
import hashlib
import json
import os
import re
import time
import uuid

RECORDING = "site.rtime.mobile"
READS = {
    "app.update_check",
    "app.update_status",
    "device.diagnostics",
    "admin.status",
    "recording.queue",
}
WRITES = {"app.update_silent", "recording.check"}


class Journal:
    def __init__(self, client, args, api, mode):
        self.client, self.args, self.api = client, args, api
        self.directory = args.plans.parent / "workflows"
        latest = self.directory / f"{mode}-{client.device}-latest.json"
        previous = latest
        if not latest.exists() and client.device == "phone":
            # 旧版手机的指针只读；通过原记录核对设备、端点和操作。
            previous = self.directory / (mode + "-latest.json")
        resume = args.resume
        record = None
        if resume == "latest" or (not resume and previous.exists()):
            candidate = api.private_json(previous)["id"]
            record = self.load(candidate, mode)
            resume = candidate if resume or record["status"] != "complete" else None
        if resume:
            self.state = record if record is not None else self.load(resume, mode)
            self.path = self.directory / (resume + ".json")
        else:
            identity = uuid.uuid4().hex
            self.path = self.directory / (identity + ".json")
            self.state = dict(
                schema_version=1,
                id=identity,
                endpoint=client.endpoint,
                device=client.device,
                mode=mode,
                status="running",
                writes={},
                steps=[],
            )
            api.private_write(self.path, json.dumps(self.state).encode())
        api.replace_private(latest, {"id": self.state["id"]})

    def load(self, identity, mode):
        if not isinstance(identity, str) or not re.fullmatch(r"[a-f0-9]{32}", identity):
            raise ValueError("Invalid workflow ID")
        state = self.api.private_json(self.directory / (identity + ".json"))
        if (
            state.get("endpoint") != self.client.endpoint
            or state.get("device") != self.client.device
            or state.get("mode") != mode
        ):
            raise ValueError(
                "Workflow belongs to another device, endpoint or operation"
            )
        return state

    def save(self):
        self.api.replace_private(self.path, self.state)

    def execute(self, client, plans, capability, arguments):
        if capability in READS:
            return self.api.typed_command(client, plans, capability, arguments)
        if capability not in WRITES:
            raise ValueError("Workflow cannot change the phone interface")
        key = capability + ":" + arguments["package"]
        digest = hashlib.sha256(
            json.dumps(arguments, sort_keys=True).encode()
        ).hexdigest()
        entry = self.state["writes"].get(key)
        if entry:
            if entry["arguments_sha256"] != digest:
                raise ValueError(
                    "Candidate changed; resolve the original workflow before starting another"
                )
            plan = self.api.private_json(plans / (entry["id"] + ".json"))
            binding = {name: plan[name] for name in ("id", "session", "epoch")}
            try:
                return client.request("result", binding)
            except ValueError:
                if capability == "app.update_silent":
                    current = self.api.typed_command(
                        client,
                        plans,
                        "app.update_status",
                        {"package": arguments["package"]},
                    )
                    attempt = (current.get("result") or {}).get("attempt") or {}
                    if attempt.get("id") == entry["id"]:
                        return current
                raise self.api.CommandError(
                    "Original result is unavailable.", entry["id"]
                ) from None

        def retain(identity):
            self.state["writes"][key] = dict(id=identity, arguments_sha256=digest)
            self.save()

        return self.api.typed_command(
            client, plans, capability, arguments, journal=retain
        )

    def finish(self, status, next_step=None, **details):
        self.state["status"] = status
        self.state["next"] = next_step
        if details:
            self.state["details"] = details
        self.save()
        return dict(
            status=status,
            workflow_id=self.state["id"],
            silent=True,
            steps=self.state["steps"],
            writes={key: value["id"] for key, value in self.state["writes"].items()},
            next=next_step,
            **self.state.get("details", {}),
        )


def queue_summary(payload):
    automatic = payload.get("automatic_return") or {}
    return dict(
        enabled=automatic.get("enabled"),
        folder_granted=automatic.get("folder_granted"),
        paused=payload.get("paused"),
        since=automatic.get("since"),
        last_checked=automatic.get("last_checked"),
        problem=automatic.get("problem"),
        failed=automatic.get("failed"),
        waiting=automatic.get("waiting"),
        total=payload.get("queue_total"),
        pending=payload.get("queue_pending"),
        imports_pending=payload.get("imports_pending"),
    )


def sync(journal):
    client, args, api = journal.client, journal.args, journal.api

    def query():
        result = journal.execute(
            client, args.plans, "recording.queue", {"package": RECORDING}
        )
        if result.get("status") != "executed" or api.command_exit(result):
            raise api.CommandError("Recording queue is unavailable.", result.get("id"))
        return result["result"]

    payload = query()
    summary = queue_summary(payload)
    if payload.get("paused") is not False:
        return journal.finish(
            "blocked", "recordings_paused_use_explicit_retry", recording=summary
        )
    automatic = payload.get("automatic_return") or {}
    if not automatic.get("command_sync_supported"):
        return journal.finish("blocked", "recording_update_required", recording=summary)
    if (
        automatic.get("enabled") is not True
        or automatic.get("folder_granted") is not True
    ):
        return journal.finish(
            "blocked", "automatic_folder_permission_required", recording=summary
        )
    if "sync_before" not in journal.state:
        journal.state.update(
            sync_before=automatic["last_checked"], sync_since=automatic["since"]
        )
        journal.save()
    if automatic["since"] != journal.state["sync_since"]:
        return journal.finish("blocked", "automatic_folder_changed", recording=summary)
    receipt = journal.execute(
        client, args.plans, "recording.check", {"package": RECORDING}
    )
    code = api.command_exit(receipt)
    if receipt.get("status") != "executed" or code:
        return journal.finish(
            "unknown" if code == 3 else "blocked",
            "query_original_command",
            command_id=receipt.get("id"),
        )
    deadline = time.monotonic() + args.wait
    while True:
        payload = query()
        summary = queue_summary(payload)
        if (
            summary["paused"] is not False
            or not summary["enabled"]
            or not summary["folder_granted"]
            or summary["since"] != journal.state["sync_since"]
        ):
            return journal.finish(
                "blocked", "recording_configuration_changed", recording=summary
            )
        if summary["last_checked"] > journal.state["sync_before"]:
            if summary["problem"] or summary["failed"]:
                return journal.finish(
                    "blocked", "inspect_recording_status", recording=summary
                )
            if all(
                summary[field] == 0
                for field in ("waiting", "pending", "imports_pending")
            ):
                journal.state["steps"].append(
                    dict(
                        step="recording_sync",
                        status="complete",
                        command_id=receipt.get("id"),
                    )
                )
                return journal.finish("complete", recording=summary)
        if time.monotonic() >= deadline:
            return journal.finish(
                "unknown", "resume_workflow_to_query_progress", recording=summary
            )
        time.sleep(min(5, max(0, deadline - time.monotonic())))


def _run(client, args, api, mode):
    if not args.approve:
        return dict(
            status="blocked",
            read_only=True,
            silent=True,
            next="review_then_supply_approve",
            actions=[
                "silent_update_remote",
                "silent_update_recording",
                "development_check",
                "recording_sync",
            ]
            if mode == "ready"
            else ["recording_sync"],
        )
    journal = Journal(client, args, api, mode)
    if journal.state["status"] == "complete":
        return journal.finish("complete", "workflow_already_complete")
    try:
        if mode == "ready":
            for app in ("remote", "recording"):
                options = argparse.Namespace(
                    plans=args.plans,
                    app=app,
                    approve=True,
                    status_only=False,
                    interactive=False,
                    resume=None,
                    cancel=None,
                    wait=args.wait,
                )
                result = api.update(client, options, execute=journal.execute)
                code = api.update_exit(result, args.wait)
                attempt = (result.get("result") or {}).get("attempt") or {}
                journal.state["steps"] = [
                    row
                    for row in journal.state["steps"]
                    if row["step"] != "update_" + app
                ]
                journal.state["steps"].append(
                    dict(
                        step="update_" + app,
                        status="complete" if code == 0 else "pending",
                        command_id=result.get("id"),
                        task_id=attempt.get("id"),
                        state=attempt.get("state"),
                        installed_code=(result.get("result") or {}).get(
                            "installed_code"
                        ),
                    )
                )
                journal.save()
                if code:
                    return journal.finish(
                        "unknown" if code == 3 else "blocked",
                        result.get("next") or "inspect_update_status",
                    )
            readiness = api.local_module("development").check(
                client,
                args.plans,
                journal.execute,
                api.command_exit,
                api.command_catalog().catalog(),
            )
            journal.state["steps"] = [
                row
                for row in journal.state["steps"]
                if row["step"] != "development_check"
            ]
            journal.state["steps"].append(
                dict(
                    step="development_check",
                    status=readiness["status"],
                    checks=readiness["checks"],
                )
            )
            if readiness["status"] != "ready":
                return journal.finish(readiness["status"], readiness["next"])
        return sync(journal)
    except (ValueError, OSError, KeyError) as error:
        return journal.finish(
            "unknown",
            "query_original_command_or_resume_workflow",
            command_id=getattr(error, "command_id", None),
            error=str(error),
        )


def run(client, args, api, mode):
    if not re.fullmatch(r"[a-z0-9-]{1,32}", client.device):
        raise ValueError("Invalid device name")
    # 手机沿用旧锁，重绑前已启动的工作流仍能阻止同一台设备重复写入。
    lock_name = ".lock" if client.device == "phone" else f".{client.device}.lock"
    directory = args.plans.parent / "workflows"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    descriptor = os.open(
        directory / lock_name, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600
    )
    try:
        try:
            fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return dict(
                status="blocked", silent=True, next="another_workflow_is_running"
            )
        return _run(client, args, api, mode)
    finally:
        os.close(descriptor)
