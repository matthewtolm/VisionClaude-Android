# Personal Linux server deployment (experimental)

Use a dedicated unprivileged server account and install official Claude Code and Bun. Authenticate directly with the official CLI using claude auth login and verify using claude auth status. Do not copy Claude credentials into Docker or Android.

Install channel dependencies with bun install --frozen-lockfile in channel/ (channel/bun.lock pins the MCP SDK). Copy channel/mcp.example.json to a private config and replace the absolute path. Export VISIONCLAUDE_CHANNEL_TOKEN (random 32+ characters) into the Claude Code process environment and set the same value in the private Compose .env file. MEDIA_TOKEN must be a different random secret. Never commit these secrets.

Run docker compose -f compose.yaml -f compose.claude.yaml up -d --build on Linux with a recent Compose version supporting !reset. This optional override uses host networking and binds the media gateway to loopback. The channel also binds loopback. Configure a separate HTTPS reverse proxy before connecting Android; do not expose the internal channel port.

Use the installed Claude Code version's official MCP configuration and channel enablement procedure with the example config. Channel eligibility and exact launch flags must be verified against current Anthropic documentation before running. Do not disable permission checks. Use a dedicated workspace without sensitive files or credentials.

Check /claude/status with the media token, then submit a harmless text question in Ask Claude. MCP initialization is not proof of account authentication or channel notification acceptance. The gateway tests mock the channel and do not exercise Claude itself.

This is single-user only. Host networking weakens network isolation; do not use this override for shared tenant hosting. No server has been provisioned or tested.
