import asyncio
import io
import json
import os
import secrets
import struct
from pathlib import Path
from fastapi import APIRouter, WebSocket, WebSocketDisconnect
from PIL import Image
from continuous_recorder import ContinuousRecorder

router = APIRouter()
session_lock = asyncio.Lock()

def validated_frame(data):
    if len(data) > 2 * 1024 * 1024:
        raise ValueError("Frame too large")
    with Image.open(io.BytesIO(data), formats=["JPEG"]) as image:
        if image.width * image.height > 2_100_000:
            raise ValueError("Frame dimensions too large")
        image.load()
        out = io.BytesIO()
        image.convert("RGB").save(out, "JPEG", quality=85)
        return out.getvalue()

@router.websocket("/ws/media")
async def media_socket(ws: WebSocket):
    token = os.environ.get("MEDIA_TOKEN", "")
    supplied = ws.headers.get("authorization", "")
    if len(token) < 32 or not secrets.compare_digest(supplied.encode(), ("Bearer " + token).encode()):
        await ws.close(code=1008)
        return
    if session_lock.locked():
        await ws.close(code=1013)
        return
    async with session_lock:
        await ws.accept()
        directory = (Path(os.environ.get("MEDIA_DIRECTORY", "media-data")) / "videos")
        recorder = ContinuousRecorder(directory)
        try:
            await ws.send_json({"type": "ready", "version": 1})
            while True:
                message = await asyncio.wait_for(ws.receive(), timeout=30)
                if message["type"] == "websocket.disconnect":
                    break
                if message.get("bytes") is not None:
                    if recorder.session_id is None:
                        continue
                    payload = message["bytes"]
                    if payload.startswith(b"PCM1"):
                        if len(payload) < 10:
                            raise ValueError("Invalid audio packet")
                        offset = struct.unpack(">I", payload[4:8])[0]
                        await asyncio.to_thread(recorder.append_audio, payload[8:], offset)
                        continue
                    frame = await asyncio.to_thread(validated_frame, payload)
                    previous = len(recorder.segments)
                    result = await asyncio.to_thread(recorder.append, frame)
                    if recorder.audio_enabled and result is None and len(recorder.segments) != previous:
                        await ws.send_json({"type": "record.segment", "index": len(recorder.segments)})
                    if result is not None:
                        await ws.send_json({"type": "record.stopped", **result})
                elif message.get("text") is not None:
                    raw = message["text"]
                    if len(raw) > 1024:
                        raise ValueError("Control message too large")
                    command = json.loads(raw)
                    if not isinstance(command, dict):
                        raise ValueError("Invalid command")
                    kind = command.get("type")
                    if kind == "ping":
                        await ws.send_json({"type": "pong"})
                    elif kind == "record.start":
                        fps = command.get("fps", 10)
                        if type(fps) is not int or not 1 <= fps <= 30:
                            raise ValueError("Invalid fps")
                        duration = command.get("duration_seconds")
                        segment = command.get("segment_seconds", 600)
                        if duration is not None and (type(duration) is not int or not 1 <= duration <= 86400):
                            raise ValueError("Invalid duration")
                        if type(segment) is not int or not 1 <= segment <= 600:
                            raise ValueError("Invalid segment")
                        if recorder.session_id is not None:
                            raise RuntimeError("Recording already active")
                        audio = command.get("audio", False)
                        if type(audio) is not bool:
                            raise ValueError("Invalid audio preference")
                        recorder = ContinuousRecorder(directory, segment_seconds=segment, duration_seconds=duration, audio=audio)
                        identifier = await asyncio.to_thread(recorder.start, fps)
                        await ws.send_json({"type": "record.started", "id": identifier})
                    elif kind == "record.stop":
                        result = await asyncio.to_thread(recorder.stop)
                        await ws.send_json({"type": "record.stopped", **result})
                    else:
                        raise ValueError("Unknown command")
        except WebSocketDisconnect:
            pass
        except (ValueError, RuntimeError, OSError, asyncio.TimeoutError):
            try:
                await ws.close(code=1008)
            except (RuntimeError, WebSocketDisconnect):
                pass
        finally:
            if recorder.session_id is not None:
                try:
                    await asyncio.to_thread(recorder.stop, True)
                except (RuntimeError, OSError):
                    pass
