# SPDX-License-Identifier: AGPL-3.0-only
"""Bounded, content-free phone diagnostics. No command authority or UI history."""

import json
import os
import sqlite3
import stat
import time
from collections import Counter

RETENTION = 72 * 3600
INTERVAL = 60
FRESH = 150
BOOLS = frozenset(
    {
        "enabled",
        "interactive",
        "locked",
        "accessibility_enabled",
        "accessibility_connected",
        "notifications",
        "admin_enabled",
        "admin_ready",
        "battery_exempt",
        "charging",
        "validated",
        "metered",
    }
)
INTS = {
    "battery": (-1, 100),
    "boot": (-1, 1000000),
    "uptime_seconds": (0, 2**53),
    "version_code": (1, 2**31 - 1),
    "sessions": (0, 2**31 - 1),
    "network_failures": (0, 2**31 - 1),
}
ENUMS = {
    "network": {"none", "wifi", "cellular", "vpn", "ethernet", "other"},
    "last_error": {
        "none",
        "network",
        "protocol",
        "session",
        "internal",
        "authorization",
    },
}


def validate_health(value):
    if not isinstance(value, dict) or set(value) != BOOLS | INTS.keys() | ENUMS.keys():
        return False
    return (
        all(type(value[k]) is bool for k in BOOLS)
        and all(
            type(value[k]) is int and lo <= value[k] <= hi
            for k, (lo, hi) in INTS.items()
        )
        and all(
            isinstance(value[k], str) and value[k] in values
            for k, values in ENUMS.items()
        )
    )


def availability(session, presence, now):
    """A live lease alone is not proof the phone is reachable."""
    health = presence["health"] if presence else None
    if health is not None and now - presence["at"] <= FRESH:
        if not health["enabled"]:
            return "disabled"
        if not health["notifications"] or not health["accessibility_enabled"]:
            return "permission_missing"
        if health["locked"] or not health["interactive"]:
            return "standby_locked"
        if not health["accessibility_connected"]:
            return "accessibility_waiting"
    if session and session["until"] > now and now - session["last_seen"] <= 45:
        return "ready" if health is not None else "ready_legacy"
    if presence and now - presence["at"] <= FRESH:
        return "reconnecting"
    return "stale" if session or presence else "unseen"


class HealthStore:
    """One sample/minute/device, 72-hour bounded SQLite; private on this host only."""

    def __init__(self, path, wall=time.time):
        self.wall = wall
        fd = os.open(path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        try:
            info = os.fstat(fd)
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) != 0o600
            ):
                raise ValueError("Health database must be an owned regular 0600 file")
        finally:
            os.close(fd)
        self.db = sqlite3.connect(path, check_same_thread=False)
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS samples (at INTEGER, device TEXT, epoch TEXT, state TEXT, payload TEXT)"
        )
        self.db.execute(
            "CREATE INDEX IF NOT EXISTS samples_device_time ON samples(device, at)"
        )
        self.db.commit()
        self.next_at = 0

    def sample(self, epoch, devices, monotonic):
        if monotonic < self.next_at:
            return
        self.next_at = monotonic + INTERVAL
        now = int(self.wall())
        with self.db:
            self.db.executemany(
                "INSERT INTO samples VALUES (?, ?, ?, ?, ?)",
                [
                    (
                        now,
                        d["device"],
                        epoch,
                        d["availability"],
                        json.dumps(
                            {
                                k: d[k]
                                for k in (
                                    "health",
                                    "health_age_seconds",
                                    "last_seen_seconds",
                                )
                            },
                            separators=(",", ":"),
                        ),
                    )
                    for d in devices
                ],
            )
            self.db.execute(
                "DELETE FROM samples WHERE at < ? OR at > ?",
                (now - RETENTION, now + INTERVAL),
            )
            # Also bound rows if the wall clock jumps or the service restarts repeatedly.
            self.db.execute(
                "DELETE FROM samples WHERE rowid NOT IN (SELECT rowid FROM samples ORDER BY rowid DESC LIMIT 34568)"
            )

    def report(self, device, hours):
        now = int(self.wall())
        start = now - hours * 3600
        rows = self.db.execute(
            "SELECT at, epoch, state, payload FROM samples WHERE device = ? AND at >= ? AND at <= ? ORDER BY at, rowid",
            (device, start, now),
        ).fetchall()
        counts = Counter()
        covered = 0
        gaps = []
        for index, row in enumerate(rows):
            end = rows[index + 1][0] if index + 1 < len(rows) else now
            duration = min(INTERVAL, max(0, end - row[0]))
            covered += duration
            counts[row[2]] += duration
            gaps.append(max(0, end - row[0] - INTERVAL))
        if rows:
            gaps.append(max(0, rows[0][0] - start))
        latest = json.loads(rows[-1][3]) if rows else None
        return dict(
            device=device,
            requested_hours=hours,
            retention_hours=72,
            samples=len(rows),
            first_at=rows[0][0] if rows else None,
            last_at=rows[-1][0] if rows else None,
            observed_seconds=covered,
            unobserved_seconds=hours * 3600 - covered,
            state_seconds=dict(counts),
            largest_unobserved_seconds=max(gaps, default=hours * 3600),
            relay_epochs=len({r[1] for r in rows}),
            latest=latest,
            scope="metadata_only_not_command_or_battery_acceptance",
        )

    def close(self):
        self.db.close()
