//! Media HTTP routes (`/photos`, `/videos`, `/recordings`, `/storage`),
//! ported from `media/app.py` with the same status codes, JSON shapes,
//! limits, headers, locks and on-disk layout.
//!
//! Layout under `MEDIA_DIRECTORY` (default `media-data`): `<uuid>.jpg`
//! photos; `videos/<uuid>.mp4` segments and merged outputs;
//! `videos/<uuid>.session.json` manifests; `videos/<uuid>.merged.json`
//! merge markers. Either backend can serve the other's files.
//!
//! Work that must not be abandoned when a client disconnects (photo save,
//! merge, cleanup, delete, thumbnails) runs in a spawned task, as Python's
//! synchronous handlers keep running on their worker thread.

use crate::error::ApiError;
use crate::files::{self, DiskUsage, TempDir};
use crate::gateway::{latin1, path_uuid, read_body, route_segment};
use crate::process::Run;
use crate::pycompat;
use crate::recorder::RecorderConfig;
use crate::AppState;
use axum::body::Body;
use axum::extract::{Path as UrlPath, State};
use axum::http::{header, HeaderMap, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, post, MethodRouter};
use axum::{Json, Router};
use serde_json::{json, Map, Value};
use std::collections::HashSet;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{Mutex, Semaphore};

pub const MAX_PHOTO_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_MERGED_BYTES: u64 = 16 * 1024 * 1024 * 1024;
pub const MERGE_HEADROOM: u64 = 64 * 1024 * 1024;
pub const MERGE_RESERVE: u64 = 1024 * 1024 * 1024;
pub const MAX_SEGMENTS: usize = 1440;
pub const MAX_MANIFEST_BYTES: u64 = 2 * 1024 * 1024;
pub const MAX_MARKER_BYTES: u64 = 4096;
pub const MAX_THUMBNAIL_BYTES: u64 = 262_144;
pub const THUMBNAIL_SLOTS: usize = 2;
pub const PROBE_TIMEOUT: Duration = Duration::from_secs(15);
pub const CONCAT_TIMEOUT: Duration = Duration::from_secs(1800);
pub const THUMBNAIL_TIMEOUT: Duration = Duration::from_secs(15);
pub const CLEANUP_AGE_SECONDS: f64 = 86400.0;
const FINALIZED: [&str; 3] = ["completed", "interrupted", "partial"];

pub type DiskProbe = Arc<dyn Fn(&Path) -> io::Result<DiskUsage> + Send + Sync>;

/// Process-wide media state: storage root, single-user locks and injectable
/// probes (tests replace the disk probe and recorder clock).
pub struct MediaState {
    pub root: PathBuf,
    pub recorder: RecorderConfig,
    pub disk: DiskProbe,
    /// Python `merge_lock`: merge, cleanup and delete are mutually exclusive.
    pub merge_lock: Arc<Mutex<()>>,
    /// Python `thumbnail_lock = BoundedSemaphore(2)`.
    pub thumbnails: Arc<Semaphore>,
    /// Python `session_lock`: one `/ws/media` connection per process.
    pub session_lock: Arc<Mutex<()>>,
}

impl MediaState {
    pub fn new(root: PathBuf) -> Self {
        Self {
            root,
            recorder: RecorderConfig::default(),
            disk: Arc::new(files::disk_usage),
            merge_lock: Arc::new(Mutex::new(())),
            thumbnails: Arc::new(Semaphore::new(THUMBNAIL_SLOTS)),
            session_lock: Arc::new(Mutex::new(())),
        }
    }

    fn videos(&self) -> PathBuf {
        self.root.join("videos")
    }
}

type Result<T> = std::result::Result<T, ApiError>;

/// FastAPI routes declared for GET do not answer HEAD (405), unlike axum's `get`.
pub(crate) fn get_only<H, T>(handler: H) -> MethodRouter<AppState>
where
    H: axum::handler::Handler<T, AppState>,
    T: 'static,
{
    get(handler)
        .head(|| async { ApiError::new(StatusCode::METHOD_NOT_ALLOWED, "Method Not Allowed") })
}

pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/photos", post(post_photo))
        .route("/photos/{identifier}", get_only(get_photo))
        .route("/videos/{identifier}", get_only(get_video))
        .route("/videos/{identifier}/thumbnail", get_only(thumbnail))
        .route("/recordings", get_only(list_recordings))
        .route(
            "/recordings/{identifier}",
            get_only(get_recording).merge(delete(delete_recording)),
        )
        .route("/recordings/{identifier}/merge", post(merge_recording))
        .route("/storage", get_only(storage))
        .route("/storage/cleanup-merged", post(cleanup_merged))
}

// ---------------------------------------------------------------------------
// Query parameters (FastAPI/pydantic semantics)
// ---------------------------------------------------------------------------

pub(crate) struct Query(Vec<(String, String)>);

impl Query {
    pub(crate) fn parse(uri: &Uri) -> Self {
        Query(
            form_urlencoded::parse(uri.query().unwrap_or("").as_bytes())
                .map(|(k, v)| (k.into_owned(), v.into_owned()))
                .collect(),
        )
    }

    /// Starlette keeps the last value of a repeated parameter.
    pub(crate) fn last(&self, name: &str) -> Option<&str> {
        self.0
            .iter()
            .rev()
            .find(|(k, _)| k == name)
            .map(|(_, v)| v.as_str())
    }

    pub(crate) fn float(&self, name: &str, default: f64, errors: &mut Vec<Value>) -> f64 {
        match self.last(name) {
            None => default,
            Some(raw) => pycompat::pydantic_float(raw).unwrap_or_else(|| {
                errors.push(ApiError::query_error("float", name, raw));
                default
            }),
        }
    }

    pub(crate) fn int(&self, name: &str, default: i64, errors: &mut Vec<Value>) -> i64 {
        match self.last(name) {
            None => default,
            Some(raw) => pycompat::pydantic_int(raw).unwrap_or_else(|| {
                errors.push(ApiError::query_error("int", name, raw));
                default
            }),
        }
    }

    pub(crate) fn bool(&self, name: &str, default: bool, errors: &mut Vec<Value>) -> bool {
        match self.last(name) {
            None => default,
            Some(raw) => pycompat::pydantic_bool(raw).unwrap_or_else(|| {
                errors.push(ApiError::query_error("bool", name, raw));
                default
            }),
        }
    }
}

pub(crate) fn check(errors: Vec<Value>) -> Result<()> {
    if errors.is_empty() {
        Ok(())
    } else {
        Err(ApiError::validation(errors))
    }
}

/// Path UUID validation that also collects query errors (FastAPI reports
/// path errors first, then query errors, in one 422 body).
pub(crate) fn path_uuid_into(raw: &str, errors: &mut Vec<Value>) -> String {
    match path_uuid(raw) {
        Ok(id) => id,
        Err(e) => {
            if let Value::Array(items) = e.detail {
                errors.extend(items);
            }
            String::new()
        }
    }
}

/// Awaits a spawned task; a panic is an unhandled exception (500).
pub(crate) async fn spawned<T: Send + 'static>(
    future: impl std::future::Future<Output = Result<T>> + Send + 'static,
) -> Result<T> {
    tokio::spawn(future)
        .await
        .unwrap_or_else(|_| Err(ApiError::internal()))
}

pub(crate) async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> Result<T> + Send + 'static,
) -> Result<T> {
    tokio::task::spawn_blocking(work)
        .await
        .unwrap_or_else(|_| Err(ApiError::internal()))
}

pub(crate) fn internal<E>(_: E) -> ApiError {
    ApiError::internal()
}

// ---------------------------------------------------------------------------
// Photos and file downloads
// ---------------------------------------------------------------------------

