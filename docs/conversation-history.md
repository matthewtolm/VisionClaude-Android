# Conversation persistence

Use Claude Code native session transcripts, not a duplicate Android transcript database. The experimental Linux launcher channel/session_launcher.py supports explicit new and resume modes, a private session ID pointer, and a single-process lock. It records the pointer after a successful normal exit; an interrupted first launch may require manual recovery using the printed ID. Use the same dedicated workspace each time. The launcher does not yet enable custom channels or Remote Control; verify the official CLI requirements before use.

Native transcripts can include prompts, tool results and camera images. Not saving raw audio or separate JPEG files does not prevent Claude Code from retaining derived content. Native retention settings apply. Regular Claude.ai chat history synchronization is not implemented.

Planned: named sessions, Android history controls, voice commands for new/resume, official Remote Control compatibility, retention controls and live restart validation. No automatic deletion of native transcripts.
