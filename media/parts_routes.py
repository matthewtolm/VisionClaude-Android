"""Visual Part Finder gateway routes: stored part-search result sets kept by the channel.

Local data only; no Claude request. The gateway never fetches listing URLs. Channel responses are
re-checked (bounded, structural URL checks) before they reach Android, mirroring the garage routes.
"""
import ipaddress
import uuid
from urllib.parse import urlsplit

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse

PARTS_MAX_BYTES = 1048576
MAX_SETS = 200
MAX_RESULTS = 30
MAX_URL_LENGTH = 2048
GROUPS = ("exact_match", "documented_cross_reference", "visual_candidate")
BLOCKED_SUFFIXES = (".localhost", ".local", ".internal", ".localdomain", ".home.arpa", ".lan",
                    ".intranet", ".corp", ".private")


def _auth(request: Request):
    # Imported lazily: app.py includes this router, so a top-level import would be circular.
    import app
    app.auth(request)


def _channel(path, method="GET"):
    import app
    return app.channel_request(path, method, max_bytes=PARTS_MAX_BYTES)


def _response(result):
    return JSONResponse(result, headers={"Cache-Control": "no-store"})


def _is_uuid(value):
    try:
        return isinstance(value, str) and str(uuid.UUID(value)) == value
    except ValueError:
        return False


def is_public_https_url(value):
    """Structural check only, matching the channel: https, public DNS hostname, no credentials or port."""
    if not isinstance(value, str) or not 0 < len(value) <= MAX_URL_LENGTH or not value.isprintable() \
            or any(c.isspace() or c == "\\" for c in value):
        return False
    try:
        parts = urlsplit(value)
        port = parts.port
    except ValueError:
        return False
    host = (parts.hostname or "").rstrip(".")
    # Any bracketed host is an IP literal (IPv6 or IPvFuture such as "[v1.example.com]"); the
    # channel refuses them too.
    if "[" in parts.netloc or "]" in parts.netloc:
        return False
    if parts.scheme != "https" or "@" in parts.netloc or port is not None or "." not in host:
        return False
    try:
        ipaddress.ip_address(host.strip("[]"))
        return False
    except ValueError:
        pass
    if host == "localhost" or host.endswith(BLOCKED_SUFFIXES) or host.split(".")[-1].isdigit():
        return False
    return True


def _valid_result(result):
    return (isinstance(result, dict) and result.get("group") in GROUPS
            and is_public_https_url(result.get("url"))
            and result.get("source") == "claude_web_research" and result.get("verified_by_app") is False
            and isinstance(result.get("title"), str) and isinstance(result.get("merchant"), str)
            and isinstance(result.get("checked_at"), str))


router = APIRouter()


@router.get("/parts", dependencies=[Depends(_auth)])
def parts_list():
    result = _channel("/parts")
    sets = result.get("sets")
    if (not isinstance(sets, list) or len(sets) > MAX_SETS
            or any(not isinstance(s, dict) or not _is_uuid(s.get("id")) or not _is_uuid(s.get("message_id"))
                   for s in sets)):
        raise HTTPException(502, "Invalid parts response")
    return _response({"sets": sets})


@router.get("/parts/{identifier}", dependencies=[Depends(_auth)])
def parts_get(identifier: uuid.UUID):
    result = _channel("/parts/" + str(identifier))
    item = result.get("set")
    results = item.get("results") if isinstance(item, dict) else None
    if (not isinstance(item, dict) or item.get("id") != str(identifier) or not _is_uuid(item.get("message_id"))
            or not isinstance(results, list) or len(results) > MAX_RESULTS
            or not all(_valid_result(r) for r in results)):
        raise HTTPException(502, "Invalid parts response")
    return _response({"set": item})


@router.delete("/parts/{identifier}", dependencies=[Depends(_auth)])
def parts_delete(identifier: uuid.UUID, confirm: bool = False):
    if not confirm:
        raise HTTPException(422, "Explicit confirmation required")
    result = _channel("/parts/" + str(identifier) + "?confirm=true", "DELETE")
    if result.get("deleted") is not True:
        raise HTTPException(502, "Invalid parts response")
    return _response({"deleted": True})
