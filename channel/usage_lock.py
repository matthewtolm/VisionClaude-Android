"""Private local usage suspension. Missing marker means no manual suspension.

The marker may be empty (operator suspension) or hold JSON
{"reason": "operator"|"provider_exhausted", "reset_at": ISO-8601 UTC (exhaustion only)}.
A recorded reset time is informational: admission never resumes automatically.
"""
import argparse
import json
import os
import re
import stat
from datetime import datetime
from pathlib import Path

ISO_UTC = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,6})?)?Z")


def state_root():
    root = Path.home() / ".visionclaude"
    root.mkdir(mode=0o700, exist_ok=True)
    info = root.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError("Usage state directory must be private")
    return root


def marker():
    return state_root() / "usage.suspended"


def suspended():
    try:
        marker().lstat()
        return True
    except FileNotFoundError:
        return False


def valid_reset_at(value):
    if not ISO_UTC.fullmatch(value):
        return False
    try:
        datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return False
    return True


def suspend(reason="operator", reset_at=None):
    """Create the marker; an existing suspension (and its reason) is preserved."""
    if reason not in ("operator", "provider_exhausted"):
        raise ValueError("Invalid suspension reason")
    if reset_at is not None and (reason != "provider_exhausted" or not valid_reset_at(reset_at)):
        raise ValueError("Reset time requires provider_exhausted and ISO-8601 UTC, e.g. 2026-12-13T05:00:00Z")
    path = marker()
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    except FileExistsError:
        return
    try:
        if reason != "operator" or reset_at is not None:
            data = {"reason": reason}
            if reset_at is not None:
                data["reset_at"] = reset_at
            os.write(fd, json.dumps(data).encode())
        os.fsync(fd)
    finally:
        os.close(fd)


def reset_budget():
    """Delete the local admission ledger. Raises the local allowance; operator decision only."""
    (state_root() / "request-ledger.json").unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("status", "suspend", "resume", "reset-budget"))
    parser.add_argument("--confirm", action="store_true")
    parser.add_argument("--reason", choices=("operator", "provider_exhausted"), default="operator")
    parser.add_argument("--reset-at", help="Provider-reported reset time (UTC), exhaustion only")
    args = parser.parse_args()
    try:
        if args.action == "suspend":
            suspend(args.reason, args.reset_at)
        elif args.action == "resume":
            if not args.confirm:
                parser.error("Confirm provider allowance and billing settings before resuming")
            marker().unlink(missing_ok=True)
        elif args.action == "reset-budget":
            if not args.confirm:
                parser.error("Resetting the local request ledger raises the local allowance; pass --confirm")
            reset_budget()
    except ValueError as exc:
        parser.error(str(exc))
    print("suspended" if suspended() else "not_suspended")


if __name__ == "__main__":
    main()
