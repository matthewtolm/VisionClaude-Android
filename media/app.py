import os, secrets, uuid, io, warnings
from pathlib import Path
from fastapi import FastAPI, Request, HTTPException, Depends
from fastapi.responses import FileResponse
from PIL import Image, ImageEnhance, ImageOps, UnidentifiedImageError
from starlette.concurrency import run_in_threadpool

app = FastAPI(title="VisionClaude media", docs_url=None, redoc_url=None)
ROOT = Path(os.environ.get("MEDIA_DIRECTORY", "media-data"))
MAX_BYTES = 8 * 1024 * 1024
Image.MAX_IMAGE_PIXELS = 12_000_000

def auth(request: Request):
    token = os.environ.get("MEDIA_TOKEN", "")
    if len(token) < 32:
        raise HTTPException(503, "Media token not configured")
    if not secrets.compare_digest(request.headers.get("authorization", "").encode(), ("Bearer " + token).encode()):
        raise HTTPException(401, "Unauthorized")

def save_photo(data, contrast, brightness):
    try:
        with warnings.catch_warnings():
            warnings.simplefilter("error", Image.DecompressionBombWarning)
            with Image.open(io.BytesIO(data), formats=["JPEG"]) as original:
                if original.width * original.height > Image.MAX_IMAGE_PIXELS:
                    raise ValueError("Image too large")
                image = ImageOps.exif_transpose(original).convert("RGB")
                image = ImageEnhance.Contrast(image).enhance(contrast)
                image = ImageEnhance.Brightness(image).enhance(brightness)
    except (ValueError, OSError, UnidentifiedImageError, Image.DecompressionBombError, Image.DecompressionBombWarning):
        raise HTTPException(400, "Invalid or oversized JPEG")
    ROOT.mkdir(parents=True, exist_ok=True, mode=0o700)
    identifier = uuid.uuid4()
    target = ROOT / (str(identifier) + ".jpg")
    with target.open("xb") as f:
        image.save(f, format="JPEG", quality=92)
    return {"id": str(identifier), "width": image.width, "height": image.height}

@app.get("/health")
def health():
    return {"ok": True}

@app.post("/photos", status_code=201, dependencies=[Depends(auth)])
async def photo(request: Request, contrast: float = 1.0, brightness: float = 1.0):
    if not (0.25 <= contrast <= 3 and 0.25 <= brightness <= 3):
        raise HTTPException(422, "Enhancement outside allowed range")
    if request.headers.get("content-type") != "image/jpeg":
        raise HTTPException(415, "JPEG required")
    data = bytearray()
    async for chunk in request.stream():
        if len(data) + len(chunk) > MAX_BYTES:
            raise HTTPException(413, "Image too large")
        data.extend(chunk)
    return await run_in_threadpool(save_photo, bytes(data), contrast, brightness)

@app.get("/photos/{identifier}", dependencies=[Depends(auth)])
def retrieve(identifier: uuid.UUID):
    target = ROOT / (str(identifier) + ".jpg")
    if not target.is_file():
        raise HTTPException(404, "Photo not found")
    return FileResponse(target, media_type="image/jpeg", headers={"Cache-Control": "no-store"})

from transport import router as media_router
app.include_router(media_router)

@app.get("/videos/{identifier}", dependencies=[Depends(auth)])
def retrieve_video(identifier: uuid.UUID):
    target = ROOT / "videos" / (str(identifier) + ".mp4")
    if not target.is_file():
        raise HTTPException(404, "Video not found")
    return FileResponse(target, media_type="video/mp4", headers={"Cache-Control": "no-store"})


@app.get("/recordings/{identifier}", dependencies=[Depends(auth)])
def retrieve_recording(identifier: uuid.UUID):
    target = ROOT / "videos" / (str(identifier) + ".session.json")
    if not target.is_file():
        raise HTTPException(404, "Recording not found")
    return FileResponse(target, media_type="application/json", headers={"Cache-Control": "no-store"})


import json
import shutil
import subprocess
import tempfile
import threading

merge_lock = threading.Lock()
MAX_MERGED_BYTES = 16 * 1024**3

