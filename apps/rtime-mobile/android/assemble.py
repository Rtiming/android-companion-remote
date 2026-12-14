#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Android composition for the remote-control companion from module manifests, without a name list."""

from __future__ import annotations

import argparse
import json
import shutil
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"
ET.register_namespace("android", ANDROID[1:-1])


def selected_modules(app: Path, lane: str = "admin_bridge") -> list[tuple[Path, dict]]:
    if lane != "admin_bridge":
        raise ValueError("Unknown Android assembly lane")
    selected = []
    for path in sorted((app / "modules").glob("*/*/module.json")):
        manifest = json.loads(path.read_text(encoding="utf-8"))
        if (
            manifest["status"] not in {"spike", "implemented"}
            or "android" not in manifest["runtime"]
            or manifest["distribution"].get(lane, "forbidden") != "allowed"
            or manifest["data"]["gate"] == "blocked-on-p5"
        ):
            continue
        gate = manifest["data"]["gate"]
        if gate not in {"owner-approved", "not-applicable"}:
            raise ValueError(f"Unknown data gate: {manifest['id']}")
        if gate == "owner-approved" and not manifest["data"].get("owner_approval_ref"):
            raise ValueError(f"Missing owner approval reference: {manifest['id']}")
        selected.append((path, manifest))
    providers: dict[str, str] = {}
    for _, manifest in selected:
        for key in manifest["provides"]:
            if key in providers:
                raise ValueError(f"Duplicate capability provider: {key}")
            providers[key] = manifest["id"]
    for _, manifest in selected:
        missing = set(manifest["requires"]) - providers.keys()
        if missing and manifest["on_missing_requirement"] == "refuse_start":
            raise ValueError(
                f"Missing internal providers for {manifest['id']}: {sorted(missing)}"
            )
    return selected


def composition(
    here: Path,
    lane: str = "admin_bridge",
) -> tuple[list[Path], list[tuple[Path, dict]], ET.ElementTree]:
    app = here.parent
    selected = selected_modules(app, lane)
    sources = [p for p in (app / "kernel").rglob("*.kt") if "test" not in p.parts]
    sources += list((here / "src").glob("*.kt"))
    sources += list((app / "android-common").glob("*.kt"))
    tree = ET.parse(here / "AndroidManifest.xml")
    root = tree.getroot()
    application = root.find("application")
    if application is None or application.get(ANDROID + "allowBackup") != "false":
        raise ValueError("Companion shell must disable backup")
    if application.get(ANDROID + "usesCleartextTraffic") != "false":
        raise ValueError("Companion shell must use HTTPS")
    permissions = {
        node.get(ANDROID + "name") for node in root.findall("uses-permission")
    }
    for path, manifest in selected:
        sources += list((path.parent / "src").rglob("*.kt"))
        for permission in manifest["android"]["permissions"]:
            if permission not in permissions:
                root.insert(
                    0, ET.Element("uses-permission", {ANDROID + "name": permission})
                )
                permissions.add(permission)
    return sorted(sources), selected, tree


def assemble(
    here: Path, destination: Path | None = None, lane: str = "admin_bridge"
) -> dict:
    sources, selected, tree = composition(here, lane)
    result = {
        "lane": lane,
        "modules": [m["id"] for _, m in selected],
        "sources": len(sources),
    }
    if destination is not None:
        assets = destination / "assets"
        assets.mkdir()
        shutil.copyfile(
            here.parent / "module-contracts.json", assets / "module-contracts.json"
        )
        shutil.copyfile(
            here.parent / "command-catalog.json", assets / "command-catalog.json"
        )
        for path, manifest in selected:
            shutil.copyfile(path, assets / (manifest["id"] + ".json"))
        (assets / "composition.json").write_text(
            json.dumps(result) + "\n", encoding="utf-8"
        )
        (destination / "sources.txt").write_text(
            "".join(str(p) + "\n" for p in sources), encoding="utf-8"
        )
        tree.write(
            destination / "AndroidManifest.xml", encoding="utf-8", xml_declaration=True
        )
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--lane", choices=("admin_bridge",), default="admin_bridge")
    args = parser.parse_args()
    print(
        json.dumps(
            assemble(
                Path(__file__).resolve().parent.parent / "admin-bridge",
                args.out,
                args.lane,
            ),
            ensure_ascii=False,
        )
    )


if __name__ == "__main__":
    main()