async fn post_photo(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    body: Body,
) -> Result<Response> {
    state.authorize(&headers)?;
    let query = Query::parse(&uri);
    let mut errors = Vec::new();
    let contrast = query.float("contrast", 1.0, &mut errors);
    let brightness = query.float("brightness", 1.0, &mut errors);
    check(errors)?;
    let allowed = 0.25..=3.0;
    if !(allowed.contains(&contrast) && allowed.contains(&brightness)) {
        return Err(ApiError::unprocessable("Enhancement outside allowed range"));
    }
    let content_type = headers
        .get(header::CONTENT_TYPE)
        .map(|v| latin1(v.as_bytes()));
    if content_type.as_deref() != Some("image/jpeg") {
        return Err(ApiError::new(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "JPEG required",
        ));
    }
    let data = read_body(body, MAX_PHOTO_BYTES, "Image too large").await?;
    let root = state.media.root.clone();
    let saved = blocking(move || {
        let (encoded, width, height) = crate::photo::enhance(&data, contrast, brightness)
            .ok_or_else(|| ApiError::new(StatusCode::BAD_REQUEST, "Invalid or oversized JPEG"))?;
        files::mkdir_p(&root, 0o700).map_err(internal)?;
        let id = uuid::Uuid::new_v4().to_string();
        let mut file = std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(root.join(format!("{id}.jpg")))
            .map_err(internal)?;
        io::Write::write_all(&mut file, &encoded).map_err(internal)?;
        Ok(json!({"id": id, "width": width, "height": height}))
    })
    .await?;
    Ok((StatusCode::CREATED, Json(saved)).into_response())
}

async fn serve(
    state: &AppState,
    headers: &HeaderMap,
    raw: &str,
    path: impl Fn(&MediaState, &str) -> PathBuf,
    missing: &str,
    media_type: &'static str,
) -> Result<Response> {
    route_segment(raw)?;
    state.authorize(headers)?;
    let id = path_uuid(raw)?;
    let target = path(&state.media, &id);
    if !files::is_file(&target) {
        return Err(ApiError::new(StatusCode::NOT_FOUND, missing));
    }
    Ok(files::file_response(&target, media_type, headers).await)
}

async fn get_photo(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    let path = |m: &MediaState, id: &str| m.root.join(format!("{id}.jpg"));
    serve(
        &state,
        &headers,
        &raw,
        path,
        "Photo not found",
        "image/jpeg",
    )
    .await
}

async fn get_video(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    let path = |m: &MediaState, id: &str| m.videos().join(format!("{id}.mp4"));
    serve(&state, &headers, &raw, path, "Video not found", "video/mp4").await
}

async fn get_recording(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    let path = |m: &MediaState, id: &str| m.videos().join(format!("{id}.session.json"));
    serve(
        &state,
        &headers,
        &raw,
        path,
        "Recording not found",
        "application/json",
    )
    .await
}

async fn thumbnail(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let id = path_uuid(&raw)?;
    let target = state.media.videos().join(format!("{id}.mp4"));
    if !files::is_file(&target) {
        return Err(ApiError::new(StatusCode::NOT_FOUND, "Video not found"));
    }
    let permit = state
        .media
        .thumbnails
        .clone()
        .try_acquire_owned()
        .map_err(|_| ApiError::new(StatusCode::TOO_MANY_REQUESTS, "Thumbnail generator busy"))?;
    let image = spawned(async move {
        let _permit = permit;
        let work = TempDir(files::mkdtemp(&std::env::temp_dir()).map_err(internal)?);
        let output = work.0.join("preview.jpg");
        let unavailable = || ApiError::unprocessable("Thumbnail unavailable");
        Run::new("ffmpeg", THUMBNAIL_TIMEOUT)
            .args(["-nostdin", "-v", "error", "-threads", "1", "-i"])
            .arg(&target)
            .args([
                "-map",
                "0:v:0",
                "-frames:v",
                "1",
                "-vf",
                "scale=320:180:force_original_aspect_ratio=decrease",
                "-q:v",
                "5",
                "-threads",
                "1",
            ])
            .arg(&output)
            .output()
            .await
            .map_err(|_| unavailable())?;
        match std::fs::metadata(&output) {
            Ok(meta) if meta.is_file() && (1..=MAX_THUMBNAIL_BYTES).contains(&meta.len()) => {}
            _ => return Err(unavailable()),
        }
        std::fs::read(&output).map_err(|_| unavailable())
    })
    .await?;
    Ok((
        [
            (header::CONTENT_TYPE, "image/jpeg"),
            (header::CACHE_CONTROL, "no-store"),
        ],
        image,
    )
        .into_response())
}

