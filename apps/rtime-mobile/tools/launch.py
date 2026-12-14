#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Resolve a device name through the pinned client binding, then run control.py.

The binding (client.json, written by bind-client.py) pins the exact control.py and
its helper files by SHA-256, so a modified checkout is refused instead of silently
used with the operator credential.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import sys
from pathlib import Path

DEVICE = re.compile(r"[a-z0-9-]{1,32}")


def binding_path() -> Path:
    override = os.environ.get("COMPANION_CLIENT_BINDING")
    if override:
        return Path(override)
    return Path.home() / ".config/android-companion-remote/client.json"


def private_json(path: Path):
    # 凭据相关文件只接受本人所有、0600、非符号链接的普通文件。
    fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(fd, encoding="utf-8") as file:
        info = os.fstat(file.fileno())
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600:
            raise ValueError(f"{path} must be a regular file with mode 0600")
        if hasattr(os, "getuid") and info.st_uid != os.getuid():
            raise ValueError(f"{path} must be owned by the current user")
        return json.load(file)


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def resolve(device: str | None, config: Path):
    binding = private_json(config)
    if not isinstance(binding, dict) or binding.get("schema") != 2:
        raise ValueError("Unsupported client binding; run bind-client.py again")
    default, devices = binding.get("default_device"), binding.get("devices")
    if not isinstance(devices, dict) or default not in devices:
        raise ValueError("Invalid devices map in client binding")
    for name, entry in devices.items():
        if not (DEVICE.fullmatch(name) and isinstance(entry, dict)
                and isinstance(entry.get("config"), str) and Path(entry["config"]).is_absolute()):
            raise ValueError("Invalid device entry in client binding")
    selected = default if device is None else device
    if selected not in devices:
        raise ValueError("Device is not bound; preview with bind-client.py --device <name>, then --apply")
    script = Path(binding["script"])
    if not script.is_absolute() or not script.is_file() or digest(script) != binding.get("sha256"):
        raise ValueError("Pinned control.py is missing or changed; validate and repin before use")
    dependencies = binding.get("dependencies", {})
    if not isinstance(dependencies, dict) or str(script.with_name("file_mailbox.py")) not in dependencies:
        raise ValueError("Client binding must pin file_mailbox.py; validate and repin")
    for name, expected in dependencies.items():
        path = Path(name)
        if not path.is_absolute() or not path.is_file() or digest(path) != expected:
            raise ValueError("A pinned client dependency changed; validate and repin before use")
    python = Path(binding.get("python", sys.executable))
    if not python.is_absolute() or not python.is_file():
        raise ValueError("Configured client Python is unavailable")
    return str(python), str(script), devices[selected]["config"], selected


def command(arguments: list[str], device: str | None, config: Path) -> list[str]:
    if any(arg.startswith("--c") and "--config".startswith(arg.split("=", 1)[0]) for arg in arguments):
        raise ValueError("Use --device to select the bound operator configuration")
    python, script, operator_config, selected = resolve(device, config)
    if arguments[:1] != ["commands"]:
        operator = private_json(Path(operator_config))
        if not isinstance(operator, dict) or operator.get("device") != selected:
            raise ValueError("Operator configuration does not match the selected device")
    return [python, script, "--config", operator_config, *arguments]


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--device")
    parser.add_argument("arguments", nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    if args.device is not None and not DEVICE.fullmatch(args.device):
        parser.error("device must match [a-z0-9-]{1,32}")
    try:
        run = command(args.arguments, args.device, binding_path())
    except (OSError, ValueError, KeyError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False), file=sys.stderr)
        raise SystemExit(2)
    os.execv(run[0], run)


if __name__ == "__main__":
    main()