@app.post("/recordings/{identifier}/merge", dependencies=[Depends(auth)])
def merge_recording(identifier: uuid.UUID):
    directory = ROOT / "videos"
    manifest = directory / (str(identifier) + ".session.json")
    if not manifest.is_file():
        raise HTTPException(404, "Recording not found")
    if not merge_lock.acquire(blocking=False):
        raise HTTPException(409, "Another merge is running")
    try:
        session = json.loads(manifest.read_text())
        if session["status"] not in ("completed", "interrupted", "partial"):
            raise HTTPException(409, "Recording not finalized")
        ids = [str(uuid.UUID(s["id"])) for s in session["segments"]]
        if not ids or len(ids) > 1440:
            raise HTTPException(422, "Unsupported segment count")
        paths = [directory / (i + ".mp4") for i in ids]
        if not all(p.is_file() for p in paths):
            raise HTTPException(409, "Segment missing")
        total = sum(p.stat().st_size for p in paths)
        if total > MAX_MERGED_BYTES - 64 * 1024**2:
            raise HTTPException(413, "Merged file exceeds current download limit")
        if shutil.disk_usage(directory).free < total * 2 + 1024**3:
            raise HTTPException(507, "Insufficient storage")
        output_id = str(uuid.uuid4())
        with tempfile.TemporaryDirectory(dir=directory) as tmp:
            work = Path(tmp)
            listing = work / "segments.txt"
            for i, path in enumerate(paths):
                os.link(path, work / (str(i) + ".mp4"))
            listing.write_text("".join("file '" + str(i) + ".mp4'\n" for i in range(len(paths))))
            output = work / "merged.mp4"
            try:
                audio_flags = []
                for path in paths:
                    probe = subprocess.check_output(["ffprobe", "-v", "error",
                        "-select_streams", "a:0", "-show_entries", "stream=codec_name",
                        "-of", "json", str(path)], timeout=15)
                    audio_flags.append(bool(json.loads(probe)["streams"]))
                if any(audio_flags) and not all(audio_flags):
                    raise HTTPException(422, "Mixed audio and silent segments; originals retained")
                subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror",
                    "-f", "concat", "-safe", "1", "-i", str(listing),
                    "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-movflags", "+faststart",
                    str(output)], check=True, timeout=1800, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except (subprocess.SubprocessError, OSError):
                raise HTTPException(422, "Unable to merge segments")
            if not output.is_file() or not 0 < output.stat().st_size <= MAX_MERGED_BYTES:
                raise HTTPException(413, "Invalid merged output size")
            marker = directory / (output_id + ".merged.json")
            marker.write_text(json.dumps({"id": output_id, "source": str(identifier)}))
            os.replace(output, directory / (output_id + ".mp4"))
        return {"id": output_id, "segments": len(ids)}
    finally:
        merge_lock.release()


@app.get("/capabilities", dependencies=[Depends(auth)])
def capabilities():
    return {"service": "visionclaude-media", "api_version": 1,
            "recording_versions": [1, 2], "audio": True}


