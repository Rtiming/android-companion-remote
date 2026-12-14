# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 android-companion-remote contributors (see NOTICE)
"""Malformed native capability declarations must produce violations, not crashes."""

import importlib.util
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location(
    "mobile_contract_check", ROOT / "scripts/check-mobile-module-contracts.py"
)
assert spec and spec.loader
check = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = check
spec.loader.exec_module(check)


def module(tmp_path, **changes):
    manifest = {
        "version": "0.1.0",
        "layer": "feature",
        "status": "implemented",
        "extension_tier": "server_connector",
        "distribution": {"internal": "allowed", "store": "review_required"},
        "provides": [],
        "requires": [],
        "subscribes": [],
    }
    manifest.update(changes)
    return check.Module("fixture.module", "feature", tmp_path, manifest, "fixture")


@pytest.mark.parametrize("bucket", ["provides", "requires", "subscribes"])
@pytest.mark.parametrize(
    "value", [{"queries": []}, None, "x.y.query.v1", [None], [1], ["queries"]]
)
def test_invalid_capability_shapes_are_reported_without_graph_crash(
    tmp_path, bucket, value
):
    item = module(tmp_path, **{bucket: value})
    violations = []
    check.check_manifest_fields([item], violations)
    check.check_capability_graph([item], violations)
    assert any(v.contract == "manifest" and bucket in v.message for v in violations)
    assert check.capability_keys(item.manifest, bucket) == []


@pytest.mark.parametrize("version,expected_error", [("v1", False), ("v2", True)])
def test_valid_graph_preserves_major_version_contract(
    tmp_path, version, expected_error
):
    producer = module(tmp_path, provides=["fixture.data.query.v1"])
    consumer = module(tmp_path, requires=[f"fixture.data.query.{version}"])
    violations = []
    check.check_manifest_fields([producer, consumer], violations)
    check.check_capability_graph([producer, consumer], violations)
    assert bool(violations) is expected_error
    if expected_error:
        assert all(v.contract == "capability-graph" for v in violations)
        assert "主版本不匹配" in violations[0].message
