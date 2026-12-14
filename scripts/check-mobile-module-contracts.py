#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 android-companion-remote contributors (see NOTICE)
"""Rtime Mobile 模块契约门 —— Android 侧的 import-linter 对应物。

Python 侧用 `[tool.importlinter]` 三契约把「模块独立性」变成构建期的红灯
(`scripts/check-import-contracts.py`)。移动端需要同样的东西，但不能照搬工具:
import-linter 只认 Python。这个脚本读 `apps/rtime-mobile/module-contracts.json`
声明的契约，对 Kotlin 源码和 `module.json` 做静态检查。

**为什么是 Python 而不是 Gradle**: Gradle 工程还不存在(`apps/rtime-mobile/AGENTS.md`
的 21 项决定尚未拍板),而且 CI 主机上没有 Android Studio、没有 kotlinc。
本脚本只用标准库(**不含 tomllib**——最低支持 Python 3.10),
任何有 Python 3.10+ 的机器都能跑。等 Gradle 工程建起来后,
契约文件不变,由 build-logic 的约定插件读同一份声明,让规则在配置期也判红。

检查项:
  1. 目录结构与命名(目录名/包名/必备文件);
  2. module.json 可解析、必填字段齐、取值在枚举内;
  3. capability key 形状(<域>.<名>.<类>.v<主版本>);
  4. 契约一 分层单向: 内核不得 import 任何模块;
  5. 契约二 模块独立性: 模块之间不得互相 import;
  6. 契约三 内核无平台依赖: 内核不得 import android.*;
  7. 契约四 平台用法必须在 manifest 里声明;
  8. capability 图: provides 唯一、requires 有人提供或声明降级;
  9. 敏感数据必填三件(落点/schema/谁消费)与 P5 数据门;
 10. 权限与扩展档位一致(声明权限就不可能是热加档位);
 11. FGS type 与配套权限一致(Android 14+ 要求);
 12. app-store 白名单与模块分发档位是两道独立的门;
 13. 有实现的模块必须有自测。

用法:
  python3 scripts/check-mobile-module-contracts.py
  python3 scripts/check-mobile-module-contracts.py --json

退出码: 0 = 契约全守; 1 = 违反或工具错误(CI 醒目回报)。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MOBILE = ROOT / "apps" / "rtime-mobile"
CONTRACTS = MOBILE / "module-contracts.json"

IMPORT_RE = re.compile(r"^\s*import\s+([A-Za-z_][A-Za-z0-9_.]*)", re.MULTILINE)
PACKAGE_RE = re.compile(r"^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)", re.MULTILINE)
CAPABILITY_RE = re.compile(
    r"^[a-z0-9]+(\.[a-z0-9_]+)+\.(query|action|event|card)\.v[0-9]+$"
)

VALID_LAYERS = {"feature", "adapter"}
VALID_STATUS = {"reserved": False, "spike": True, "implemented": True}
VALID_DISTRIBUTION = {"allowed", "review_required", "forbidden"}
VALID_GATE = {"not-applicable", "blocked-on-p5", "owner-approved"}
VALID_ON_MISSING = {"refuse_start", "degrade"}

# 与 kernel/contract/Contract.kt 的 ExtensionTier 保持一致。改一处要同步另一处;
# 第 10 项检查会因为不同步而误判,那正是希望发生的 —— 静默漂移才是危险的。
HOT_LOADABLE_TIERS = {"server_connector", "server_driven_card", "server_workflow"}
DEFERRED_TIER = "deferred_compiled_feature"
RELEASE_TIER = "signed_app_release"
VALID_TIERS = HOT_LOADABLE_TIERS | {DEFERRED_TIER, RELEASE_TIER}

# gateRequired 的敏感级别,与 Contract.kt 的 Sensitivity 一致。
GATE_REQUIRED_SENSITIVITY = {
    "screen-content",
    "owner-files",
    "recording-audio",
    "precise-location",
    "health",
    "campus-credential",
}
VALID_SENSITIVITY = GATE_REQUIRED_SENSITIVITY | {"none", "personal-schedule"}

FGS_PERMISSION = {
    "specialUse": "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
    "microphone": "android.permission.FOREGROUND_SERVICE_MICROPHONE",
    "location": "android.permission.FOREGROUND_SERVICE_LOCATION",
    "connectedDevice": "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
    "dataSync": "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "health": "android.permission.FOREGROUND_SERVICE_HEALTH",
}


@dataclass
class Violation:
    contract: str
    where: str
    message: str

    def __str__(self) -> str:
        return f"[{self.contract}] {self.where}\n    {self.message}"


@dataclass
class Module:
    mid: str
    layer: str
    directory: Path
    manifest: dict
    package: str
    sources: list[Path] = field(default_factory=list)

    @property
    def status(self) -> str:
        return self.manifest.get("status", "")

    @property
    def runnable(self) -> bool:
        return VALID_STATUS.get(self.status, False)


def load_contracts() -> dict:
    if not CONTRACTS.is_file():
        raise SystemExit(f"找不到契约声明: {CONTRACTS}")
    return json.loads(CONTRACTS.read_text(encoding="utf-8"))


def discover(cfg: dict, out: list[Violation]) -> list[Module]:
    """扫 modules/<层>/<目录>/module.json。发现过程本身也是检查项。"""
    prefix = cfg["meta"]["module_package_prefix"]
    modules_root = MOBILE / "modules"
    if not modules_root.is_dir():
        out.append(Violation("structure", str(modules_root), "modules/ 目录不存在"))
        return []

    found: list[Module] = []
    for layer_dir in sorted(p for p in modules_root.iterdir() if p.is_dir()):
        if layer_dir.name not in VALID_LAYERS:
            out.append(
                Violation(
                    "structure",
                    rel(layer_dir),
                    f"modules/ 下出现未知层目录 {layer_dir.name}；只允许 {sorted(VALID_LAYERS)}",
                )
            )
            continue
        for mod_dir in sorted(p for p in layer_dir.iterdir() if p.is_dir()):
            mf = mod_dir / "module.json"
            if not mf.is_file():
                out.append(
                    Violation(
                        "structure",
                        rel(mod_dir),
                        "模块目录缺 module.json；没有 manifest 的目录不是模块",
                    )
                )
                continue
            try:
                manifest = json.loads(mf.read_text(encoding="utf-8"))
            except json.JSONDecodeError as exc:
                out.append(
                    Violation("structure", rel(mf), f"module.json 解析失败: {exc}")
                )
                continue

            mid = manifest.get("id")
            if not isinstance(mid, str) or not mid:
                out.append(Violation("structure", rel(mf), "module.json 缺 id"))
                continue

            expected_dir = mid.replace(".", "-")
            if mod_dir.name != expected_dir:
                out.append(
                    Violation(
                        "naming",
                        rel(mod_dir),
                        f"目录名应为 {expected_dir}（id={mid} 的 . 换成 -），实际 {mod_dir.name}",
                    )
                )

            declared_layer = manifest.get("layer")
            if declared_layer != layer_dir.name:
                out.append(
                    Violation(
                        "naming",
                        rel(mf),
                        f"module.json 声明 layer={declared_layer!r}，却放在 {layer_dir.name}/ 下",
                    )
                )

            package = prefix + "." + mid.replace(".", "_").replace("-", "_")
            sources = sorted(mod_dir.rglob("*.kt"))
            found.append(
                Module(mid, layer_dir.name, mod_dir, manifest, package, sources)
            )
    return found


def rel(p: Path) -> str:
    try:
        return str(p.relative_to(ROOT))
    except ValueError:
        return str(p)


def check_required_files(
    cfg: dict, modules: list[Module], out: list[Violation]
) -> None:
    naming = cfg.get("naming", {})
    for m in modules:
        for name in naming.get("required_files", []):
            if not (m.directory / name).is_file():
                out.append(Violation("naming", rel(m.directory), f"缺必备文件 {name}"))
        if m.runnable:
            for name in naming.get("required_files_when_runnable", []):
                target = m.directory / name
                if not target.is_file():
                    out.append(
                        Violation(
                            "naming",
                            rel(m.directory),
                            f"status={m.status}（有实现）却缺 {name}；"
                            "不给「先写代码后补测试」留口子",
                        )
                    )
                elif "fun moduleTests()" not in target.read_text(encoding="utf-8"):
                    out.append(
                        Violation(
                            "naming",
                            rel(target),
                            "缺 `fun moduleTests()`；运行器靠这个签名反射调用模块自测",
                        )
                    )


def check_manifest_fields(modules: list[Module], out: list[Violation]) -> None:
    for m in modules:
        mf = rel(m.directory / "module.json")
        d = m.manifest

        for key in ("version", "layer", "status", "extension_tier"):
            if key not in d:
                out.append(Violation("manifest", mf, f"缺必填字段 {key}"))

        if d.get("status") not in VALID_STATUS:
            out.append(Violation("manifest", mf, f"未知 status: {d.get('status')!r}"))
        tier = d.get("extension_tier")
        if tier not in VALID_TIERS:
            out.append(Violation("manifest", mf, f"未知 extension_tier: {tier!r}"))

        dist = d.get("distribution", {})
        for lane in ("internal", "store", "admin_bridge"):
            v = dist.get(lane)
            if v is not None and v not in VALID_DISTRIBUTION:
                out.append(
                    Violation("manifest", mf, f"未知 distribution.{lane}: {v!r}")
                )

        om = d.get("on_missing_requirement", "refuse_start")
        if om not in VALID_ON_MISSING:
            out.append(
                Violation("manifest", mf, f"未知 on_missing_requirement: {om!r}")
            )

        for bucket in ("provides", "requires", "subscribes"):
            value = d.get(bucket, [])
            if not isinstance(value, list):
                out.append(Violation("manifest", mf, f"{bucket} 须为字符串数组"))
                continue
            for key in value:
                if not isinstance(key, str) or not CAPABILITY_RE.fullmatch(key):
                    out.append(
                        Violation(
                            "manifest",
                            mf,
                            f"{bucket} 里的 capability key 形状不对: {key!r}；"
                            "要求 <域>.<名>.<类>.v<主版本>，类 ∈ query/action/event/card",
                        )
                    )
                if isinstance(key, str) and "*" in key:
                    out.append(
                        Violation("manifest", mf, f"不允许通配 capability: {key!r}")
                    )

        data = d.get("data", {})
        sens = data.get("sensitivity", "none")
        if sens not in VALID_SENSITIVITY:
            out.append(Violation("manifest", mf, f"未知 data.sensitivity: {sens!r}"))
        gate = data.get("gate", "not-applicable")
        if gate not in VALID_GATE:
            out.append(Violation("manifest", mf, f"未知 data.gate: {gate!r}"))

        # ── 检查 9: 敏感数据的「落点、schema、谁消费」三件必填 ──
        if sens in GATE_REQUIRED_SENSITIVITY:
            for field_name, label in (
                ("landing_zone", "落点"),
                ("schema_ref", "schema"),
                ("upload_channel", "上传通道"),
            ):
                if not data.get(field_name):
                    out.append(
                        Violation(
                            "data-gate",
                            mf,
                            f"sensitivity={sens} 但缺 data.{field_name}（{label}）；"
                            "仓库口径要求落点、schema、谁消费三件先定再写代码",
                        )
                    )
            if not data.get("readable_by"):
                out.append(
                    Violation(
                        "data-gate",
                        mf,
                        f"sensitivity={sens} 但缺 data.readable_by（谁消费）",
                    )
                )
            if gate == "not-applicable":
                out.append(
                    Violation(
                        "data-gate",
                        mf,
                        f"sensitivity={sens} 但 data.gate 是 not-applicable；"
                        "敏感数据必须显式记 P5 门禁状态",
                    )
                )
            if dist.get("store") == "allowed":
                out.append(
                    Violation(
                        "data-gate",
                        mf,
                        f"携带敏感数据 {sens} 却标 distribution.store=allowed；"
                        "公开发行须单独过权限/隐私/审核门",
                    )
                )

        # ── 检查 10: 声明了权限就不可能是热加档位 ──
        android = d.get("android", {})
        perms = set(android.get("permissions", []))
        fgs = set(android.get("foreground_service_types", []))
        if (perms or fgs) and tier in HOT_LOADABLE_TIERS:
            out.append(
                Violation(
                    "extension-tier",
                    mf,
                    f"声明了 Android 权限/FGS type，却标成可热加的 {tier}；"
                    "权限写在 APK merged manifest 里，运行时无法新增——"
                    f"档位应为 {RELEASE_TIER} 或 {DEFERRED_TIER}",
                )
            )

        # ── 检查 11: FGS type 与配套权限 ──
        for t in fgs:
            need = FGS_PERMISSION.get(t)
            if need is None:
                out.append(
                    Violation("manifest", mf, f"未知 foreground_service_type: {t!r}")
                )
            elif need not in perms:
                out.append(
                    Violation(
                        "manifest",
                        mf,
                        f"声明 FGS type {t} 但没有声明 {need}（Android 14+ 要求）",
                    )
                )

        # ── reserved 不得声明 provides ──
        if d.get("status") == "reserved" and d.get("provides"):
            out.append(
                Violation(
                    "manifest",
                    mf,
                    "status=reserved（无实现）却声明 provides；预留接入点不能提供能力",
                )
            )


def capability_keys(manifest: dict, bucket: str) -> list[str]:
    """Malformed declarations are reported by manifest validation, not graph parsing."""
    value = manifest.get(bucket, [])
    if not isinstance(value, list):
        return []
    return [
        key for key in value if isinstance(key, str) and CAPABILITY_RE.fullmatch(key)
    ]


def check_capability_graph(modules: list[Module], out: list[Violation]) -> None:
    providers: dict[str, list[Module]] = {}
    for m in modules:
        for key in capability_keys(m.manifest, "provides"):
            providers.setdefault(key, []).append(m)

    for key, owners in providers.items():
        if len(owners) > 1:
            prios = [o.manifest.get("priority") for o in owners]
            if any(p is None for p in prios) or len(set(prios)) != len(prios):
                out.append(
                    Violation(
                        "capability-graph",
                        key,
                        f"被 {', '.join(o.mid for o in owners)} 重复提供，且没有互不相同的 priority",
                    )
                )

    # 只比到主版本之前的部分,与内核 CapabilityRegistry 的判定保持一致
    provided_base = {k.rsplit(".v", 1)[0]: k for k in providers}
    for m in modules:
        degrade = m.manifest.get("on_missing_requirement") == "degrade"
        for need in capability_keys(m.manifest, "requires"):
            base = need.rsplit(".v", 1)[0]
            have = provided_base.get(base)
            if have is None:
                if not degrade:
                    out.append(
                        Violation(
                            "capability-graph",
                            m.mid,
                            f"requires {need}，仓库里没有任何模块提供它，"
                            "且 on_missing_requirement 不是 degrade",
                        )
                    )
            elif have.rsplit(".v", 1)[1] != need.rsplit(".v", 1)[1]:
                out.append(
                    Violation(
                        "capability-graph",
                        m.mid,
                        f"requires {need}，但实际提供的是 {have}（主版本不匹配）",
                    )
                )


def check_source_contracts(
    cfg: dict, modules: list[Module], out: list[Violation]
) -> None:
    meta = cfg["meta"]
    kernel_pkg = meta["kernel_package"]
    mod_prefix = meta["module_package_prefix"]
    by_package = {m.package: m for m in modules}

    forbidden_platform: list[str] = []
    require_declaration: list[str] = []
    for c in cfg.get("contracts", []):
        if c.get("type") == "forbidden" and kernel_pkg in c.get("source_packages", []):
            forbidden_platform = c.get("forbidden_prefixes", [])
        if c.get("type") == "manifest_consistency":
            require_declaration = c.get("forbidden_prefixes_requiring_declaration", [])

    # ── 契约一 + 契约三: 内核 ──
    for kt in sorted((MOBILE / "kernel").rglob("*.kt")):
        text = kt.read_text(encoding="utf-8")
        pkg = PACKAGE_RE.search(text)
        if not pkg or pkg.group(1) != kernel_pkg:
            out.append(
                Violation(
                    "layers-one-way",
                    rel(kt),
                    f"kernel/ 下的文件包名应为 {kernel_pkg}，实际 {pkg.group(1) if pkg else '缺 package 声明'}",
                )
            )
        for imp in IMPORT_RE.findall(text):
            if imp.startswith(mod_prefix + "."):
                out.append(
                    Violation(
                        "layers-one-way",
                        rel(kt),
                        f"内核 import 了模块 {imp}；内核一旦认识某个模块，"
                        "「新增模块只增不改」就不成立了",
                    )
                )
            for bad in forbidden_platform:
                if imp.startswith(bad):
                    out.append(
                        Violation(
                            "kernel-is-platform-free",
                            rel(kt),
                            f"内核 import 了平台符号 {imp}；"
                            "内核必须能在没有 Android 的机器上编译和测试",
                        )
                    )

    # ── 契约二 + 契约四: 模块 ──
    for m in modules:
        declared_android = bool(
            m.manifest.get("android", {}).get("permissions")
        ) or bool(m.manifest.get("android", {}).get("foreground_service_types"))
        for kt in m.sources:
            text = kt.read_text(encoding="utf-8")
            pkg = PACKAGE_RE.search(text)
            if not pkg or pkg.group(1) != m.package:
                out.append(
                    Violation(
                        "naming",
                        rel(kt),
                        f"包名应为 {m.package}，实际 "
                        f"{pkg.group(1) if pkg else '缺 package 声明'}",
                    )
                )
            for imp in IMPORT_RE.findall(text):
                if imp.startswith(mod_prefix + "."):
                    other = next(
                        (p for p in by_package if imp.startswith(p + ".")), None
                    )
                    if other and other != m.package:
                        out.append(
                            Violation(
                                "module-independence",
                                rel(kt),
                                f"模块 {m.mid} import 了模块 {by_package[other].mid} 的实现 ({imp})；"
                                "跨模块只能走 capability / query / action / event，"
                                "由 Capability Registry 解析",
                            )
                        )
                for bad in require_declaration:
                    if imp.startswith(bad) and not declared_android:
                        out.append(
                            Violation(
                                "android-usage-declared",
                                rel(kt),
                                f"用了平台符号 {imp}，但 module.json 的 android 段没有任何声明",
                            )
                        )


def check_store_allowlist(modules: list[Module], out: list[Violation]) -> None:
    path = MOBILE / "shells" / "app-store.modules.json"
    if not path.is_file():
        out.append(Violation("shell", rel(path), "缺 app-store 白名单文件"))
        return
    try:
        cfg = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        out.append(Violation("shell", rel(path), f"解析失败: {exc}"))
        return

    by_id = {m.mid: m for m in modules}
    for mid in cfg.get("modules", []):
        m = by_id.get(mid)
        if m is None:
            out.append(
                Violation("shell", rel(path), f"白名单引用了不存在的模块: {mid}")
            )
            continue
        store = m.manifest.get("distribution", {}).get("store", "review_required")
        if store != "allowed":
            out.append(
                Violation(
                    "shell",
                    rel(path),
                    f"模块 {mid} 在白名单里，但它自己的 distribution.store={store}；"
                    "白名单与模块分发档位是两道独立的门，两道都要过",
                )
            )


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--json", action="store_true", help="机器可读输出")
    args = ap.parse_args()

    out: list[Violation] = []
    cfg = load_contracts()
    modules = discover(cfg, out)
    check_required_files(cfg, modules, out)
    check_manifest_fields(modules, out)
    check_capability_graph(modules, out)
    check_source_contracts(cfg, modules, out)
    check_store_allowlist(modules, out)

    if args.json:
        print(
            json.dumps(
                {
                    "modules": [
                        {
                            "id": m.mid,
                            "layer": m.layer,
                            "status": m.status,
                            "extension_tier": m.manifest.get("extension_tier"),
                            "directory": rel(m.directory),
                        }
                        for m in modules
                    ],
                    "violations": [
                        {"contract": v.contract, "where": v.where, "message": v.message}
                        for v in out
                    ],
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return 1 if out else 0

    print(f"契约声明: {rel(CONTRACTS)}")
    print(f"发现模块 {len(modules)} 个:")
    for m in modules:
        print(
            f"  - {m.mid:<20} layer={m.layer:<8} status={m.status:<12} "
            f"tier={m.manifest.get('extension_tier')}"
        )
    print()
    if not out:
        print("契约全守: 0 violation(s)")
        return 0
    print(f"违反 {len(out)} 条:")
    for v in out:
        print(f"  {v}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