// ---------------------------------------------------------------------------
// Manifest parsing (Python exception semantics)
// ---------------------------------------------------------------------------

/// Reads and parses a JSON file as Python's `json.loads(path.read_text())`.
fn read_json(path: &Path) -> Option<Value> {
    let bytes = std::fs::read(path).ok()?;
    let text = String::from_utf8(bytes).ok()?;
    serde_json::from_str(&text).ok()
}

/// Items of `session["segments"]` when it is iterated by a `for` loop:
/// a list, or an empty string/object (which iterate to nothing). `None`
/// stands for the `TypeError` any other value raises once iterated.
fn iterated(value: &Value) -> Option<&[Value]> {
    match value {
        Value::Array(items) => Some(items),
        Value::String(s) if s.is_empty() => Some(&[]),
        Value::Object(m) if m.is_empty() => Some(&[]),
        _ => None,
    }
}

/// `str(uuid.UUID(segment["id"]))` for one segment entry. `None` covers the
/// `KeyError`/`TypeError`/`ValueError` cases and also non-string ids, which
/// raise `AttributeError` in Python (an unhandled 500 there; see the known
/// divergences in contract/README.md).
fn segment_id(segment: &Value) -> Option<String> {
    segment
        .as_object()?
        .get("id")?
        .as_str()
        .and_then(pycompat::py_uuid)
}

fn segment_ids(segments: &Value) -> Option<Vec<String>> {
    iterated(segments)?.iter().map(segment_id).collect()
}

// ---------------------------------------------------------------------------
// Recordings listing and merge
// ---------------------------------------------------------------------------

async fn list_recordings(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
) -> Result<Response> {
    state.authorize(&headers)?;
    let query = Query::parse(&uri);
    let mut errors = Vec::new();
    let limit = query.int("limit", 50, &mut errors);
    let offset = query.int("offset", 0, &mut errors);
    check(errors)?;
    if !(1..=100).contains(&limit) || !(0..=100_000).contains(&offset) {
        return Err(ApiError::unprocessable("Invalid pagination"));
    }
    let directory = state.media.videos();
    let body =
        blocking(move || Ok(recordings_page(&directory, limit as usize, offset as usize))).await?;
    Ok(Json(body).into_response())
}

fn recording_entry(
    directory: &Path,
    path: &Path,
    identifier: &str,
    modified_ns: i128,
) -> Option<Value> {
    if std::fs::metadata(path).ok()?.len() > MAX_MANIFEST_BYTES {
        return None;
    }
    let session = read_json(path)?;
    let session = session.as_object()?;
    if session.get("id")?.as_str() != Some(identifier) {
        return None;
    }
    let status = session.get("status")?.clone();
    // `session["segments"][:1440]`: a list is sliced, an empty string slices to
    // nothing; anything else raises once indexed or sliced.
    let items: &[Value] = match session.get("segments")? {
        Value::Array(items) => &items[..items.len().min(MAX_SEGMENTS)],
        Value::String(s) if s.is_empty() => &[],
        _ => return None,
    };
    let mut segments = Vec::new();
    for segment in items {
        let sid = segment_id(segment)?;
        let video = directory.join(format!("{sid}.mp4"));
        if files::is_file(&video) {
            let bytes = std::fs::metadata(&video).ok()?.len();
            segments.push(json!({"id": sid, "bytes": bytes}));
        }
    }
    Some(json!({
        "id": identifier,
        "status": status,
        "updated_ms": (modified_ns.div_euclid(1_000_000)) as i64,
        "segments": segments,
    }))
}

