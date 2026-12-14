# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 android-companion-remote contributors (see NOTICE)
"""Native build resource/phase contracts with fake compiler and Java adapters."""

import os
import shutil
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def build(tmp_path):
    app = tmp_path / "apps/rtime-mobile"
    tools = app / "tools"
    tools.mkdir(parents=True)
    script = tools / "build.sh"
    shutil.copyfile(ROOT / "apps/rtime-mobile/tools/build.sh", script)
    (app / "kernel").mkdir()
    (app / "modules").mkdir()
    (app / "kernel/fixture.kt").write_text("// fixture\n")
    studio = tmp_path / "Android Studio.app"
    compiler = studio / "Contents/plugins/Kotlin/kotlinc/bin/kotlinc"
    compiler.parent.mkdir(parents=True)
    java_root = tmp_path / "java"
    (java_root / "bin").mkdir(parents=True)
    calls = tmp_path / "java-called"
    java = java_root / "bin/java"
    java.write_text('#!/bin/sh\nprintf called > "$JAVA_CALLS"\nexit 0\n')
    java.chmod(0o700)

    def run(compiler_exit=None, *args):
        if compiler_exit is not None:
            compiler.write_text(
                f"#!/bin/sh\nprintf 'fixture compiler diagnostic\\n'\nexit {compiler_exit}\n"
            )
            compiler.chmod(0o700)
        env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "ANDROID_STUDIO_APP": str(studio),
            "JAVA_HOME": str(java_root),
            "JAVA_CALLS": str(calls),
            "TMPDIR": str(tmp_path),
        }
        result = subprocess.run(
            ["bash", str(script), *args],
            env=env,
            capture_output=True,
            text=True,
            timeout=10,
        )
        return result, calls.exists()

    return run


def test_compiler_failure_keeps_diagnostic_and_never_runs_java(build):
    result, java_called = build(7)
    assert result.returncode == 1
    assert "fixture compiler diagnostic" in result.stderr
    assert not java_called


def test_successful_compilation_enters_java_phase(build):
    result, java_called = build(0)
    assert result.returncode == 0
    assert "fixture compiler diagnostic" in result.stdout
    assert java_called


@pytest.mark.parametrize("args,exit_code", [((), 1), (("--if-available",), 0)])
def test_missing_compiler_is_required_or_explicitly_unverified(build, args, exit_code):
    result, java_called = build(None, *args)
    assert result.returncode == exit_code
    assert not java_called
    if args:
        assert "SKIPPED: compiler_unavailable" in result.stdout
        assert "不是通过" in result.stdout
    else:
        assert "找不到 kotlinc" in result.stderr


def test_emulator_recipe_requires_empty_target_and_checks_native_outcomes():
    import importlib.util

    entry = ROOT / "apps/rtime-mobile/tools/emulator-suite.py"
    spec = importlib.util.spec_from_file_location("mobile_ui_suite", entry)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    with pytest.raises(ValueError, match="absolute staging"):
        module.suite("relative")
    cases = module.suite("/tmp/fixture")["cases"]
    assert cases[0]["arg"] == ["shell", "pm", "list", "packages", "site.rtime.mobile"]
    assert cases[0]["expect"] == {"stdout_equals": ""}
    native = [case for case in cases if case["id"].startswith("ui-")]
    assert len(native) == 2
    assert all(
        "INSTRUMENTATION_CODE: -1" in case["expect"]["stdout_contains"]
        for case in native
    )
    assert all("error=" in case["expect"]["stdout_excludes"] for case in native)
    assert cases[-1]["id"] == "clean-test-target"
