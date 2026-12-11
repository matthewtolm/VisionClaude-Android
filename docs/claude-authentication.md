# Claude Code authentication

The Android app must not implement Claude.ai OAuth, collect passwords, session tokens or subscription credentials, or proxy Anthropic sign-in. See https://code.claude.com/docs/en/legal-and-compliance.

For a personal server, the owner installs the unmodified Claude Code CLI and signs in directly using `claude auth login` in their own server terminal, completing Anthropic's official flow. Use `claude auth status` to inspect authentication locally. The Android application authenticates only to its own remote gateway using the existing server profile token. Gateway readiness is not proof of Claude account authentication.

For hosted multi-user deployment, review Anthropic's commercial terms before launch. Each user must have an isolated runtime, filesystem, channel and credentials; no shared subscription, credential extraction or intermediary billing. Preserve all built-in CLI authentication methods. API-key authentication is an alternative, billed to the key owner. Do not enable subscription routing on behalf of users without confirming the permitted deployment model with Anthropic.

Planned Android UI: Claude Code setup, official sign-in instructions, server connection status and separate channel readiness status. Do not label a user signed in until verified through a supported mechanism. No credential fields or embedded OAuth client. No remote arbitrary command endpoint.

Status: design only; official CLI installation, authentication and end-to-end channel operation have not been tested.