pub fn recordings_page(directory: &Path, limit: usize, offset: usize) -> Value {
    let mut entries: Vec<(i128, String, String)> = files::glob_suffix(directory, ".session.json")
        .into_iter()
        .filter_map(|name| {
            let identifier = pycompat::py_uuid(name.strip_suffix(".session.json")?)?;
            let meta = std::fs::metadata(directory.join(&name)).ok()?;
            Some((files::mtime_ns(&meta), identifier, name))
        })
        .collect();
    entries.sort_by(|a, b| b.cmp(a));
    let total = entries.len();
    let results: Vec<Value> = entries
        .iter()
        .skip(offset)
        .take(limit)
        .filter_map(|(modified, identifier, name)| {
            recording_entry(directory, &directory.join(name), identifier, *modified)
        })
        .collect();
    let next = (offset + limit < total).then_some(offset + limit);
    json!({"recordings": results, "next_offset": next})
}

async fn merge_recording(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let id = path_uuid(&raw)?;
    let media = state.media.clone();
    let manifest = media.videos().join(format!("{id}.session.json"));
    if !files::is_file(&manifest) {
        return Err(ApiError::new(StatusCode::NOT_FOUND, "Recording not found"));
    }
    let guard = media
        .merge_lock
        .clone()
        .try_lock_owned()
        .map_err(|_| ApiError::new(StatusCode::CONFLICT, "Another merge is running"))?;
    let result = spawned(async move {
        let _guard = guard;
        merge_locked(&media, &id, &manifest).await
    })
    .await?;
    Ok(Json(result).into_response())
}

async fn merge_locked(media: &MediaState, identifier: &str, manifest: &Path) -> Result<Value> {
    let directory = media.videos();
    // Python lets manifest errors escape this handler (500).
    let session = read_json(manifest).ok_or_else(ApiError::internal)?;
    let session = session.as_object().ok_or_else(ApiError::internal)?;
    let status = session.get("status").ok_or_else(ApiError::internal)?;
    if !status.as_str().is_some_and(|s| FINALIZED.contains(&s)) {
        return Err(ApiError::new(
            StatusCode::CONFLICT,
            "Recording not finalized",
        ));
    }
    let ids = session
        .get("segments")
        .and_then(segment_ids)
        .ok_or_else(ApiError::internal)?;
    if ids.is_empty() || ids.len() > MAX_SEGMENTS {
        return Err(ApiError::unprocessable("Unsupported segment count"));
    }
    let paths: Vec<PathBuf> = ids
        .iter()
        .map(|i| directory.join(format!("{i}.mp4")))
        .collect();
    if !paths.iter().all(|p| files::is_file(p)) {
        return Err(ApiError::new(StatusCode::CONFLICT, "Segment missing"));
    }
    let mut total: u64 = 0;
    for path in &paths {
        total += std::fs::metadata(path).map_err(internal)?.len();
    }
    if total > MAX_MERGED_BYTES - MERGE_HEADROOM {
        return Err(ApiError::new(
            StatusCode::PAYLOAD_TOO_LARGE,
            "Merged file exceeds current download limit",
        ));
    }
    let free = (media.disk)(&directory).map_err(internal)?.free;
    if u128::from(free) < u128::from(total) * 2 + u128::from(MERGE_RESERVE) {
        return Err(ApiError::new(
            StatusCode::INSUFFICIENT_STORAGE,
            "Insufficient storage",
        ));
    }
    let output_id = uuid::Uuid::new_v4().to_string();
    let work = TempDir(files::mkdtemp(&directory).map_err(internal)?);
    let listing = work.0.join("segments.txt");
    for (i, path) in paths.iter().enumerate() {
        std::fs::hard_link(path, work.0.join(format!("{i}.mp4"))).map_err(internal)?;
    }
    let text: String = (0..paths.len())
        .map(|i| format!("file '{i}.mp4'\n"))
        .collect();
    std::fs::write(&listing, text).map_err(internal)?;
    let output = work.0.join("merged.mp4");
    let unable = || ApiError::unprocessable("Unable to merge segments");
    let mut audio_flags = Vec::with_capacity(paths.len());
    for path in &paths {
        let probe = Run::new("ffprobe", PROBE_TIMEOUT)
            .args([
                "-v",
                "error",
                "-select_streams",
                "a:0",
                "-show_entries",
                "stream=codec_name",
                "-of",
                "json",
            ])
            .arg(path)
            .capture()
            .output()
            .await
            .map_err(|_| unable())?;
        // json.loads(probe)["streams"] errors are not caught in Python (500).
        let streams = serde_json::from_slice::<Value>(&probe)
            .ok()
            .and_then(|v| v.as_object().and_then(|o| o.get("streams")).cloned())
            .ok_or_else(ApiError::internal)?;
        audio_flags.push(py_truthy(&streams));
    }
    if audio_flags.iter().any(|f| *f) && !audio_flags.iter().all(|f| *f) {
        return Err(ApiError::unprocessable(
            "Mixed audio and silent segments; originals retained",
        ));
    }
    Run::new("ffmpeg", CONCAT_TIMEOUT)
        .args([
            "-nostdin", "-v", "error", "-xerror", "-f", "concat", "-safe", "1", "-i",
        ])
        .arg(&listing)
        .args([
            "-map",
            "0:v:0",
            "-map",
            "0:a:0?",
            "-c",
            "copy",
            "-movflags",
            "+faststart",
        ])
        .arg(&output)
        .output()
        .await
        .map_err(|_| unable())?;
    match std::fs::metadata(&output) {
        Ok(meta) if meta.is_file() && (1..=MAX_MERGED_BYTES).contains(&meta.len()) => {}
        _ => {
            return Err(ApiError::new(
                StatusCode::PAYLOAD_TOO_LARGE,
                "Invalid merged output size",
            ))
        }
    }
    let marker = format!(
        "{{\"id\": {}, \"source\": {}}}",
        files::py_json_str(&output_id),
        files::py_json_str(identifier)
    );
    std::fs::write(directory.join(format!("{output_id}.merged.json")), marker).map_err(internal)?;
    std::fs::rename(&output, directory.join(format!("{output_id}.mp4"))).map_err(internal)?;
    Ok(json!({"id": output_id, "segments": ids.len()}))
}

