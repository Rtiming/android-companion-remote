# SPDX-License-Identifier: AGPL-3.0-only
"""开发前只读检查；复用具名命令，不自动安装、扩权或切换到ADB。"""

REMOTE = "site.rtime.mobile.control"
RECORDING = "site.rtime.mobile"


def check(client, plans, execute, command_exit, catalog):
    report = dict(
        schema_version=1,
        device=client.device,
        read_only=True,
        status="blocked",
        command_channel_ready=False,
        recording_commands_ready=False,
        checks=[],
        next=[],
    )

    def record(name, passed, **details):
        report["checks"].append(dict(check=name, passed=passed, **details))
        return passed

    def query(capability, arguments):
        try:
            receipt = execute(client, plans, capability, arguments)
        except ValueError as error:
            command_id = getattr(error, "command_id", None)
            record(capability, False, state="unknown", id=command_id)
            report["status"] = "unknown"
            report["next"].append(
                f"查询原任务：rtime-phone result {command_id}"
                if command_id
                else "尚未创建任务；检查连接状态后再做预检。"
            )
            return None
        code = command_exit(receipt)
        payload = receipt.get("result")
        passed = (
            receipt.get("status") == "executed"
            and code == 0
            and isinstance(payload, dict)
        )
        record(capability, passed, state=receipt.get("status"), id=receipt.get("id"))
        if not passed:
            if code == 3 or receipt.get("status") == "executed" and payload is None:
                report["status"] = "unknown"
            report["next"].append(f"查询原任务：rtime-phone result {receipt.get('id')}")
        return payload if passed else None

    status = client.request("status", {})
    device = next(
        (row for row in status["devices"] if row["device"] == client.device), {}
    )
    if not record(
        "connection",
        device.get("active") is True,
        availability=device.get("availability", "unseen"),
    ):
        report["next"].append("运行rtime-phone doctor；按手机授权页和状态页恢复连接。")
        return report

    diagnostics = query("device.diagnostics", {"package": REMOTE})
    if diagnostics is None:
        return report
    admin_ready = (
        diagnostics.get("admin_ready") is True
        and diagnostics.get("admin_enabled") is True
    )
    record("command_permission", admin_ready)
    if not admin_ready:
        report["next"].append(
            "在手机启动Shizuku，并在远控授权页开启本次开机的命令控制。"
        )

    apps = {row["package"]: row for row in diagnostics.get("apps", [])}
    versions = {}
    for name, package, minimum in (
        ("remote", REMOTE, max(entry["minimum_remote_code"] for entry in catalog)),
        (
            "recording",
            RECORDING,
            max(entry["minimum_recording_code"] for entry in catalog),
        ),
    ):
        installed = apps.get(package, {})
        code = installed.get("code")
        versions[name] = record(
            name + "_version",
            type(code) is int and code >= minimum,
            package=package,
            installed_code=code,
            minimum_code=minimum,
        )
        if not versions[name]:
            report["next"].append(
                f"先查看更新预览：rtime-phone update --app {name}。实际安装另需确认。"
            )

    if admin_ready:
        identity = query("admin.status", {})
        if identity is None:
            return report
        report["command_channel_ready"] = record(
            "shell_identity",
            identity.get("uid") == 2000 and identity.get("backend") == "shizuku",
            uid=identity.get("uid"),
            backend=identity.get("backend"),
        )
        if not report["command_channel_ready"]:
            report["next"].append(
                "命令后端未返回预期的shell身份；检查Shizuku启动方式和授权。"
            )
    report["recording_commands_ready"] = report["command_channel_ready"] and all(
        versions.values()
    )
    if report["recording_commands_ready"]:
        queue = query("recording.queue", {"package": RECORDING})
        report["recording_commands_ready"] = record(
            "recording_bridge",
            queue is not None
            and isinstance(queue.get("items"), list)
            and isinstance(queue.get("imports"), list)
            and type(queue.get("paused")) is bool,
        )
        if not report["recording_commands_ready"]:
            report["next"].append(
                "录音应用未返回可用队列；升级后先打开一次Rtime Mobile，再做预检。"
            )
    if all(row["passed"] for row in report["checks"]):
        report["status"] = "ready"
    report["note"] = (
        "检查命令身份、应用版本和录音队列通道；不等于新录音入库或长期在线验收。"
    )
    return report
