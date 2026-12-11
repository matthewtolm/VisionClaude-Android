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
