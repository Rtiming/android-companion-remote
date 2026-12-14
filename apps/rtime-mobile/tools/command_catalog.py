# SPDX-License-Identifier: AGPL-3.0-only
"""Bundled command descriptions and status projections; no execution authority."""

import json
from pathlib import Path


def catalog():
    return json.loads(
        (Path(__file__).resolve().parents[1] / "command-catalog.json").read_text(
            encoding="utf-8"
        )
    )["commands"]


SCREEN_OFF_CAPABILITIES = frozenset(
    {
        "admin.status",
        "admin.packages",
        "admin.app_info",
        "admin.app_stop",
        "app.update_check",
        "app.update_status",
        "app.update_silent",
        "app.update_resume",
        "app.update_cancel",
        "device.diagnostics",
        "device.logs",
        "device.app_info",
        "device.auth_status",
        "device.app_crashes",
        "files.list",
        "files.stat",
        "files.read",
        "files.write",
        "files.recording_copy",
        "recording.library",
        "recording.queue",
        "recording.upload",
        "recording.pause",
        "recording.retry",
        "recording.check",
        "photos.configure",
        "photos.sync",
        "photos.status",
        "photos.cancel",
    }
)


def connection_status(current):
    state = current.get("availability", "unseen")
    age = current.get("health_age_seconds")
    fresh = isinstance(age, (int, float)) and 0 <= age <= 150
    latest = current.get("health") or {}
    guidance = {
        "ready": "连接可用；具体命令还需对应授权和应用版本。",
        "ready_legacy": "旧版连接可用，缺少新鲜的权限信息。",
        "disabled": "远控已关闭；在手机状态页开启。",
        "permission_missing": "在手机授权页检查界面与通知权限。",
        "standby_locked": "手机锁屏或熄屏，操作已暂停；解锁后重新查询。",
        "accessibility_waiting": "系统尚未连接界面服务；在手机授权页检查。",
        "reconnecting": "手机正在重新连接；保留原任务编号，稍后查询。",
        "stale": "手机已一段时间没有回报；检查网络、应用和系统后台设置。",
        "unseen": "尚未收到手机回报；检查两端设备绑定与连接配置。",
    }
    headless_active = bool(current.get("headless_active"))
    message = (
        "手机已息屏锁屏，后台无界面指令（相册/文件/诊断/录音/静默更新）可直接执行；界面操作需先解锁。"
        if state == "standby_locked" and headless_active
        else guidance.get(state, "当前连接状态未知。")
    )
    if state == "stale" and type(latest.get("enabled")) is bool:
        setting = "开启" if latest["enabled"] else "关闭"
        message = (
            f"上次手机上报远控已{setting}。当前控制通道没有新回报，手机是否联网待确认。"
        )
    return dict(
        last_reported_enabled=latest.get("enabled"),
        health_fresh=fresh,
        health_age_seconds=age,
        command_channel_ready=bool(current.get("active")),
        headless_active=headless_active,
        guidance=message,
    )


def diagnosis(status, device):
    current = next((d for d in status["devices"] if d["device"] == device), {})
    state = current.get("availability", "unseen")
    connection = connection_status(current)
    fresh = connection["health_fresh"]
    health = (current.get("health") or {}) if fresh else {}
    blocked = []
    if not current.get("active"):
        blocked.append(state)
    if not fresh:
        blocked.append("health_unknown")
    if fresh and not (health.get("admin_ready") and health.get("admin_enabled")):
        blocked.append("admin_permission_required")
    supported = []
    for entry in catalog():
        if entry.get("connection_mode") == "mailbox":
            supported.append(
                dict(
                    id=entry["id"],
                    interface=entry["interface"],
                    readiness="needs_check",
                    reasons=["file_mailbox_not_checked"],
                )
            )
            continue
        caps = entry.get("capabilities") or []
        headless_ok = (
            state == "standby_locked"
            and bool(current.get("headless_active"))
            and bool(caps)
            and all(c in SCREEN_OFF_CAPABILITIES for c in caps)
        )
        reasons = [] if (current.get("active") or headless_ok) else [state]
        if not fresh:
            reasons.append("health_unknown")
        elif health.get("version_code", 0) < entry["minimum_remote_code"]:
            reasons.append("remote_update_required")
        if (
            "admin" in entry["requires"]
            and fresh
            and "admin_permission_required" in blocked
        ):
            reasons.append("admin_permission_required")
        # Relay health has no recording app version. Never invent its readiness.
        if entry["minimum_recording_code"]:
            reasons.append("recording_version_not_observed")
        supported.append(
            dict(
                id=entry["id"],
                interface=entry["interface"],
                readiness="needs_check" if reasons else "reported_ready",
                reasons=reasons,
            )
        )
    return dict(
        schema_version=1,
        read_only=True,
        device=device,
        availability=state,
        **connection,
        blockers=blocked,
        commands=supported,
        note="只读取中继已有状态，不唤醒手机、不重放操作；reported_ready不是命令执行回执。",
    )