/// Python `bool(value)` for a decoded JSON value.
fn py_truthy(value: &Value) -> bool {
    match value {
        Value::Null => false,
        Value::Bool(b) => *b,
        Value::Number(n) => n.as_f64() != Some(0.0),
        Value::String(s) => !s.is_empty(),
        Value::Array(a) => !a.is_empty(),
        Value::Object(o) => !o.is_empty(),
    }
}

// ---------------------------------------------------------------------------
// Storage, cleanup and deletion
// ---------------------------------------------------------------------------

async fn storage(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let media = state.media.clone();
    let body = blocking(move || {
        files::mkdir_p(&media.root, 0o777).map_err(internal)?;
        let usage = (media.disk)(&media.root).map_err(internal)?;
        let directory = media.videos();
        let (mut merged_bytes, mut merged_count) = (0u64, 0u64);
        for name in files::glob_suffix(&directory, ".merged.json") {
            let Some(identifier) = name
                .strip_suffix(".merged.json")
                .and_then(pycompat::py_uuid)
            else {
                continue;
            };
            let Some(data) = read_json(&directory.join(&name)) else {
                continue;
            };
            if data
                .as_object()
                .and_then(|d| d.get("id"))
                .and_then(Value::as_str)
                != Some(&identifier)
            {
                continue;
            }
            let video = directory.join(format!("{identifier}.mp4"));
            if files::is_file(&video) {
                if let Ok(meta) = std::fs::metadata(&video) {
                    merged_bytes += meta.len();
                    merged_count += 1;
                }
            }
        }
        Ok(json!({
            "capacity_bytes": usage.total,
            "free_bytes": usage.free,
            "used_bytes": usage.used,
            "merged_bytes": merged_bytes,
            "merged_count": merged_count,
        }))
    })
    .await?;
    Ok(Json(body).into_response())
}

enum Marker {
    /// `continue` in Python: not counted.
    Ignored,
    /// Counted in `skipped`.
    Skipped,
    Removed(u64),
    /// Video removed but the marker could not be (Python counts both).
    RemovedMarkerKept(u64),
}

