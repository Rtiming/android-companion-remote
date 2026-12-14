#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Build the project-owned UI acceptance recipe for mobiledev remote-test."""

import argparse
import json
from pathlib import PurePosixPath


def suite(directory):
    root = PurePosixPath(directory)
    if not root.is_absolute() or ".." in root.parts:
        raise ValueError("Use an absolute staging directory on the emulator host")
    cases = [
        dict(
            id="empty-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        ),
        dict(
            id="install-remote",
            arg=["install", str(root / "rtime-mobile-admin-bridge.apk")],
            expect={"stdout_contains": ["Success"]},
        ),
        dict(
            id="install-probe",
            arg=["install", str(root / "probe-site.rtime.mobile.control.apk")],
            expect={"stdout_contains": ["Success"]},
        ),
    ]
    for label, scale in (("normal", "1.0"), ("large-text", "1.3")):
        cases.append(
            dict(
                id="ui-" + label,
                arg=[
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "scale",
                    scale,
                    "site.rtime.mobile.probe/.CommandUiProbe",
                ],
                expect={
                    "stdout_contains": [
                        "COMMAND_UI_VERIFIED",
                        "INSTRUMENTATION_CODE: -1",
                    ],
                    "stdout_excludes": ["error=", "INSTRUMENTATION_FAILED"],
                },
            )
        )
        image = "rtime-command-ui-" + label + ".png"
        guest_image = "/data/local/tmp/" + image
        cases.append(
            dict(
                id="export-" + label,
                arg=[
                    "shell",
                    "test ! -e "
                    + guest_image
                    + " && run-as site.rtime.mobile.control cat files/command-ui.png > "
                    + guest_image
                    + " && echo CAPTURED",
                ],
                expect={"stdout_contains": ["CAPTURED"]},
            )
        )
        cases.append(
            dict(
                id="pull-" + label,
                arg=["pull", guest_image, str(root / image)],
                expect={"stderr_contains": ["file pulled"]},
            )
        )
        cases.append(
            dict(
                id="remove-image-" + label,
                arg=["shell", "rm " + guest_image + " && echo REMOVED"],
                expect={"stdout_contains": ["REMOVED"]},
            )
        )
    # Teardown only removes packages proven absent in the first assertion.
    cases += [
        dict(
            id="remove-probe",
            arg=["uninstall", "site.rtime.mobile.probe"],
            expect={"stdout_contains": ["Success"]},
        ),
        dict(
            id="remove-remote",
            arg=["uninstall", "site.rtime.mobile.control"],
            expect={"stdout_contains": ["Success"]},
        ),
        dict(
            id="clean-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        ),
    ]
    return dict(schema_version=1, cases=cases)


def automatic_suite(directory):
    root = PurePosixPath(directory)
    if not root.is_absolute() or ".." in root.parts:
        raise ValueError("Use an absolute staging directory on the emulator host")
    cases = [
        dict(
            id="empty-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    ]
    for label, apk in (
        ("recording", "rtime-mobile-internal.apk"),
        ("probe", "probe-site.rtime.mobile.apk"),
    ):
        cases.append(
            dict(
                id="install-" + label,
                arg=["install", str(root / apk)],
                expect={"stdout_contains": ["Success"]},
            )
        )
    for label, mode, expected in (
        ("automatic-return", "exercise", "AUTO_RETURN_VERIFIED"),
        ("process-readback", "readback", "AUTO_RETURN_READBACK_VERIFIED"),
    ):
        cases.append(
            dict(
                id=label,
                arg=[
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "mode",
                    mode,
                    "site.rtime.mobile.probe/.AutoReturnProbe",
                ],
                expect={
                    "stdout_contains": [expected, "INSTRUMENTATION_CODE: -1"],
                    "stdout_excludes": ["error=", "INSTRUMENTATION_FAILED"],
                },
            )
        )
        if mode == "exercise":
            cases.append(
                dict(
                    id="stop-test-process",
                    arg=["shell", "am", "force-stop", "site.rtime.mobile"],
                    expect={"stdout_equals": ""},
                )
            )
    image = "/data/local/tmp/rtime-auto-return.png"
    cases += [
        dict(
            id="show-recording",
            arg=["shell", "am", "start", "-W", "-n", "site.rtime.mobile/.MainActivity"],
            expect={"stdout_contains": ["Status: ok"]},
        ),
        dict(
            id="capture-ui",
            arg=["shell", "screencap", "-p", image],
            expect={"stdout_equals": ""},
        ),
        dict(
            id="pull-ui",
            arg=["pull", image, str(root / "rtime-auto-return.png")],
            expect={"stderr_contains": ["file pulled"]},
        ),
        dict(
            id="remove-image", arg=["shell", "rm", image], expect={"stdout_equals": ""}
        ),
    ]
    for label, package in (
        ("probe", "site.rtime.mobile.probe"),
        ("recording", "site.rtime.mobile"),
    ):
        cases.append(
            dict(
                id="remove-" + label,
                arg=["uninstall", package],
                expect={"stdout_contains": ["Success"]},
            )
        )
    cases.append(
        dict(
            id="clean-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    )
    return dict(schema_version=1, cases=cases)


def expansion_suite(directory, port):
    root = PurePosixPath(directory)
    if not root.is_absolute() or ".." in root.parts or not 1024 < port < 65536:
        raise ValueError("Use an absolute staging directory and isolated fixture port")
    cases = [
        dict(
            id="empty-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    ]
    for name in (
        "rtime-mobile-admin-bridge.apk",
        "probe-site.rtime.mobile.control.apk",
    ):
        cases.append(
            dict(
                id="install-" + name.replace(".", "-"),
                arg=["install", str(root / name)],
                expect={"stdout_contains": ["Success"]},
            )
        )
    for mode in ("exercise", "resume", "service", "controls"):
        cases.append(
            dict(
                id="expansion-" + mode,
                arg=[
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "mode",
                    mode,
                    "-e",
                    "port",
                    str(port),
                    "site.rtime.mobile.probe/.ControlExpansionProbe",
                ],
                expect={
                    "stdout_contains": [
                        "CONTROL_EXPANSION_" + mode.upper() + "_VERIFIED",
                        "INSTRUMENTATION_CODE: -1",
                    ],
                    "stdout_excludes": ["error=", "INSTRUMENTATION_FAILED"],
                },
            )
        )
        if mode in {"resume", "controls"}:
            name = (
                "expansion-files.png" if mode == "resume" else "expansion-controls.png"
            )
            guest = "/data/local/tmp/" + name
            cases.extend(
                [
                    dict(
                        id="export-" + mode,
                        arg=[
                            "shell",
                            "test ! -e "
                            + guest
                            + " && run-as site.rtime.mobile.control cat files/"
                            + name
                            + " > "
                            + guest
                            + " && echo CAPTURED",
                        ],
                        expect={"stdout_contains": ["CAPTURED"]},
                    ),
                    dict(
                        id="pull-" + mode,
                        arg=["pull", guest, str(root / name)],
                        expect={"stderr_contains": ["file pulled"]},
                    ),
                    dict(
                        id="clean-image-" + mode,
                        arg=["shell", "rm", guest],
                        expect={"stdout_equals": ""},
                    ),
                ]
            )
        if mode == "exercise":
            cases.append(
                dict(
                    id="restart-application-process",
                    arg=["shell", "am", "force-stop", "site.rtime.mobile.control"],
                    expect={"stdout_equals": ""},
                )
            )
    for package in ("site.rtime.mobile.probe", "site.rtime.mobile.control"):
        cases.append(
            dict(
                id="remove-" + package.replace(".", "-"),
                arg=["uninstall", package],
                expect={"stdout_contains": ["Success"]},
            )
        )
    cases.append(
        dict(
            id="clean-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    )
    return dict(schema_version=1, cases=cases)


def layout_suite(directory):
    root = PurePosixPath(directory)
    if not root.is_absolute() or ".." in root.parts:
        raise ValueError("Use an absolute staging directory")
    cases = [
        dict(
            id="empty-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    ]
    for label, name in (
        ("remote", "rtime-mobile-admin-bridge.apk"),
        ("probe", "probe-site.rtime.mobile.control.apk"),
    ):
        cases.append(
            dict(
                id="install-" + label,
                arg=["install", str(root / name)],
                expect={"stdout_contains": ["Success"]},
            )
        )
    guest = "/data/local/tmp/expansion-layout.png"
    cases.extend(
        [
            dict(
                id="file-page-layout",
                arg=[
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "mode",
                    "layout",
                    "site.rtime.mobile.probe/.ControlExpansionProbe",
                ],
                expect={
                    "stdout_contains": [
                        "CONTROL_EXPANSION_LAYOUT_VERIFIED",
                        "INSTRUMENTATION_CODE: -1",
                    ],
                    "stdout_excludes": ["error=", "INSTRUMENTATION_FAILED"],
                },
            ),
            dict(
                id="export-layout",
                arg=[
                    "shell",
                    "test ! -e "
                    + guest
                    + " && run-as site.rtime.mobile.control cat files/expansion-layout.png > "
                    + guest
                    + " && echo CAPTURED",
                ],
                expect={"stdout_contains": ["CAPTURED"]},
            ),
            dict(
                id="pull-layout",
                arg=["pull", guest, str(root / "expansion-layout.png")],
                expect={"stderr_contains": ["file pulled"]},
            ),
            dict(
                id="clean-layout",
                arg=["shell", "rm", guest],
                expect={"stdout_equals": ""},
            ),
        ]
    )
    for label, package in (
        ("probe", "site.rtime.mobile.probe"),
        ("remote", "site.rtime.mobile.control"),
    ):
        cases.append(
            dict(
                id="remove-" + label,
                arg=["uninstall", package],
                expect={"stdout_contains": ["Success"]},
            )
        )
    cases.append(
        dict(
            id="clean-test-target",
            arg=["shell", "pm", "list", "packages", "site.rtime.mobile"],
            expect={"stdout_equals": ""},
        )
    )
    return dict(schema_version=1, cases=cases)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host-artifacts", required=True)
    parser.add_argument(
        "--kind",
        choices=("commands", "automatic-return", "control-expansion", "control-layout"),
        default="commands",
    )
    parser.add_argument("--fixture-port", type=int)
    args = parser.parse_args()
    result = (
        expansion_suite(args.host_artifacts, args.fixture_port)
        if args.kind == "control-expansion"
        else (
            layout_suite
            if args.kind == "control-layout"
            else automatic_suite
            if args.kind == "automatic-return"
            else suite
        )(args.host_artifacts)
    )
    print(json.dumps(result, ensure_ascii=False, indent=2))