@app.get("/recordings", dependencies=[Depends(auth)])
def list_recordings(limit: int = 50, offset: int = 0):
    if not 1 <= limit <= 100 or not 0 <= offset <= 100000:
        raise HTTPException(422, "Invalid pagination")
    directory = ROOT / "videos"
    entries = []
    for path in directory.glob("*.session.json"):
        try:
            identifier = str(uuid.UUID(path.name.removesuffix(".session.json")))
            entries.append((path.stat().st_mtime_ns, identifier, path))
        except (ValueError, OSError):
            continue
    entries.sort(reverse=True)
    results = []
    for modified, identifier, path in entries[offset:offset+limit]:
        try:
            if path.stat().st_size > 2 * 1024 * 1024:
                continue
            session = json.loads(path.read_text())
            if session["id"] != identifier:
                continue
            segments = []
            for segment in session["segments"][:1440]:
                sid = str(uuid.UUID(segment["id"]))
                video = directory / (sid + ".mp4")
                if video.is_file():
                    segments.append({"id": sid, "bytes": video.stat().st_size})
            results.append({"id": identifier, "status": session["status"],
                            "updated_ms": modified // 1000000, "segments": segments})
        except (ValueError, OSError, KeyError, TypeError, AttributeError):
            continue
    return {"recordings": results, "next_offset": offset + limit if offset + limit < len(entries) else None}


thumbnail_lock = threading.BoundedSemaphore(2)

@app.get("/videos/{identifier}/thumbnail", dependencies=[Depends(auth)])
def video_thumbnail(identifier: uuid.UUID):
    from fastapi.responses import Response
    target = ROOT / "videos" / (str(identifier) + ".mp4")
    if not target.is_file():
        raise HTTPException(404, "Video not found")
    if not thumbnail_lock.acquire(blocking=False):
        raise HTTPException(429, "Thumbnail generator busy")
    try:
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "preview.jpg"
            try:
                subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-threads", "1",
                    "-i", str(target), "-map", "0:v:0", "-frames:v", "1",
                    "-vf", "scale=320:180:force_original_aspect_ratio=decrease",
                    "-q:v", "5", "-threads", "1", str(output)],
                    check=True, timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if not output.is_file() or not 0 < output.stat().st_size <= 262144:
                    raise ValueError("Invalid thumbnail")
                return Response(output.read_bytes(), media_type="image/jpeg",
                                headers={"Cache-Control": "no-store"})
            except (OSError, ValueError, subprocess.SubprocessError):
                raise HTTPException(422, "Thumbnail unavailable")
    finally:
        thumbnail_lock.release()


@app.get("/storage", dependencies=[Depends(auth)])
def storage_stats():
    ROOT.mkdir(parents=True, exist_ok=True)
    usage = shutil.disk_usage(ROOT)
    directory = ROOT / "videos"
    merged_bytes = 0
    merged_count = 0
    for marker in directory.glob("*.merged.json"):
        try:
            identifier = str(uuid.UUID(marker.name.removesuffix(".merged.json")))
            data = json.loads(marker.read_text())
            if data["id"] != identifier:
                continue
            video = directory / (identifier + ".mp4")
            if video.is_file():
                merged_bytes += video.stat().st_size
                merged_count += 1
        except (OSError, ValueError, KeyError, TypeError):
            continue
    return {"capacity_bytes": usage.total, "free_bytes": usage.free,
            "used_bytes": usage.used, "merged_bytes": merged_bytes,
            "merged_count": merged_count}


@app.post("/storage/cleanup-merged", dependencies=[Depends(auth)])
def cleanup_merged(confirm: bool = False):
    import time
    if not confirm:
        raise HTTPException(422, "Explicit confirmation required")
    if not merge_lock.acquire(blocking=False):
        raise HTTPException(409, "Merge in progress")
    try:
        directory = ROOT / "videos"
        cutoff = time.time() - 86400
        removed = 0
        reclaimed = 0
        skipped = 0
        for marker in directory.glob("*.merged.json"):
            try:
                identifier = str(uuid.UUID(marker.name.removesuffix(".merged.json")))
                if marker.is_symlink() or marker.stat().st_size > 4096:
                    continue
                data = json.loads(marker.read_text())
                if data["id"] != identifier:
                    continue
                uuid.UUID(data["source"])
                video = directory / (identifier + ".mp4")
                if video.is_symlink() or not video.is_file():
                    continue
                stat = video.stat()
                if max(stat.st_mtime, marker.stat().st_mtime) > cutoff:
                    skipped += 1
                    continue
                video.unlink()
                removed += 1
                reclaimed += stat.st_size
                marker.unlink(missing_ok=True)
            except (OSError, ValueError, KeyError, TypeError, AttributeError):
                skipped += 1
        return {"removed": removed, "reclaimed_bytes": reclaimed, "skipped": skipped}
    finally:
        merge_lock.release()


@app.delete("/recordings/{identifier}", dependencies=[Depends(auth)])
def delete_recording(identifier: uuid.UUID, confirm: bool = False):
    if not confirm:
        raise HTTPException(422, "Explicit confirmation required")
    if not merge_lock.acquire(blocking=False):
        raise HTTPException(409, "Storage operation in progress")
    try:
        directory = ROOT / "videos"
        manifest = directory / (str(identifier) + ".session.json")
        if not manifest.is_file():
            raise HTTPException(404, "Recording not found")
        try:
            if manifest.is_symlink() or manifest.stat().st_size > 2097152:
                raise ValueError("Invalid manifest")
            session = json.loads(manifest.read_text())
            if session["id"] != str(identifier):
                raise ValueError("Invalid identifier")
            if session["status"] not in ("completed", "interrupted", "partial"):
                raise HTTPException(409, "Recording not finalized")
            ids = {str(uuid.UUID(s["id"])) for s in session["segments"]}
            if len(ids) > 1440:
                raise ValueError("Too many segments")
            # Fail closed if another manifest references any of these segments.
            for other in directory.glob("*.session.json"):
                if other == manifest:
                    continue
                if other.is_symlink() or other.stat().st_size > 2097152:
                    raise ValueError("Invalid neighboring manifest")
                references = {str(uuid.UUID(s["id"])) for s in json.loads(other.read_text())["segments"]}
                if ids & references:
                    raise HTTPException(409, "Shared segment reference")
            paths = [directory / (sid + ".mp4") for sid in ids]
            if any(p.is_symlink() for p in paths):
                raise ValueError("Invalid segment path")
        except (ValueError, KeyError, TypeError, OSError, AttributeError):
            raise HTTPException(409, "Unable to validate recording")
        removed = 0
        try:
            for path in paths:
                if path.is_file():
                    path.unlink()
                    removed += 1
            manifest.unlink()
        except OSError:
            raise HTTPException(500, "Deletion incomplete; refresh and retry")
        return {"removed_segments": removed}
    finally:
        merge_lock.release()


def channel_base():
    """Loopback-only channel origin; the port is configurable for local contract tests."""
    raw = os.environ.get("VISIONCLAUDE_CHANNEL_PORT", "18790")
    if not (raw.isascii() and raw.isdigit()) or not 1024 <= int(raw) <= 65535:
        raise HTTPException(503, "Claude channel not configured")
    return "http://127.0.0.1:" + str(int(raw))


@app.get("/claude/status", dependencies=[Depends(auth)])
def claude_status():
    import urllib.request
    token = os.environ.get("VISIONCLAUDE_CHANNEL_TOKEN", "")
    available = False
    if len(token) >= 32:
        try:
            request = urllib.request.Request(channel_base() + "/health",
                headers={"Authorization": "Bearer " + token})
            class NoRedirect(urllib.request.HTTPRedirectHandler):
                def redirect_request(self, req, fp, code, msg, headers, newurl):
                    return None
            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
            with opener.open(request, timeout=3) as response:
                data = json.loads(response.read(8193))
                available = data.get("service") == "visionclaude-channel" and data.get("version") == 1 and data.get("mcp_initialized") is True
        except (OSError, ValueError, TypeError, AttributeError, HTTPException):
            pass
    return {"channel_available": available, "account_status": "unverified"}


def channel_request(path, method="GET", payload=None, max_bytes=131072):
    import urllib.request
    import urllib.error
    token = os.environ.get("VISIONCLAUDE_CHANNEL_TOKEN", "")
    if len(token) < 32:
        raise HTTPException(503, "Claude channel not configured")
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    req = urllib.request.Request(channel_base() + path,
        data=payload, method=method,
        headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
    try:
        with opener.open(req, timeout=5) as response:
            raw = response.read(max_bytes + 1)
            if len(raw) > max_bytes:
                raise HTTPException(502, "Oversized channel response")
            result = json.loads(raw)
            if not isinstance(result, dict):
                raise HTTPException(502, "Invalid channel response")
            return result
    except urllib.error.HTTPError as exc:
        raise HTTPException(exc.code if exc.code in (404, 422, 429) else 503,
                            "Claude channel request unsuccessful")
    except (OSError, ValueError):
        raise HTTPException(503, "Claude channel unavailable")

@app.post("/claude/messages", status_code=202, dependencies=[Depends(auth)])
async def claude_message(request: Request):
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > 32768:
            raise HTTPException(413, "Message too large")
        body.extend(chunk)
    try:
        data = json.loads(body)
        text = data.get("text")
        if not isinstance(text, str) or not text.strip() or len(text.encode("utf-16-le")) // 2 > 8000:
            raise ValueError()
    except (ValueError, AttributeError, UnicodeError):
        raise HTTPException(422, "Invalid message")
    result = await run_in_threadpool(channel_request, "/message", "POST",
        json.dumps({"text": text}, ensure_ascii=False).encode("utf-8"))
    try:
        identifier = str(uuid.UUID(result["id"]))
    except (ValueError, KeyError, TypeError, AttributeError):
        raise HTTPException(502, "Invalid channel identifier")
    return {"id": identifier}

@app.get("/claude/replies/{identifier}", dependencies=[Depends(auth)])
def claude_reply(identifier: uuid.UUID):
    from fastapi.responses import JSONResponse
    result = channel_request("/reply/" + str(identifier))
    if result.get("status") == "pending":
        data = {"status": "pending"}
    elif result.get("status") == "completed" and isinstance(result.get("text"), str) and len(result["text"]) <= 16000:
        data = {"status": "completed", "text": result["text"]}
    else:
        raise HTTPException(502, "Invalid channel reply")
    return JSONResponse(data, headers={"Cache-Control": "no-store"})


@app.post("/claude/vision", status_code=202, dependencies=[Depends(auth)])
async def claude_vision(request: Request):
    import base64
    if request.headers.get("content-type", "").split(";")[0] != "image/jpeg":
        raise HTTPException(415, "JPEG required")
    prompt = request.query_params.get("text", "Describe what I am looking at.")
    if not prompt.strip() or len(prompt) > 1000:
        raise HTTPException(422, "Invalid visual question")
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > 1048576:
            raise HTTPException(413, "Image too large")
        body.extend(chunk)
    def submit():
        try:
            with warnings.catch_warnings():
                warnings.simplefilter("error", Image.DecompressionBombWarning)
                with Image.open(io.BytesIO(body), formats=["JPEG"]) as original:
                    if original.width * original.height > 2100000:
                        raise ValueError("Image too large")
                    image = ImageOps.exif_transpose(original).convert("RGB")
                    image.thumbnail((1280, 1280))
                    output = io.BytesIO()
                    image.save(output, format="JPEG", quality=80)
            if output.tell() > 1048576:
                raise ValueError("Encoded image too large")
        except (ValueError, OSError, Image.DecompressionBombError, Image.DecompressionBombWarning):
            raise HTTPException(422, "Invalid JPEG")
        result = channel_request("/message", "POST", json.dumps({
            "text": prompt, "image": base64.b64encode(output.getvalue()).decode("ascii")
        }).encode("utf-8"))
        try:
            return {"id": str(uuid.UUID(result["id"]))}
        except (ValueError, KeyError, TypeError, AttributeError):
            raise HTTPException(502, "Invalid channel identifier")
    return await run_in_threadpool(submit)


@app.get("/claude/sessions", dependencies=[Depends(auth)])
def claude_sessions():
    import re
    from fastapi.responses import JSONResponse
    result = channel_request("/sessions")
    names = result.get("sessions")
    if not isinstance(names, list) or len(names) > 1000 or any(
        not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name)
        for name in names
    ):
        raise HTTPException(502, "Invalid conversation catalog")
    if len(set(names)) != len(names):
        raise HTTPException(502, "Duplicate conversation names")
    return JSONResponse({"sessions": names}, headers={"Cache-Control": "no-store"})


@app.get("/claude/active-session", dependencies=[Depends(auth)])
def claude_active_session():
    import re
    from fastapi.responses import JSONResponse
    result = channel_request("/health")
    if result.get("service") != "visionclaude-channel" or result.get("version") != 1:
        raise HTTPException(502, "Invalid channel health")
    ready = result.get("mcp_initialized")
    name = result.get("active_session")
    if not isinstance(ready, bool) or (name is not None and (
        not ready or not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name)
    )):
        raise HTTPException(502, "Invalid active session")
    return JSONResponse({"ready": ready, "active_session": name},
                        headers={"Cache-Control": "no-store"})


