"""Private local usage suspension. Missing marker means no manual suspension."""
import argparse
import os
import stat
from pathlib import Path

def marker():
    root = Path.home() / ".visionclaude"
    root.mkdir(mode=0o700, exist_ok=True)
    info = root.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise ValueError("Usage state directory must be private")
    return root / "usage.suspended"

def suspended():
    try:
        marker().lstat()
        return True
    except FileNotFoundError:
        return False

def suspend():
    path = marker()
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    except FileExistsError:
        return
    os.close(fd)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("status", "suspend", "resume"))
    parser.add_argument("--confirm", action="store_true")
    args = parser.parse_args()
    if args.action == "suspend":
        suspend()
    elif args.action == "resume":
        if not args.confirm:
            parser.error("Confirm provider allowance and billing settings before resuming")
        marker().unlink(missing_ok=True)
    print("suspended" if suspended() else "not_suspended")

if __name__ == "__main__":
    main()
