#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Prepare an immutable HTTPS update directory from verified owner-signed APKs.

This writes only the selected local output directory. Publishing is a separate
atomic copy to the existing static site; never copy signing or device state.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import subprocess
from pathlib import Path

POLICY = (
    Path(__file__).resolve().parents[1]
    / "modules/adapter/app-update/src/UpdatePolicy.kt"
)


def policy():
    source = POLICY.read_text()
    base = re.search(r'const val BASE = "([^"]+)"', source).group(1)
    packages = set(
        re.findall(
            r'"([^"]+)"', re.search(r"val packages = setOf\((.*?)\)", source).group(1)
        )
    )
    return base, packages


def inspect(apk: Path, tools: Path):
    verified = subprocess.run(
        [str(tools / "apksigner"), "verify", "--print-certs", str(apk)],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    signers = re.findall(
        r"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})", verified
    )
    if len(signers) != 1:
        raise ValueError("Expected one verified owner signer")
    badging = subprocess.run(
        [str(tools / "aapt"), "dump", "badging", str(apk)],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    identity = re.search(
        r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging
    )
    if not identity:
        raise ValueError("APK identity unavailable")
    package, code, version = identity.groups()
    data = apk.read_bytes()
    return dict(
        package=package,
        code=int(code),
        version=version,
        bytes=len(data),
        sha256=hashlib.sha256(data).hexdigest(),
    ), signers[0]


def manifest(artifacts, source, receipt):
    if not re.fullmatch(r"[a-f0-9]{40}", source):
        raise ValueError("Expected exact source SHA")
    if (
        receipt.get("sha") != source
        or receipt.get("verdict") != "success"
        or set(receipt.get("gates", {}).values()) != {"pass"}
        or len(receipt.get("gates", {})) != 4
        or not receipt.get("attempt_id")
        or receipt.get("attempt_id") != receipt.get("expected_attempt_id")
    ):
        raise ValueError("Exact source CI success receipt required")
    _, allowed = policy()
    if len(artifacts) != 2 or {item["package"] for item in artifacts} != allowed:
        raise ValueError("Only the two owner applications may be published")
    for item in artifacts:
        if (
            not isinstance(item["code"], int)
            or not 1 <= item["code"] <= 2_147_483_647
            or not 1 <= item["bytes"] <= 64 * 1024 * 1024
            or not re.fullmatch(r"[a-f0-9]{64}", item["sha256"])
            or not re.fullmatch(r"[A-Za-z0-9.+_-]{1,64}", item["version"])
        ):
            raise ValueError("Invalid release metadata")
    return dict(
        schema=1,
        channel="internal",
        source=source,
        packages=sorted(artifacts, key=lambda item: item["package"]),
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, action="append", required=True)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("--source", required=True)
    parser.add_argument("--ci-receipt", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    observed = [inspect(path, args.build_tools) for path in args.apk]
    if len({signer for _, signer in observed}) != 1:
        raise ValueError("Owner signatures differ between applications")
    value = manifest(
        [item for item, _ in observed],
        args.source,
        json.loads(args.ci_receipt.read_text()),
    )
    args.out.mkdir(mode=0o700, parents=True, exist_ok=False)
    (args.out / "apk").mkdir(mode=0o700)
    for path, (item, _) in zip(args.apk, observed):
        shutil.copyfile(path, args.out / "apk" / (item["sha256"] + ".apk"))
    (args.out / "manifest.json").write_text(
        json.dumps(value, ensure_ascii=False, indent=2) + "\n"
    )
    print(
        json.dumps(
            dict(
                output=str(args.out.absolute()),
                endpoint=policy()[0] + "manifest.json",
                packages=value["packages"],
            ),
            ensure_ascii=False,
        )
    )


if __name__ == "__main__":
    main()