@app.post("/claude/replies/{identifier}/ack", dependencies=[Depends(auth)])
def claude_reply_ack(identifier: uuid.UUID):
    from fastapi.responses import JSONResponse
    result = channel_request("/ack/" + str(identifier), "POST", b"{}")
    if result.get("acknowledged") is not True:
        raise HTTPException(502, "Invalid acknowledgement")
    return JSONResponse({"acknowledged": True}, headers={"Cache-Control": "no-store"})


SUSPENSION_REASONS = ("operator", "provider_exhausted", "invalid_state")
BUDGET_WINDOWS = (("minute", 60), ("hour", 3600), ("day", 86400))


def validated_local_budget(value):
    """Strictly validated copy of the channel's local admission counts (not provider quota)."""
    def bounded(number, low, high):
        return type(number) is int and low <= number <= high
    if not isinstance(value, dict) or type(value.get("persistent")) is not bool:
        raise ValueError("Invalid local budget")
    windows = value.get("windows")
    if not isinstance(windows, list) or len(windows) != len(BUDGET_WINDOWS):
        raise ValueError("Invalid local budget windows")
    result = []
    for window, (name, seconds) in zip(windows, BUDGET_WINDOWS):
        if not isinstance(window, dict) or window.get("window") != name or window.get("seconds") != seconds:
            raise ValueError("Invalid local budget window")
        request_limit = window.get("request_limit")
        image_limit = window.get("image_limit")
        if not (bounded(request_limit, 1, 100000) and bounded(image_limit, 0, 100000)
                and image_limit <= request_limit
                and bounded(window.get("requests"), 0, 100000) and bounded(window.get("images"), 0, 100000)):
            raise ValueError("Invalid local budget values")
        result.append({"window": name, "seconds": seconds,
                       "requests": window["requests"], "request_limit": request_limit,
                       "images": window["images"], "image_limit": image_limit})
    return {"persistent": value["persistent"], "windows": result}


