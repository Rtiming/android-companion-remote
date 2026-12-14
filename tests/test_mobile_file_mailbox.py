# SPDX-License-Identifier: AGPL-3.0-only
"""Real relay storage/client with synthetic bytes, identity boundaries and recovery."""

import base64
import hashlib
import importlib.util
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "deploy/bin"))
from rtime_mobile_files import FileInbox, FileRefused, CHUNK, LIMIT  # noqa: E402

sys.path.pop(0)


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def opening(data=b"synthetic", identity="a" * 32, **changes):
    return dict(
        id=identity,
        name="合成样本.zip",
        bytes=len(data),
        sha256=hashlib.sha256(data).hexdigest(),
        **changes,
    )


def chunk(data, offset=0, identity="a" * 32):
    return dict(
        id=identity,
        offset=offset,
        data=base64.b64encode(data).decode(),
        sha256=hashlib.sha256(data).hexdigest(),
    )


def put(store, data, role="device", identity="a" * 32):
    row = store.dispatch(role, "phone", "open", opening(data, identity))
    for offset in range(row["offset"], len(data), CHUNK):
        store.dispatch(
            role,
            "phone",
            "chunk",
            chunk(data[offset : offset + CHUNK], offset, identity),
        )
    return store.dispatch(role, "phone", "complete", dict(id=identity))


def test_bidirectional_bytes_restarts_and_exact_retries(tmp_path):
    data = bytes(range(251)) * 3000
    store = FileInbox(tmp_path)
    row = store.dispatch("device", "phone", "open", opening(data))
    assert row["offset"] == 0
    part = chunk(data[:CHUNK])
    assert store.dispatch("device", "phone", "chunk", part)["offset"] == CHUNK
    # Lost response and process restart: original metadata/offset survives.
    store = FileInbox(tmp_path)
    assert store.dispatch("device", "phone", "chunk", part)["offset"] == CHUNK
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "chunk", chunk(b"changed"))
    # Crash after fsync but before checkpoint: extra tail must be truncated.
    with (tmp_path / ("a" * 32 + ".part")).open("ab") as stream:
        stream.write(b"uncommitted tail")
    assert put(store, data)["state"] == "ready"
    assert put(store, data)["sha256"] == hashlib.sha256(data).hexdigest()
    received = bytearray()
    while len(received) < len(data):
        answer = store.dispatch(
            "operator", "phone", "read", dict(id="a" * 32, offset=len(received))
        )
        received.extend(base64.b64decode(answer["data"]))
    assert received == data
    assert put(store, b"", "operator", "b" * 32)["state"] == "ready"
    assert store.dispatch("device", "phone", "read", dict(id="b" * 32, offset=0))["eof"]


@pytest.mark.parametrize(
    "changes",
    [
        dict(name="../x"),
        dict(name="x\\y"),
        dict(name="x\n"),
        dict(name=".."),
        dict(bytes=LIMIT + 1),
        dict(bytes=True),
        dict(sha256="x" * 64),
        dict(id="../x"),
        dict(extra="x"),
    ],
)
def test_malformed_metadata_never_creates_payload(tmp_path, changes):
    store = FileInbox(tmp_path)
    row = opening()
    row.update(changes)
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "open", row)
    assert not list(tmp_path.glob("*.part"))


def test_binding_direction_incomplete_and_final_hash(tmp_path):
    store = FileInbox(tmp_path)
    store.dispatch("device", "phone", "open", opening())
    for role, device, action, body in [
        ("device", "other", "status", dict(id="a" * 32)),
        ("operator", "phone", "open", opening()),
        ("operator", "phone", "read", dict(id="a" * 32, offset=0)),
        ("device", "phone", "complete", dict(id="a" * 32)),
        ("device", "other", "delete", dict(id="a" * 32)),
        ("device", "phone", "chunk", chunk(b"future", 1)),
        ("device", "phone", "chunk", dict(chunk(b"x"), data="**")),
    ]:
        with pytest.raises(FileRefused):
            store.dispatch(role, device, action, body)
    assert store.dispatch("operator", "other", "list", {}) == {"files": []}
    store.dispatch("device", "phone", "chunk", chunk(b"corrupted"))
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "complete", dict(id="a" * 32))
    assert (
        store.dispatch("device", "phone", "status", dict(id="a" * 32))["state"]
        == "partial"
    )