fn cleanup_marker(directory: &Path, name: &str, cutoff: f64) -> Marker {
    let marker = directory.join(name);
    let Some(identifier) = name
        .strip_suffix(".merged.json")
        .and_then(pycompat::py_uuid)
    else {
        return Marker::Skipped;
    };
    if files::is_symlink(&marker) {
        return Marker::Ignored;
    }
    match std::fs::metadata(&marker) {
        Ok(meta) if meta.len() > MAX_MARKER_BYTES => return Marker::Ignored,
        Ok(_) => {}
        Err(_) => return Marker::Skipped,
    }
    let Some(Value::Object(data)) = read_json(&marker) else {
        return Marker::Skipped;
    };
    match data.get("id") {
        None => return Marker::Skipped,
        Some(id) if id.as_str() != Some(&identifier) => return Marker::Ignored,
        Some(_) => {}
    }
    // uuid.UUID(data["source"]): missing/null/invalid string are skipped; other
    // types raise AttributeError in Python (500; known divergence).
    if data
        .get("source")
        .and_then(Value::as_str)
        .and_then(pycompat::py_uuid)
        .is_none()
    {
        return Marker::Skipped;
    }
    let video = directory.join(format!("{identifier}.mp4"));
    if files::is_symlink(&video) || !files::is_file(&video) {
        return Marker::Ignored;
    }
    let (Ok(video_meta), Ok(marker_meta)) = (std::fs::metadata(&video), std::fs::metadata(&marker))
    else {
        return Marker::Skipped;
    };
    if files::mtime(&video_meta).max(files::mtime(&marker_meta)) > cutoff {
        return Marker::Skipped;
    }
    if std::fs::remove_file(&video).is_err() {
        return Marker::Skipped;
    }
    match files::remove_missing_ok(&marker) {
        Ok(()) => Marker::Removed(video_meta.len()),
        Err(_) => Marker::RemovedMarkerKept(video_meta.len()),
    }
}

async fn cleanup_merged(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
) -> Result<Response> {
    state.authorize(&headers)?;
    let mut errors = Vec::new();
    let confirm = Query::parse(&uri).bool("confirm", false, &mut errors);
    check(errors)?;
    if !confirm {
        return Err(ApiError::unprocessable("Explicit confirmation required"));
    }
    let media = state.media.clone();
    let guard = media
        .merge_lock
        .clone()
        .try_lock_owned()
        .map_err(|_| ApiError::new(StatusCode::CONFLICT, "Merge in progress"))?;
    let body = blocking(move || {
        let _guard = guard;
        let directory = media.videos();
        let cutoff = files::now() - CLEANUP_AGE_SECONDS;
        let (mut removed, mut reclaimed, mut skipped) = (0u64, 0u64, 0u64);
        for name in files::glob_suffix(&directory, ".merged.json") {
            match cleanup_marker(&directory, &name, cutoff) {
                Marker::Ignored => {}
                Marker::Skipped => skipped += 1,
                Marker::Removed(size) => {
                    removed += 1;
                    reclaimed += size;
                }
                Marker::RemovedMarkerKept(size) => {
                    removed += 1;
                    reclaimed += size;
                    skipped += 1;
                }
            }
        }
        Ok(json!({"removed": removed, "reclaimed_bytes": reclaimed, "skipped": skipped}))
    })
    .await?;
    Ok(Json(body).into_response())
}

/// Validation failures of `delete_recording`: `Invalid` is the generic 409
/// ("Unable to validate recording"); `Http` carries a specific response.
enum DeleteCheck {
    Invalid,
    Http(ApiError),
}

