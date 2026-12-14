#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""预览设备身份配置；只生成私有临时凭据文件。"""

import argparse
import hashlib
import json
import os
import re
import secrets
import sys
import tempfile
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("device", help="设备名，符合[a-z0-9-]{1,32}")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9-]{1,32}", args.device):
        parser.error("设备名须符合[a-z0-9-]{1,32}")

    directory = Path(tempfile.gettempdir()).resolve()
    if directory.is_relative_to(Path(__file__).resolve().parents[3]):
        parser.error("临时目录必须位于源码检出之外")
    token = secrets.token_urlsafe(32).encode("ascii")
    fd, filename = tempfile.mkstemp(prefix="rtime-mobile-identity-", dir=directory)
    try:
        with os.fdopen(fd, "wb") as stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(token)
    except OSError:
        Path(filename).unlink(missing_ok=True)
        raise
    print(
        json.dumps(
            dict(
                role="device",
                device=args.device,
                sha256=hashlib.sha256(token).hexdigest(),
            )
        )
    )
    print(
        f"新设备token保存在0600临时文件{filename}。请经标准输入存入密码库，核对后删除临时文件。",
        file=sys.stderr,
    )


if __name__ == "__main__":
    main()
