# Conversation persistence

Use Claude Code native session transcripts, not a duplicate Android transcript database. The experimental Linux launcher channel/session_launcher.py supports explicit new and resume modes, a private session ID pointer, and a single-process lock. It records the pointer after a successful normal exit; an interrupted first launch may require manual recovery using the printed ID. Use the same dedicated workspace each time. The launcher does not yet enable custom channels or Remote Control; verify the official CLI requirements before use.

Native transcripts can include prompts, tool results and camera images. Not saving raw audio or separate JPEG files does not prevent Claude Code from retaining derived content. Native retention settings apply. Regular Claude.ai chat history synchronization is not implemented.

Planned: named sessions, Android history controls, voice commands for new/resume, official Remote Control compatibility, retention controls and live restart validation. No automatic deletion of native transcripts.

## Named conversations
The launcher accepts `--name repair` with `new` or `resume`, alongside the required workspace and config arguments. Names contain 1–64 ASCII letters, digits, underscores or hyphens. Pointers are scoped to the resolved workspace. Existing names cannot be overwritten by new launches. The legacy `~/.visionclaude/session-id` is not automatically migrated; use its UUID with official Claude Code resume in the original workspace for recovery. A new named pointer is saved only after a successful normal exit; interrupted initial launches require recovery using the printed UUID. Only one launcher process per OS account is allowed. Tests use a fake CLI, not a live Claude account. Android selection and custom channel activation remain pending.

## Discovery and recovery
Use `python channel/session_launcher.py list --workspace /path/to/workspace --config /path/to/mcp.json` to list saved names and UUIDs as JSON. Use `recover --name repair --session-id UUID` with the same workspace and config to resume a known existing session and save its pointer after successful exit. This can recover legacy or interrupted initial sessions when the UUID is known. The operator must verify the UUID belongs to the intended workspace. No automatic crash recovery, HTTP endpoint or Android selector yet. Listing includes saved pointers, not proof that the native transcript still exists. Tests use a simulated CLI.