fn manifest_segments(
    path: &Path,
    own: Option<&str>,
) -> std::result::Result<HashSet<String>, DeleteCheck> {
    let meta = std::fs::metadata(path).map_err(|_| DeleteCheck::Invalid)?;
    if files::is_symlink(path) || meta.len() > MAX_MANIFEST_BYTES {
        return Err(DeleteCheck::Invalid);
    }
    let session = read_json(path).ok_or(DeleteCheck::Invalid)?;
    let session: &Map<String, Value> = session.as_object().ok_or(DeleteCheck::Invalid)?;
    if let Some(identifier) = own {
        if session.get("id").ok_or(DeleteCheck::Invalid)?.as_str() != Some(identifier) {
            return Err(DeleteCheck::Invalid);
        }
        let status = session.get("status").ok_or(DeleteCheck::Invalid)?;
        if !status.as_str().is_some_and(|s| FINALIZED.contains(&s)) {
            return Err(DeleteCheck::Http(ApiError::new(
                StatusCode::CONFLICT,
                "Recording not finalized",
            )));
        }
    }
    let ids = session
        .get("segments")
        .and_then(segment_ids)
        .ok_or(DeleteCheck::Invalid)?;
    Ok(ids.into_iter().collect())
}

fn validate_delete(
    directory: &Path,
    manifest_name: &str,
    identifier: &str,
) -> std::result::Result<Vec<PathBuf>, DeleteCheck> {
    let manifest = directory.join(manifest_name);
    if files::is_symlink(&manifest) {
        return Err(DeleteCheck::Invalid);
    }
    let ids = manifest_segments(&manifest, Some(identifier))?;
    if ids.len() > MAX_SEGMENTS {
        return Err(DeleteCheck::Invalid);
    }
    // Fail closed if another manifest references any of these segments.
    for other in files::glob_suffix(directory, ".session.json") {
        if other == manifest_name {
            continue;
        }
        let other_path = directory.join(&other);
        if files::is_symlink(&other_path) {
            return Err(DeleteCheck::Invalid);
        }
        let references = manifest_segments(&other_path, None)?;
        if !ids.is_disjoint(&references) {
            return Err(DeleteCheck::Http(ApiError::new(
                StatusCode::CONFLICT,
                "Shared segment reference",
            )));
        }
    }
    let paths: Vec<PathBuf> = ids
        .iter()
        .map(|sid| directory.join(format!("{sid}.mp4")))
        .collect();
    if paths.iter().any(|p| files::is_symlink(p)) {
        return Err(DeleteCheck::Invalid);
    }
    Ok(paths)
}

async fn delete_recording(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let mut errors = Vec::new();
    let identifier = path_uuid_into(&raw, &mut errors);
    let confirm = Query::parse(&uri).bool("confirm", false, &mut errors);
    check(errors)?;
    if !confirm {
        return Err(ApiError::unprocessable("Explicit confirmation required"));
    }
    let media = state.media.clone();
    let guard = media
        .merge_lock
        .clone()
        .try_lock_owned()
        .map_err(|_| ApiError::new(StatusCode::CONFLICT, "Storage operation in progress"))?;
    let body = blocking(move || {
        let _guard = guard;
        let directory = media.videos();
        let manifest_name = format!("{identifier}.session.json");
        let manifest = directory.join(&manifest_name);
        if !files::is_file(&manifest) {
            return Err(ApiError::new(StatusCode::NOT_FOUND, "Recording not found"));
        }
        let paths =
            validate_delete(&directory, &manifest_name, &identifier).map_err(|e| match e {
                DeleteCheck::Invalid => {
                    ApiError::new(StatusCode::CONFLICT, "Unable to validate recording")
                }
                DeleteCheck::Http(error) => error,
            })?;
        let incomplete = |_| {
            ApiError::new(
                StatusCode::INTERNAL_SERVER_ERROR,
                "Deletion incomplete; refresh and retry",
            )
        };
        let mut removed = 0u64;
        for path in &paths {
            if files::is_file(path) {
                std::fs::remove_file(path).map_err(incomplete)?;
                removed += 1;
            }
        }
        std::fs::remove_file(&manifest).map_err(incomplete)?;
        Ok(json!({"removed_segments": removed}))
    })
    .await?;
    Ok(Json(body).into_response())
}

#[cfg(test)]
#[path = "media_tests.rs"]
mod tests;
