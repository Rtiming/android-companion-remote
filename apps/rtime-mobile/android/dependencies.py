#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Verify locked Android archives already present in an external dependency cache."""

import argparse
import hashlib
import io
import json
import re
import shutil
import zipfile
from pathlib import Path

from assemble import selected_modules


def prepare(app: Path, lane: str, cache: Path, out: Path) -> list[Path]:
    jars = []
    for path, _ in selected_modules(app, lane):
        lock = path.parent / "android-dependencies.lock.json"
        if not lock.exists():
            continue
        assets = out / "assets"
        assets.mkdir(exist_ok=True)
        shutil.copyfile(lock, assets / (path.parent.name + "-dependencies.json"))
        for notice in path.parent.glob("LICENSE.*"):
            shutil.copyfile(notice, assets / (path.parent.name + "-" + notice.name))
        for item in json.loads(lock.read_text(encoding="utf-8")):
            name = item["file"]
            if not re.fullmatch(r"[A-Za-z0-9_.-]+\.(aar|jar)", name):
                raise ValueError("Invalid dependency file")
            archive = cache / name
            if not archive.is_file() or archive.is_symlink():
                raise ValueError(
                    f"Missing locked archive {archive}; fetch the lock URL explicitly"
                )
            if archive.stat().st_size > 8 * 1024 * 1024:
                raise ValueError("Dependency archive too large")
            content = archive.read_bytes()
            if hashlib.sha256(content).hexdigest() != item["sha256"]:
                raise ValueError(f"Dependency hash mismatch: {name}")
            classes = (
                zipfile.ZipFile(io.BytesIO(content)).read("classes.jar")
                if name.endswith(".aar")
                else content
            )
            if hashlib.sha256(classes).hexdigest() != item["classes_sha256"]:
                raise ValueError(f"Dependency classes hash mismatch: {name}")
            target = out / (Path(name).stem + ".jar")
            target.write_bytes(classes)
            jars.append(target)
    return jars


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lane", required=True, choices=("admin_bridge",))
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    for jar in prepare(
        Path(__file__).resolve().parent.parent, args.lane, args.cache, args.out
    ):
        print(jar)