@app.get("/claude/usage", dependencies=[Depends(auth)])
def claude_usage():
    from fastapi.responses import JSONResponse
    result = channel_request("/health")
    suspended = result.get("usage_suspended")
    if (result.get("service") != "visionclaude-channel"
            or result.get("version") != 1
            or type(suspended) is not bool):
        raise HTTPException(502, "Usage protection status unavailable")
    try:
        reason = result.get("usage_suspension_reason")
        if "usage_suspension_reason" in result and (
                (reason is not None and reason not in SUSPENSION_REASONS) or (reason is not None) != suspended):
            raise ValueError("Inconsistent suspension reason")
        reset_at = result.get("usage_suspension_reset_at")
        if reset_at is not None and (not isinstance(reset_at, str) or len(reset_at) > 64
                                     or reason != "provider_exhausted"):
            raise ValueError("Invalid suspension reset time")
        budget = validated_local_budget(result["local_budget"]) if "local_budget" in result else None
    except ValueError:
        raise HTTPException(502, "Usage protection status unavailable")
    # remaining_percent/reset_at are reserved for provider telemetry, which is not available.
    return JSONResponse({"suspended": suspended, "suspension_reason": reason,
                         "suspension_reset_at": reset_at, "billing_verified": False,
                         "remaining_percent": None, "reset_at": None, "local_budget": budget},
                        headers={"Cache-Control": "no-store"})


