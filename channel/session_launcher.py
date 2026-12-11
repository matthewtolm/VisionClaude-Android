"""Launch official Claude Code in a dedicated workspace; Linux only."""
import argparse
import fcntl
import os
import hashlib
import re
from pathlib import Path
import subprocess
import uuid

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("new", "resume"))
    parser.add_argument("--name", default="default", help="Named conversation (letters, digits, hyphens, underscores)")
    parser.add_argument("--workspace", required=True, type=Path)
    parser.add_argument("--config", required=True, type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    workspace = args.workspace.resolve(strict=True)
    config = args.config.resolve(strict=True)
    if not workspace.is_dir() or not config.is_file():
        parser.error("Workspace directory and MCP config file required")
    if len(os.environ.get("VISIONCLAUDE_CHANNEL_TOKEN", "")) < 32:
        parser.error("Set channel token in environment")
    state = Path.home() / ".visionclaude"
    state.mkdir(mode=0o700, exist_ok=True)
    if state.is_symlink() or state.stat().st_mode & 0o077:
        parser.error("Session state directory must be private")
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", args.name):
        parser.error("Invalid conversation name")
    workspace_key = hashlib.sha256(os.fsencode(workspace)).hexdigest()
    sessions = state / workspace_key
    sessions.mkdir(mode=0o700, exist_ok=True)
    if sessions.is_symlink() or sessions.stat().st_mode & 0o077:
        parser.error("Session directory must be private")
    pointer = sessions / (args.name + ".id")
    with (state / "session.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            parser.error("Another VisionClaude session is running")
        if args.mode == "new":
            if pointer.exists():
                parser.error("Conversation name already exists; resume it or choose a new name")
            identifier = str(uuid.uuid4())
            flag = "--session-id"
        else:
            if not pointer.is_file():
                parser.error("No saved conversation with that name in this workspace")
            identifier = str(uuid.UUID(pointer.read_text().strip()))
            flag = "--resume"
        # Preserve previous pointer if launch fails. Print ID for manual recovery.
        print("VisionClaude session:", identifier, flush=True)
        result = subprocess.run(["claude", flag, identifier, "--mcp-config", str(config)],
                                cwd=workspace, check=False)
        if args.mode == "new" and result.returncode == 0:
            temporary = sessions / (args.name + ".tmp")
            temporary.write_text(identifier + "\n")
            temporary.replace(pointer)
        return result.returncode

if __name__ == "__main__":
    raise SystemExit(main())
