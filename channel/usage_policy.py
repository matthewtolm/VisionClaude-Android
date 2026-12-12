"""Local launch safeguards; not a provider billing guarantee."""
import os

# Known alternate billing/authentication routes. Reject rather than silently
# remove credentials and unexpectedly change the operator's authentication.
BLOCKED = (
    "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL",
    "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX",
    "CLAUDE_CODE_USE_FOUNDRY", "CLAUDE_CODE_OAUTH_TOKEN",
)

def subscription_environment(environment=None):
    env = dict(os.environ if environment is None else environment)
    if any(env.get(key) for key in BLOCKED):
        raise ValueError("Alternate Claude authentication or provider configuration detected")
    if env.get("VISIONCLAUDE_SUBSCRIPTION_CONFIRMED") != "1":
        raise ValueError("Operator must confirm subscription login and disabled extra usage/auto-reload")
    return env
