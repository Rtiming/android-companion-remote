#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""核验后重绑本机客户端；保留设备、解释器与凭据配置，并修复快捷入口。"""

import argparse
import fcntl
import hashlib
import importlib.util
import json
import os
import re
import sys
import uuid
from pathlib import Path


def valid_device(name):
    return isinstance(name, str) and re.fullmatch(r"[a-z0-9-]{1,32}", name)


def read_devices(binding, directory):
    schema = binding.get("schema", 1)
    if type(schema) is not int:
        raise ValueError("Unsupported client binding schema")
    if schema == 1 and valid_device(binding.get("device")):
        default = binding["device"]
        return default, {default: {"config": str(directory / "operator.json")}}
    if schema != 2:
        raise ValueError("Unsupported or invalid client binding schema")
    default = binding.get("default_device")
    devices = binding.get("devices")
    if not (isinstance(devices, dict) and valid_device(default) and default in devices):
        raise ValueError("Invalid default device in client binding")
    for name, entry in devices.items():
        if not (
            valid_device(name)
            and isinstance(entry, dict)
            and isinstance(entry.get("config"), str)
            and Path(entry["config"]).is_absolute()
        ):
            raise ValueError("Invalid device entry in client binding")
    return default, devices.copy()


def bind(
    binding_file,
    bin_dir,
    *,
    apply=False,
    previous_binding=None,
    device=None,
    operator_config=None,
):
    binding_file = binding_file.absolute()
    options = dict(
        apply=apply,
        previous_binding=previous_binding,
        device=device,
        operator_config=operator_config,
    )
    if not apply:
        return _bind(binding_file, bin_dir, **options)
    # 并行增绑必须在同一把锁内读写；锁文件不随配置原子替换。
    lock = binding_file.with_name(binding_file.name + ".lock")
    fd = os.open(lock, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "rb") as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        return _bind(binding_file, bin_dir, **options)


def _bind(binding_file, bin_dir, *, apply, previous_binding, device, operator_config):
    source = Path(__file__).resolve().parent
    spec = importlib.util.spec_from_file_location(
        "mobile_binding_control", source / "control.py"
    )
    control = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(control)
    original = control.private_json(binding_file)
    default, devices = read_devices(original, binding_file.parent)
    if device is not None:
        if not valid_device(device):
            raise ValueError("Invalid device name")
        entry = devices.get(device, {})
        if operator_config is not None:
            operator_path = operator_config.expanduser().absolute()
        elif entry:
            operator_path = Path(entry["config"])
        else:
            operator_path = binding_file.with_name(f"operator-{device}.json")
        devices[device] = dict(entry, config=str(operator_path))
    elif operator_config is not None:
        raise ValueError("--operator-config requires --device")
    python = Path(original.get("python", sys.executable))
    if not python.is_absolute() or not python.is_file():
        raise ValueError(
            "Configured Python is unavailable; repair the interpreter first"
        )
    old_source = Path(original["script"]).parent

    def owned(root):
        return (
            root / "command_catalog.py",
            root / "development.py",
            root / "workflow.py",
            root.parent / "command-catalog.json",
        )

    old_owned = {str(path) for path in owned(old_source)}
    if original.get("schema") == 2:
        old_owned.add(str(old_source / "file_mailbox.py"))
    dependencies = {
        name: digest
        for name, digest in original.get("dependencies", {}).items()
        if name not in old_owned
    }
    # 未知依赖不静默丢弃，也不借重绑信任它的新内容。
    for name, digest in dependencies.items():
        path = Path(name)
        if (
            not path.is_absolute()
            or hashlib.sha256(path.read_bytes()).hexdigest() != digest
        ):
            raise ValueError("An additional pinned dependency changed")
    dependencies.update(
        {
            str(path): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in (*owned(source), source / "file_mailbox.py")
        }
    )
    current = dict(
        original,
        schema=2,
        default_device=default,
        devices=devices,
        python=str(python),
        script=str(source / "control.py"),
        sha256=hashlib.sha256((source / "control.py").read_bytes()).hexdigest(),
        dependencies=dependencies,
    )
    current.pop("device", None)
    target = bin_dir / "rtime-phone"
    wrapper = source / "rtime-phone"
    known_wrappers = {wrapper, old_source / "rtime-phone"}
    if previous_binding is not None:
        previous = control.private_json(previous_binding)
        previous_default, _ = read_devices(previous, previous_binding.absolute().parent)
        if previous_default != default:
            raise ValueError("Previous binding belongs to another device")
        known_wrappers.add(Path(previous["script"]).parent / "rtime-phone")
    if os.path.lexists(target):
        if target.is_symlink():
            link = Path(os.readlink(target))
            owned_shortcut = (
                link in known_wrappers
                or (target.parent / link).resolve() in known_wrappers
            )
        else:
            owned_shortcut = target.is_file() and any(
                candidate.is_file() and candidate.read_bytes() == target.read_bytes()
                for candidate in known_wrappers
            )
        if not owned_shortcut:
            raise ValueError(
                "Shortcut is owned by another program; choose another bin directory"
            )
    changed = (
        current != original
        or not target.is_symlink()
        or target.resolve() != wrapper
        or not os.access(target, os.X_OK)
    )
    result = dict(
        changed=changed,
        applied=False,
        binding=str(binding_file),
        shortcut=str(target),
        dependencies=len(dependencies),
        default_device=default,
        devices={name: entry["config"] for name, entry in devices.items()},
    )
    if not apply or not changed:
        return result
    # 原字节备份与新配置均为0600；安装不接触operator token。
    backup = binding_file.with_name(binding_file.name + ".before-" + uuid.uuid4().hex)
    control.private_write(backup, binding_file.read_bytes())
    bin_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    temporary = target.with_name(".rtime-phone-" + uuid.uuid4().hex)
    temporary.symlink_to(wrapper)
    try:
        control.replace_private(binding_file, current)
        os.replace(temporary, target)
    finally:
        temporary.unlink(missing_ok=True)
    result.update(applied=True, backup=str(backup))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--binding",
        type=Path,
        default=Path.home() / ".config/android-companion-remote/client.json",
    )
    parser.add_argument("--bin-dir", type=Path, default=Path.home() / ".local/bin")
    parser.add_argument(
        "--apply", action="store_true", help="Use only after validating this checkout"
    )
    parser.add_argument(
        "--previous-binding",
        type=Path,
        help="Private old binding proving ownership of a stale shortcut",
    )
    parser.add_argument("--device", help="Device to add or update")
    parser.add_argument(
        "--operator-config", type=Path, help="Operator config path for --device"
    )
    args = parser.parse_args()
    try:
        print(
            json.dumps(
                bind(
                    args.binding.expanduser().absolute(),
                    args.bin_dir.expanduser().absolute(),
                    apply=args.apply,
                    previous_binding=args.previous_binding,
                    device=args.device,
                    operator_config=args.operator_config,
                ),
                ensure_ascii=False,
                indent=2,
            )
        )
    except (ValueError, OSError, KeyError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