# Garage: vehicle/equipment profiles kept by the channel. Local data only; no Claude request.
GARAGE_MAX_BYTES = 1048576


def garage_response(result):
    from fastapi.responses import JSONResponse
    return JSONResponse(result, headers={"Cache-Control": "no-store"})


def is_uuid_text(value):
    try:
        return isinstance(value, str) and str(uuid.UUID(value)) == value
    except ValueError:
        return False


@app.get("/garage", dependencies=[Depends(auth)])
def garage_list():
    result = channel_request("/garage", max_bytes=GARAGE_MAX_BYTES)
    profiles = result.get("profiles")
    active = result.get("active_id")
    if (not isinstance(profiles, list) or len(profiles) > 500
            or any(not isinstance(p, dict) or not is_uuid_text(p.get("id")) for p in profiles)
            or (active is not None and not is_uuid_text(active))):
        raise HTTPException(502, "Invalid garage response")
    return garage_response({"profiles": profiles, "active_id": active})


@app.get("/garage/{identifier}", dependencies=[Depends(auth)])
def garage_get(identifier: uuid.UUID):
    result = channel_request("/garage/" + str(identifier), max_bytes=GARAGE_MAX_BYTES)
    profile = result.get("profile")
    if (not isinstance(profile, dict) or profile.get("id") != str(identifier)
            or type(result.get("active")) is not bool):
        raise HTTPException(502, "Invalid garage response")
    return garage_response({"profile": profile, "active": result["active"],
                            "vin_inspection": result.get("vin_inspection")})


@app.post("/garage/active", dependencies=[Depends(auth)])
async def garage_set_active(request: Request):
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > 1024:
            raise HTTPException(413, "Request too large")
        body.extend(chunk)
    try:
        data = json.loads(body)
        if not isinstance(data, dict) or list(data) != ["id"] or (
                data["id"] is not None and not is_uuid_text(data["id"])):
            raise ValueError()
    except (ValueError, UnicodeError):
        raise HTTPException(422, "Invalid active profile")
    result = await run_in_threadpool(channel_request, "/garage/active", "POST",
                                     json.dumps({"id": data["id"]}).encode())
    if result.get("active_id") != data["id"]:
        raise HTTPException(502, "Invalid garage response")
    return garage_response({"active_id": data["id"]})


@app.delete("/garage/{identifier}", dependencies=[Depends(auth)])
def garage_delete(identifier: uuid.UUID, confirm: bool = False):
    if not confirm:
        raise HTTPException(422, "Explicit confirmation required")
    result = channel_request("/garage/" + str(identifier) + "?confirm=true", "DELETE")
    if result.get("deleted") is not True:
        raise HTTPException(502, "Invalid garage response")
    return garage_response({"deleted": True})


from parts_routes import router as parts_router  # noqa: E402
app.include_router(parts_router)

from documents_routes import router as documents_router  # noqa: E402
app.include_router(documents_router)