def test_no_symlink_payload_and_bounded_retention(tmp_path):
    now = [100.0]
    store = FileInbox(tmp_path, clock=lambda: now[0])
    external = tmp_path.parent / "untouched"
    external.write_bytes(b"private")
    (tmp_path / ("a" * 32 + ".part")).symlink_to(external)
    with pytest.raises(OSError):
        store.dispatch("device", "phone", "open", opening())
    assert external.read_bytes() == b"private"
    (tmp_path / ("a" * 32 + ".part")).unlink()
    for n in range(8):
        store.dispatch("device", "phone", "open", opening(identity=f"{n:032x}"))
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "open", opening(identity="f" * 32))
    now[0] += 7 * 86400 + 1
    assert store.dispatch("operator", "phone", "list", {}) == {"files": []}
    assert not list(tmp_path.glob("*.part"))


def test_real_cli_offline_fetch_and_upload_resume(tmp_path):
    client_code = load(
        "mailbox_client", ROOT / "apps/rtime-mobile/tools/file_mailbox.py"
    )
    api = load("mailbox_api", ROOT / "apps/rtime-mobile/tools/control.py")
    store = FileInbox(tmp_path / "server")

    class Client:
        device = "phone"
        endpoint = "https://fixture.invalid"
        lost = False

        def request(self, action, body):
            assert body.pop("device") == self.device
            answer = store.dispatch("operator", self.device, action.split("/")[1], body)
            if self.lost and action == "files/chunk":
                self.lost = False
                raise ValueError("synthetic lost acknowledgement")
            return answer

    client = Client()
    data = bytes(range(241)) * 3500
    put(store, data)
    out = tmp_path / "download.zip"
    fetch = SimpleNamespace(action="fetch", id="a" * 32, out=out, resume=False)
    assert client_code.run(client, fetch, api)["complete"]
    assert out.read_bytes() == data
    with pytest.raises(ValueError, match="already exists"):
        client_code.run(client, fetch, api)
    fetch.resume = True
    assert client_code.run(client, fetch, api)["complete"]
    source = tmp_path / "send.bin"
    source.write_bytes(data)
    args = SimpleNamespace(
        action="send",
        source=source,
        name=None,
        approve=True,
        resume=None,
        plans=tmp_path / "plans",
    )
    client.lost = True
    with pytest.raises(ValueError, match="transfer ID"):
        client_code.run(client, args, api)
    records = list((args.plans / "mailbox").glob("*.json"))
    assert len(records) == 1
    args.resume = records[0].stem
    assert client_code.run(client, args, api)["state"] == "ready"
    source.write_bytes(b"changed")
    with pytest.raises(ValueError, match="identity changed"):
        client_code.run(client, args, api)


def test_delete_frees_slots_and_tombstone_stops_late_original_open(tmp_path):
    store = FileInbox(tmp_path)
    original = opening()
    for n in range(8):
        store.dispatch("device", "phone", "open", dict(original, id=f"{n:032x}"))
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "open", dict(original, id="f" * 32))
    assert store.dispatch("device", "phone", "delete", dict(id="0" * 32))["deleted"]
    assert store.dispatch("device", "phone", "delete", dict(id="0" * 32))["deleted"]
    with pytest.raises(FileRefused):
        store.dispatch("device", "phone", "open", dict(original, id="0" * 32))
    assert (
        store.dispatch("device", "phone", "open", dict(original, id="f" * 32))["state"]
        == "partial"
    )
    assert not (tmp_path / ("0" * 32 + ".part")).exists()
    assert (
        store.dispatch("device", "phone", "status", dict(id="0" * 32))["state"]
        == "deleted"
    )
    assert len(store.dispatch("operator", "phone", "list", {})["files"]) == 8
    with pytest.raises(FileRefused):
        store.dispatch("device", "other", "delete", dict(id="f" * 32))
