//! Document library routes (`/documents`, `/internal/documents`), ported from
//! `media/documents_routes.py` with the same status codes, JSON shapes,
//! limits, headers and on-disk layout (`MEDIA_DIRECTORY/documents/<uuid>/`).
//!
//! PDFs are untrusted. Rust never parses them: text extraction and page
//! rendering run in the unchanged Python worker (`media/documents_worker.py`)
//! as a resource-limited child process with a minimal environment, exactly
//! as the Python gateway starts it. The worker is located with
//! `VISIONCLAUDE_DOCUMENTS_WORKER` (path to `documents_worker.py`) and
//! `VISIONCLAUDE_DOCUMENTS_PYTHON` (interpreter with pypdf, pypdfium2 and
//! Pillow; default `python3`). Without a worker path, uploads are stored and
//! stay `queued` (extraction resumes once configured) and page images answer
//! 422, as a worker that cannot start does in Python.
//!
//! Internal routes accept only the channel token from a `127.0.0.1`/`::1`
//! peer and refuse requests carrying proxy headers.

use crate::channel::EnvSource;
use crate::error::ApiError;
use crate::files;
use crate::gateway::{latin1, path_uuid, route_segment};
use crate::media::{blocking, check, get_only, path_uuid_into, Query};
use crate::pycompat;
use crate::AppState;
use axum::body::Body;
use axum::extract::{ConnectInfo, Path as UrlPath, Request, State};
use axum::http::{header, HeaderMap, HeaderValue, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, post};
use axum::{Json, Router};
use http_body_util::BodyExt;
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use std::fs;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::io::AsyncReadExt;
use tokio::sync::Semaphore;

pub const MAX_UPLOAD_BYTES: u64 = 200 * 1024 * 1024;
pub const MAX_DOCUMENTS: usize = 1000;
pub const MAX_ACTIVE_JOBS: usize = 20;
pub const DEFAULT_QUOTA_BYTES: u64 = 10 * 1024 * 1024 * 1024;
pub const DEFAULT_RESERVE_BYTES: u64 = 1024 * 1024 * 1024;
const STATUSES: [&str; 4] = ["queued", "extracting", "ready", "failed"];
pub const MAX_ATTEMPTS: i64 = 3;
pub const MAX_SEARCH_LIMIT: i64 = 20;
pub const MAX_READ_SPAN: i64 = 5;
pub const RENDER_DEFAULT_EDGE: i64 = 1600;
pub const MAX_JSON_BYTES: u64 = 65536;
const MAX_IMAGE_BYTES: usize = 1_048_576;
const RENDER_TIMEOUT: Duration = Duration::from_secs(45);
const CHECK_EVERY: u64 = 8 * 1024 * 1024;
const KIB: u64 = 1024;

type Result<T> = std::result::Result<T, ApiError>;

/// Process-wide document state (Python module globals).
pub struct DocumentsState {
    pub root: PathBuf,
    env: EnvSource,
    /// Python `upload_lock` (asyncio): one upload at a time, others get 429.
    upload_lock: tokio::sync::Mutex<()>,
    /// Python `storage_lock` (threading): serializes deletions.
    storage_lock: Mutex<()>,
    /// Python `render_slots = BoundedSemaphore(2)`.
    render_slots: Semaphore,
    pub extractor: Arc<Extractor>,
}

impl DocumentsState {
    pub fn new(media_root: &Path, env: EnvSource) -> Self {
        let root = media_root.join("documents");
        Self {
            extractor: Arc::new(Extractor::new(root.clone(), env.clone())),
            root,
            env,
            upload_lock: tokio::sync::Mutex::new(()),
            storage_lock: Mutex::new(()),
            render_slots: Semaphore::new(2),
        }
    }
}

pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/documents", post(upload).merge(get_only(list)))
        .route(
            "/documents/{identifier}",
            get_only(get_document).merge(delete(delete_document)),
        )
        .route("/documents/{identifier}/original", get_only(original))
        .route("/internal/documents", get_only(internal_list))
        .route("/internal/documents/search", get_only(internal_search))
        .route(
            "/internal/documents/{identifier}/pages",
            get_only(internal_pages),
        )
        .route(
            "/internal/documents/{identifier}/pages/{page}/image",
            get_only(internal_page_image),
        )
}

fn respond(value: Value, status: StatusCode) -> Response {
    (status, [(header::CACHE_CONTROL, "no-store")], Json(value)).into_response()
}

fn not_found() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "Document not found")
}

fn internal<E>(_: E) -> ApiError {
    ApiError::internal()
}

// ---------------------------------------------------------------------------
// Configuration and validation helpers
// ---------------------------------------------------------------------------

/// `env_int(name, default, low, high)`: ASCII digits only, inclusive range,
/// otherwise 503 "Invalid NAME".
fn env_int(env: &EnvSource, name: &str, default: u64, low: u64, high: u64) -> Result<u64> {
    let Some(raw) = env(name) else {
        return Ok(default);
    };
    let invalid = || ApiError::new(StatusCode::SERVICE_UNAVAILABLE, &format!("Invalid {name}"));
    if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return Err(invalid());
    }
    let digits = raw.trim_start_matches('0');
    let value = if digits.len() > 19 {
        u64::MAX
    } else {
        digits.parse::<u64>().unwrap_or(0)
    };
    if (low..=high).contains(&value) {
        Ok(value)
    } else {
        Err(invalid())
    }
}

fn quota_bytes(env: &EnvSource) -> Result<u64> {
    env_int(
        env,
        "VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES",
        DEFAULT_QUOTA_BYTES,
        KIB.pow(2),
        KIB.pow(5),
    )
}

fn reserve_bytes(env: &EnvSource) -> Result<u64> {
    env_int(
        env,
        "VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES",
        DEFAULT_RESERVE_BYTES,
        0,
        KIB.pow(5),
    )
}

/// Python regex `[\x00-\x1f\x7f]`.
fn has_control(value: &str) -> bool {
    value.chars().any(|c| c <= '\u{1f}' || c == '\u{7f}')
}

/// `text_param(value, name, maximum, required)`.
fn text_param(
    value: Option<&str>,
    name: &str,
    maximum: usize,
    required: bool,
) -> Result<Option<String>> {
    let missing = || ApiError::unprocessable(&format!("Missing {name}"));
    let Some(value) = value else {
        return if required { Err(missing()) } else { Ok(None) };
    };
    let value = value.trim_matches(pycompat::py_isspace);
    if value.is_empty() {
        return if required { Err(missing()) } else { Ok(None) };
    }
    if pycompat::py_len(value) > maximum || has_control(value) {
        return Err(ApiError::unprocessable(&format!("Invalid {name}")));
    }
    Ok(Some(value.to_owned()))
}

/// `LANGUAGE.fullmatch`: `[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8}){0,6}`.
fn is_language_tag(value: &str) -> bool {
    let mut parts = value.split('-');
    let first = parts.next().unwrap_or_default();
    if !(2..=3).contains(&first.len()) || !first.bytes().all(|b| b.is_ascii_alphabetic()) {
        return false;
    }
    let rest: Vec<&str> = parts.collect();
    rest.len() <= 6
        && rest
            .iter()
            .all(|p| (1..=8).contains(&p.len()) && p.bytes().all(|b| b.is_ascii_alphanumeric()))
}

/// Python `str(uuid.UUID(value)) == value`.
fn is_canonical_uuid(value: &str) -> bool {
    pycompat::py_uuid(value).as_deref() == Some(value)
}

fn query_uuid(query: &Query, name: &str, errors: &mut Vec<Value>) -> Option<String> {
    let raw = query.last(name)?;
    match uuid::Uuid::parse_str(raw) {
        Ok(id) => Some(id.hyphenated().to_string()),
        Err(e) => {
            let error = e.to_string();
            errors.push(json!({
                "type": "uuid_parsing",
                "loc": ["query", name],
                "msg": format!("Input should be a valid UUID, {error}"),
                "input": raw,
                "ctx": {"error": error},
            }));
            None
        }
    }
}

fn missing(location: &str, name: &str) -> Value {
    json!({"type": "missing", "loc": [location, name], "msg": "Field required", "input": null})
}

fn int_error(location: &str, name: &str, input: &str) -> Value {
    json!({
        "type": "int_parsing",
        "loc": [location, name],
        "msg": "Input should be a valid integer, unable to parse string as an integer",
        "input": input,
    })
}

fn required_int(query: &Query, name: &str, errors: &mut Vec<Value>) -> i64 {
    match query.last(name) {
        None => {
            errors.push(missing("query", name));
            0
        }
        Some(raw) => pycompat::pydantic_int(raw).unwrap_or_else(|| {
            errors.push(int_error("query", name, raw));
            0
        }),
    }
}

// ---------------------------------------------------------------------------
// Storage
// ---------------------------------------------------------------------------

enum ReadError {
    NotFound,
    Invalid,
}

/// `read_json(path)`: `O_NOFOLLOW`, at most 64 KiB, a JSON object.
fn read_json(path: &Path) -> std::result::Result<Map<String, Value>, ReadError> {
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)
        .map_err(|e| {
            if e.kind() == io::ErrorKind::NotFound {
                ReadError::NotFound
            } else {
                ReadError::Invalid
            }
        })?;
    let mut raw = Vec::new();
    file.take(MAX_JSON_BYTES + 1)
        .read_to_end(&mut raw)
        .map_err(|_| ReadError::Invalid)?;
    if raw.len() as u64 > MAX_JSON_BYTES {
        return Err(ReadError::Invalid);
    }
    match pycompat::json_loads(&raw) {
        Some(Value::Object(map)) => Ok(map),
        _ => Err(ReadError::Invalid),
    }
}

/// `write_json_atomic`: `<path>.tmp` created exclusively (0600, no
/// symlinks), fsynced, then renamed over `path`.
fn write_json_atomic(path: &Path, data: &[u8]) -> io::Result<()> {
    let mut temporary = path.as_os_str().to_owned();
    temporary.push(".tmp");
    let temporary = PathBuf::from(temporary);
    files::remove_missing_ok(&temporary)?;
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&temporary)?;
    file.write_all(data)?;
    file.flush()?;
    file.sync_all()?;
    drop(file);
    fs::rename(&temporary, path)
}

/// `json.dumps(dict, ensure_ascii=False)` for an ordered list of entries
/// (Python's default `", "`/`": "` separators), so files written by either
/// backend are byte-identical.
fn py_dumps_ordered(entries: &[(&str, Value)]) -> Vec<u8> {
    let body: Vec<String> = entries
        .iter()
        .map(|(k, v)| format!("{}: {}", Value::from(*k), py_dumps(v)))
        .collect();
    format!("{{{}}}", body.join(", ")).into_bytes()
}

fn py_dumps(value: &Value) -> String {
    match value {
        Value::Array(items) => format!(
            "[{}]",
            items.iter().map(py_dumps).collect::<Vec<_>>().join(", ")
        ),
        Value::Object(map) => format!(
            "{{{}}}",
            map.iter()
                .map(|(k, v)| format!("{}: {}", Value::from(k.as_str()), py_dumps(v)))
                .collect::<Vec<_>>()
                .join(", ")
        ),
        other => other.to_string(),
    }
}

fn write_status(path: &Path, status: &Map<String, Value>) -> io::Result<()> {
    let entries: Vec<(&str, Value)> = status
        .iter()
        .map(|(k, v)| (k.as_str(), v.clone()))
        .collect();
    write_json_atomic(path, &py_dumps_ordered(&entries))
}

/// `time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())`.
fn now_iso() -> String {
    let secs = files::now() as i64;
    let days = secs.div_euclid(86400);
    let rem = secs.rem_euclid(86400);
    // Civil-from-days (Howard Hinnant).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = yoe + era * 400 + i64::from(month <= 2);
    format!(
        "{year:04}-{month:02}-{day:02}T{:02}:{:02}:{:02}Z",
        rem / 3600,
        rem % 3600 / 60,
        rem % 60
    )
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn is_dir(path: &Path) -> bool {
    fs::metadata(path).map(|m| m.is_dir()).unwrap_or(false)
}

/// `document_dir(identifier)`: an existing, non-symlink directory, else 404.
fn document_dir(root: &Path, identifier: &str) -> Result<PathBuf> {
    let directory = root.join(identifier);
    if files::is_symlink(&directory) || !is_dir(&directory) {
        return Err(not_found());
    }
    Ok(directory)
}

/// `type(value) is int and 0 <= value <= 10**6`.
fn count(status: &Map<String, Value>, key: &str) -> Option<i64> {
    status
        .get(key)
        .and_then(Value::as_i64)
        .filter(|v| (0..=1_000_000).contains(v))
}

/// `load_document(directory)`: metadata plus extraction status, or `None`.
pub fn load_document(directory: &Path) -> Option<Map<String, Value>> {
    let name = directory.file_name()?.to_str()?;
    let meta = read_json(&directory.join("meta.json")).ok()?;
    if meta.get("id").and_then(Value::as_str) != Some(name)
        || !pycompat::py_eq_one(meta.get("version"))
    {
        return None;
    }
    let status = match read_json(&directory.join("status.json")) {
        Ok(status) => status,
        Err(ReadError::NotFound) => {
            let mut status = Map::new();
            status.insert("status".into(), "queued".into());
            status
        }
        Err(ReadError::Invalid) => return None,
    };
    let state = status
        .get("status")
        .and_then(Value::as_str)
        .filter(|s| STATUSES.contains(s))
        .unwrap_or("failed");
    let mut reason = status.get("reason").filter(|r| r.is_string()).cloned();
    if state == "failed" && reason.is_none() {
        reason = Some("invalid_status".into());
    }
    let field = |key: &str| meta.get(key).cloned().unwrap_or(Value::Null);
    let mut document = Map::new();
    document.insert("id".into(), name.into());
    for key in [
        "title",
        "revision",
        "language",
        "garage_profile_id",
        "bytes",
        "sha256",
        "created_at",
    ] {
        document.insert(key.into(), field(key));
    }
    document.insert(
        "translations".into(),
        meta.get("translations")
            .cloned()
            .unwrap_or_else(|| json!([])),
    );
    document.insert("status".into(), state.into());
    document.insert(
        "reason".into(),
        if state == "failed" {
            reason.unwrap_or(Value::Null)
        } else {
            Value::Null
        },
    );
    document.insert("pages_total".into(), json!(count(&status, "pages_total")));
    document.insert(
        "pages_done".into(),
        json!(count(&status, "pages_done").unwrap_or(0)),
    );
    document.insert(
        "pages_needing_ocr".into(),
        json!(count(&status, "pages_needing_ocr").unwrap_or(0)),
    );
    Some(document)
}

fn text<'a>(document: &'a Map<String, Value>, key: &str) -> &'a str {
    document
        .get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
}

/// Sort key `(created_at or "", id)`; a non-string `created_at` sorts as ""
/// (Python fixed 2026-12-13: it raised `TypeError` there, a 500).
fn sort_key(document: &Map<String, Value>) -> (String, String) {
    (
        text(document, "created_at").to_owned(),
        text(document, "id").to_owned(),
    )
}

/// `all_documents()`: valid documents, newest first.
pub fn all_documents(root: &Path) -> io::Result<Vec<Map<String, Value>>> {
    if !is_dir(root) || files::is_symlink(root) {
        return Ok(Vec::new());
    }
    let mut results = Vec::new();
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        let Ok(name) = entry.file_name().into_string() else {
            continue;
        };
        let path = entry.path();
        if !is_canonical_uuid(&name) || files::is_symlink(&path) || !is_dir(&path) {
            continue;
        }
        if let Some(document) = load_document(&path) {
            results.push(document);
        }
    }
    results.sort_by_key(|d| std::cmp::Reverse(sort_key(d)));
    Ok(results)
}

/// `stored_bytes()`: regular files below the root, symlinks not followed.
pub fn stored_bytes(root: &Path) -> u64 {
    fn walk(directory: &Path, total: &mut u64) {
        let Ok(entries) = fs::read_dir(directory) else {
            return;
        };
        for entry in entries.flatten() {
            let Ok(kind) = entry.file_type() else {
                continue;
            };
            if kind.is_dir() {
                walk(&entry.path(), total);
            } else if kind.is_file() {
                if let Ok(meta) = entry.metadata() {
                    *total += meta.len();
                }
            }
        }
    }
    let mut total = 0;
    if is_dir(root) {
        walk(root, &mut total);
    }
    total
}

/// `ensure_root()`.
fn ensure_root(root: &Path) -> Result<()> {
    if let Some(parent) = root.parent().filter(|p| !p.as_os_str().is_empty()) {
        files::mkdir_p(parent, 0o700).map_err(internal)?;
    }
    match fs::DirBuilder::new().mode(0o700).create(root) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists && is_dir(root) => {}
        Err(_) => return Err(ApiError::internal()),
    }
    if files::is_symlink(root) || !is_dir(root) {
        return Err(ApiError::new(
            StatusCode::SERVICE_UNAVAILABLE,
            "Document storage unavailable",
        ));
    }
    Ok(())
}

fn absolute(path: &Path) -> PathBuf {
    std::path::absolute(path).unwrap_or_else(|_| path.to_path_buf())
}

// ---------------------------------------------------------------------------
// Extraction dispatcher
// ---------------------------------------------------------------------------

/// One background thread, one resource-limited worker child at a time. The
/// queue is the on-disk status of each document, so queued and interrupted
/// extractions resume after a restart.
pub struct Extractor {
    root: PathBuf,
    env: EnvSource,
    running: Mutex<bool>,
    wake: (Mutex<bool>, Condvar),
    current: Mutex<Option<(String, Arc<Mutex<Child>>)>>,
}

/// Python's extractor thread dies on an unhandled exception (an invalid
/// timeout or memory variable raises `HTTPException` there).
struct ThreadDied;

impl Extractor {
    fn new(root: PathBuf, env: EnvSource) -> Self {
        Self {
            root,
            env,
            running: Mutex::new(false),
            wake: (Mutex::new(false), Condvar::new()),
            current: Mutex::new(None),
        }
    }

    fn worker(&self) -> Option<(String, PathBuf)> {
        let script = (self.env)("VISIONCLAUDE_DOCUMENTS_WORKER").filter(|s| !s.is_empty())?;
        let python = (self.env)("VISIONCLAUDE_DOCUMENTS_PYTHON")
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "python3".into());
        Some((python, absolute(Path::new(&script))))
    }

    /// `ensure_started()`: (re)starts the thread and wakes it.
    pub fn ensure_started(self: &Arc<Self>) {
        if self.worker().is_none() {
            return;
        }
        {
            let mut running = self.running.lock().unwrap_or_else(|e| e.into_inner());
            if !*running {
                *running = true;
                let this = Arc::clone(self);
                let spawned = std::thread::Builder::new()
                    .name("document-extractor".into())
                    .spawn(move || this.run());
                if spawned.is_err() {
                    *running = false;
                }
            }
        }
        let (flag, condvar) = &self.wake;
        *flag.lock().unwrap_or_else(|e| e.into_inner()) = true;
        condvar.notify_all();
    }

    fn run(&self) {
        cleanup_orphans(&self.root, 3600.0);
        loop {
            {
                let (flag, condvar) = &self.wake;
                let guard = flag.lock().unwrap_or_else(|e| e.into_inner());
                let (mut guard, _) = condvar
                    .wait_timeout_while(guard, Duration::from_secs(60), |woken| !*woken)
                    .unwrap_or_else(|e| e.into_inner());
                *guard = false;
            }
            while let Some(identifier) = self.next_job() {
                if self.process(&identifier).is_err() {
                    *self.running.lock().unwrap_or_else(|e| e.into_inner()) = false;
                    return;
                }
            }
        }
    }

    fn next_job(&self) -> Option<String> {
        let mut pending: Vec<_> = all_documents(&self.root)
            .ok()?
            .into_iter()
            .filter(|d| matches!(text(d, "status"), "queued" | "extracting"))
            .collect();
        pending.sort_by_key(sort_key);
        pending.first().map(|d| text(d, "id").to_owned())
    }

    fn process(&self, identifier: &str) -> std::result::Result<(), ThreadDied> {
        let directory = self.root.join(identifier);
        let status_path = directory.join("status.json");
        let mut status = read_json(&status_path).unwrap_or_else(|_| {
            let mut status = Map::new();
            status.insert("status".into(), "queued".into());
            status.insert("pages_done".into(), 0.into());
            status.insert("attempts".into(), 0.into());
            status
        });
        let attempts = status
            .get("attempts")
            .filter(|v| v.is_i64() || v.is_u64())
            .and_then(Value::as_i64)
            .unwrap_or(0);
        if attempts >= MAX_ATTEMPTS {
            finish(&status_path, Some(status), "interrupted_repeatedly");
            return Ok(());
        }
        status.insert("attempts".into(), (attempts + 1).into());
        status.insert("status".into(), "extracting".into());
        status.insert("updated_at".into(), now_iso().into());
        if write_status(&status_path, &status).is_err() {
            return Ok(());
        }
        let env = &self.env;
        let timeout = env_int(
            env,
            "VISIONCLAUDE_DOCUMENTS_EXTRACT_SECONDS",
            3600,
            10,
            86400,
        )
        .map_err(|_| ThreadDied)?;
        let memory = env_int(
            env,
            "VISIONCLAUDE_DOCUMENTS_WORKER_MEMORY",
            1536 * KIB.pow(2),
            256 * KIB.pow(2),
            16 * KIB.pow(3),
        )
        .map_err(|_| ThreadDied)?;
        let Some((python, script)) = self.worker() else {
            return Ok(());
        };
        let child = Command::new(&python)
            .arg("-I")
            .arg(&script)
            .arg("extract")
            .arg(absolute(&directory))
            .env_clear()
            .env(
                "PATH",
                env("PATH").unwrap_or_else(|| "/usr/bin:/bin".into()),
            )
            .env("VC_WORKER_MEMORY_BYTES", memory.to_string())
            .env("VC_WORKER_CPU_SECONDS", timeout.to_string())
            .env("VC_WORKER_FILE_BYTES", KIB.pow(3).to_string())
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .current_dir("/")
            .spawn();
        let child = match child {
            Ok(child) => Arc::new(Mutex::new(child)),
            Err(_) => {
                finish(&status_path, None, "worker_error");
                return Ok(());
            }
        };
        *self.current.lock().unwrap_or_else(|e| e.into_inner()) =
            Some((identifier.to_owned(), Arc::clone(&child)));
        let deadline = Instant::now() + Duration::from_secs(timeout);
        let reason = loop {
            let polled = child.lock().unwrap_or_else(|e| e.into_inner()).try_wait();
            match polled {
                Ok(Some(code)) => match code.code() {
                    Some(0) | Some(3) => break None,
                    Some(_) => break Some("worker_error"),
                    None => break Some("resource_limit"),
                },
                Ok(None) if Instant::now() >= deadline => {
                    let mut child = child.lock().unwrap_or_else(|e| e.into_inner());
                    let _ = child.kill();
                    let _ = child.wait();
                    break Some("timeout");
                }
                Ok(None) => std::thread::sleep(Duration::from_millis(50)),
                Err(_) => break Some("worker_error"),
            }
        };
        *self.current.lock().unwrap_or_else(|e| e.into_inner()) = None;
        if let Some(reason) = reason {
            if is_dir(&directory) {
                finish(&status_path, None, reason);
            }
        }
        Ok(())
    }

    /// `cancel(identifier)`: kills the running worker of a deleted document.
    fn cancel(&self, identifier: &str) {
        let current = self
            .current
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        if let Some((id, child)) = current {
            if id == identifier {
                let mut child = child.lock().unwrap_or_else(|e| e.into_inner());
                let _ = child.kill();
                let deadline = Instant::now() + Duration::from_secs(10);
                while Instant::now() < deadline {
                    if !matches!(child.try_wait(), Ok(None)) {
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        }
    }
}

fn finish(status_path: &Path, status: Option<Map<String, Value>>, reason: &str) {
    let status = match status {
        Some(status) => status,
        None => match read_json(status_path) {
            Ok(status) => status,
            Err(_) => return,
        },
    };
    let mut status = status;
    status.insert("status".into(), "failed".into());
    status.insert("reason".into(), reason.into());
    status.insert("updated_at".into(), now_iso().into());
    let _ = write_status(status_path, &status);
}

/// `cleanup_orphans()`: interrupted deletions, and uploads older than an hour
/// that never received metadata.
fn cleanup_orphans(root: &Path, max_age: f64) {
    if !is_dir(root) || files::is_symlink(root) {
        return;
    }
    let Ok(entries) = fs::read_dir(root) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if files::is_symlink(&path) || !is_dir(&path) {
            continue;
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with(".deleting-") {
            let _ = fs::remove_dir_all(&path);
        } else if !path.join("meta.json").exists() {
            let Ok(meta) = fs::metadata(&path) else {
                continue;
            };
            if files::now() - files::mtime(&meta) > max_age && pycompat::py_uuid(&name).is_some() {
                let _ = fs::remove_dir_all(&path);
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Android-facing routes (media token)
// ---------------------------------------------------------------------------

/// Removes a partially created document unless the upload completed, also
/// when the request future is dropped (client disconnect).
struct UploadGuard {
    target: PathBuf,
    completed: bool,
}

impl Drop for UploadGuard {
    fn drop(&mut self) {
        if !self.completed {
            let _ = fs::remove_dir_all(&self.target);
        }
    }
}

fn header_text(headers: &HeaderMap, name: header::HeaderName) -> Option<String> {
    headers.get(name).map(|v| latin1(v.as_bytes()))
}

async fn upload(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    body: Body,
) -> Result<Response> {
    state.authorize(&headers)?;
    let docs = Arc::clone(&state.documents);
    let content_type = header_text(&headers, header::CONTENT_TYPE).unwrap_or_default();
    let essence = content_type.split(';').next().unwrap_or_default();
    if essence.trim_matches(pycompat::py_isspace).to_lowercase() != "application/pdf" {
        return Err(ApiError::new(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "PDF required",
        ));
    }
    let query = Query::parse(&uri);
    let title = text_param(query.last("title"), "title", 200, true)?;
    let revision = text_param(query.last("revision"), "revision", 64, false)?;
    let language = text_param(query.last("language"), "language", 35, false)?;
    if language.as_deref().is_some_and(|l| !is_language_tag(l)) {
        return Err(ApiError::unprocessable("Invalid language tag"));
    }
    let garage_profile_id = query.last("garage_profile_id").map(str::to_owned);
    if garage_profile_id
        .as_deref()
        .is_some_and(|g| !is_canonical_uuid(g))
    {
        return Err(ApiError::unprocessable("Invalid garage profile id"));
    }
    let declared = header_text(&headers, header::CONTENT_LENGTH)
        .filter(|d| !d.is_empty() && d.bytes().all(|b| b.is_ascii_digit()))
        .map(|d| d.parse::<u64>().unwrap_or(u64::MAX));
    let too_large = || ApiError::new(StatusCode::PAYLOAD_TOO_LARGE, "Document too large");
    if declared.is_some_and(|d| d > MAX_UPLOAD_BYTES) {
        return Err(too_large());
    }
    let Ok(_lock) = docs.upload_lock.try_lock() else {
        return Err(ApiError::new(
            StatusCode::TOO_MANY_REQUESTS,
            "Another upload is in progress",
        ));
    };
    let root = docs.root.clone();
    ensure_root(&root)?;
    let documents = all_documents(&root).map_err(internal)?;
    let insufficient = |message: &str| ApiError::new(StatusCode::INSUFFICIENT_STORAGE, message);
    if documents.len() >= MAX_DOCUMENTS {
        return Err(insufficient("Document count limit reached"));
    }
    let active = documents
        .iter()
        .filter(|d| matches!(text(d, "status"), "queued" | "extracting"))
        .count();
    if active >= MAX_ACTIVE_JOBS {
        return Err(ApiError::new(
            StatusCode::TOO_MANY_REQUESTS,
            "Too many documents waiting for extraction",
        ));
    }
    let quota = quota_bytes(&docs.env)?;
    let reserve = reserve_bytes(&docs.env)?;
    let used = stored_bytes(&root);
    let expected = declared.unwrap_or(0);
    if used.saturating_add(expected) > quota {
        return Err(insufficient("Document storage quota exceeded"));
    }
    let free = |dir: &Path| files::disk_usage(dir).map(|d| d.free).map_err(internal);
    if free(&root)? < reserve.saturating_add(expected) {
        return Err(insufficient("Insufficient storage"));
    }
    let identifier = uuid::Uuid::new_v4().hyphenated().to_string();
    let target = root.join(&identifier);
    fs::DirBuilder::new()
        .mode(0o700)
        .create(&target)
        .map_err(internal)?;
    let mut guard = UploadGuard {
        target: target.clone(),
        completed: false,
    };
    let partial = target.join("original.pdf.partial");
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&partial)
        .map_err(internal)?;
    let mut digest = Sha256::new();
    let mut received: u64 = 0;
    let mut head: Vec<u8> = Vec::new();
    let not_pdf = || ApiError::new(StatusCode::UNSUPPORTED_MEDIA_TYPE, "Not a PDF");
    let mut body = body;
    while let Some(frame) = body.frame().await {
        let frame = frame.map_err(|_| {
            ApiError::new(
                StatusCode::BAD_REQUEST,
                "There was an error parsing the body",
            )
        })?;
        let Ok(chunk) = frame.into_data() else {
            continue;
        };
        if chunk.is_empty() {
            continue;
        }
        let length = chunk.len() as u64;
        received += length;
        if received > MAX_UPLOAD_BYTES {
            return Err(too_large());
        }
        if used + received > quota {
            return Err(insufficient("Document storage quota exceeded"));
        }
        if head.len() < 5 {
            let take = (5 - head.len()).min(chunk.len());
            head.extend_from_slice(&chunk[..take]);
            if head.len() >= 5 && head != b"%PDF-" {
                return Err(not_pdf());
            }
        }
        file.write_all(&chunk).map_err(internal)?;
        digest.update(&chunk);
        if received % CHECK_EVERY < length && free(&root)? < reserve {
            return Err(insufficient("Insufficient storage"));
        }
    }
    if head != b"%PDF-" {
        return Err(not_pdf());
    }
    file.flush().map_err(internal)?;
    file.sync_all().map_err(internal)?;
    drop(file);
    fs::rename(&partial, target.join("original.pdf")).map_err(internal)?;
    let meta = py_dumps_ordered(&[
        ("version", json!(1)),
        ("id", json!(identifier)),
        ("title", json!(title)),
        ("revision", json!(revision)),
        ("language", json!(language)),
        ("garage_profile_id", json!(garage_profile_id)),
        ("bytes", json!(received)),
        ("sha256", json!(hex(&digest.finalize()))),
        ("created_at", json!(now_iso())),
        ("translations", json!([])),
    ]);
    let status = py_dumps_ordered(&[
        ("status", json!("queued")),
        ("reason", Value::Null),
        ("pages_total", Value::Null),
        ("pages_done", json!(0)),
        ("pages_needing_ocr", json!(0)),
        ("attempts", json!(0)),
        ("updated_at", json!(now_iso())),
    ]);
    write_json_atomic(&target.join("status.json"), &status).map_err(internal)?;
    write_json_atomic(&target.join("meta.json"), &meta).map_err(internal)?;
    guard.completed = true;
    drop(_lock);
    docs.extractor.ensure_started();
    let document = load_document(&target).map_or(Value::Null, Value::Object);
    Ok(respond(document, StatusCode::CREATED))
}

fn filter_by_garage(
    documents: Vec<Map<String, Value>>,
    garage: Option<String>,
) -> Vec<Map<String, Value>> {
    match garage {
        None => documents,
        Some(id) => documents
            .into_iter()
            .filter(|d| d.get("garage_profile_id").and_then(Value::as_str) == Some(id.as_str()))
            .collect(),
    }
}

async fn list(State(state): State<AppState>, headers: HeaderMap, uri: Uri) -> Result<Response> {
    state.authorize(&headers)?;
    let garage = garage_filter(&uri)?;
    let docs = Arc::clone(&state.documents);
    blocking(move || {
        docs.extractor.ensure_started();
        let documents = filter_by_garage(all_documents(&docs.root).map_err(internal)?, garage);
        let quota = quota_bytes(&docs.env)?;
        Ok(respond(
            json!({"documents": documents, "quota_bytes": quota, "used_bytes": stored_bytes(&docs.root)}),
            StatusCode::OK,
        ))
    })
    .await
}

async fn get_document(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let identifier = path_uuid(&raw)?;
    let root = state.documents.root.clone();
    blocking(move || {
        let document = load_document(&document_dir(&root, &identifier)?).ok_or_else(not_found)?;
        Ok(respond(Value::Object(document), StatusCode::OK))
    })
    .await
}

async fn original(
    State(state): State<AppState>,
    headers: HeaderMap,
    UrlPath(raw): UrlPath<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let identifier = path_uuid(&raw)?;
    let root = state.documents.root.clone();
    let target = blocking(move || {
        let directory = document_dir(&root, &identifier)?;
        let target = directory.join("original.pdf");
        if load_document(&directory).is_none()
            || files::is_symlink(&target)
            || !files::is_file(&target)
        {
            return Err(not_found());
        }
        Ok(target)
    })
    .await?;
    Ok(files::file_response(&target, "application/pdf", &headers).await)
}

async fn delete_document(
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
    let docs = Arc::clone(&state.documents);
    blocking(move || {
        let directory = document_dir(&docs.root, &identifier)?;
        let _lock = docs.storage_lock.lock().unwrap_or_else(|e| e.into_inner());
        let trash = docs.root.join(format!(".deleting-{identifier}"));
        fs::rename(&directory, &trash).map_err(|_| not_found())?;
        docs.extractor.cancel(&identifier);
        let _ = fs::remove_dir_all(&trash);
        Ok(respond(json!({"deleted": true}), StatusCode::OK))
    })
    .await
}

// ---------------------------------------------------------------------------
// Channel-facing routes (channel token, loopback only, read-only)
// ---------------------------------------------------------------------------

const PROXY_HEADERS: [&str; 4] = [
    "forwarded",
    "x-forwarded-for",
    "x-real-ip",
    "x-forwarded-host",
];

/// `channel_auth`: channel token (503 when shorter than 32 characters, 401
/// when wrong), then a `127.0.0.1`/`::1` peer and no proxy headers (403).
fn channel_auth(state: &AppState, request: &Request) -> Result<()> {
    let token = (state.documents.env)("VISIONCLAUDE_CHANNEL_TOKEN").unwrap_or_default();
    if pycompat::py_len(&token) < 32 {
        return Err(ApiError::new(
            StatusCode::SERVICE_UNAVAILABLE,
            "Channel token not configured",
        ));
    }
    // Starlette decodes the header as Latin-1; Python compares UTF-8 bytes.
    let supplied = request
        .headers()
        .get(header::AUTHORIZATION)
        .map(|v| latin1(v.as_bytes()))
        .unwrap_or_default();
    let expected = format!("Bearer {token}");
    if !bool::from(supplied.as_bytes().ct_eq(expected.as_bytes())) {
        return Err(ApiError::unauthorized());
    }
    let loopback = request
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .is_some_and(|ConnectInfo(peer)| {
            matches!(peer.ip(), IpAddr::V4(ip) if ip == Ipv4Addr::LOCALHOST)
                || matches!(peer.ip(), IpAddr::V6(ip) if ip == Ipv6Addr::LOCALHOST)
        });
    if !loopback
        || PROXY_HEADERS
            .iter()
            .any(|h| request.headers().contains_key(*h))
    {
        return Err(ApiError::new(StatusCode::FORBIDDEN, "Loopback only"));
    }
    Ok(())
}

fn citation(document: &Map<String, Value>) -> Map<String, Value> {
    ["id", "title", "revision", "language", "garage_profile_id"]
        .iter()
        .map(|k| {
            (
                k.to_string(),
                document.get(*k).cloned().unwrap_or(Value::Null),
            )
        })
        .collect()
}

fn ready_document(root: &Path, identifier: &str) -> Result<(PathBuf, Map<String, Value>)> {
    let directory = document_dir(root, identifier)?;
    let document = load_document(&directory).ok_or_else(not_found)?;
    Ok((directory, document))
}

enum IndexError {
    Missing,
    Sqlite,
}

/// `open_index(directory)`: read-only connection with a 2 s busy timeout.
fn open_index(directory: &Path) -> std::result::Result<rusqlite::Connection, IndexError> {
    let path = directory.join("text.sqlite");
    if files::is_symlink(&path) || !files::is_file(&path) {
        return Err(IndexError::Missing);
    }
    let connection = rusqlite::Connection::open_with_flags(
        &path,
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY | rusqlite::OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .map_err(|_| IndexError::Sqlite)?;
    connection
        .busy_timeout(Duration::from_secs(2))
        .map_err(|_| IndexError::Sqlite)?;
    Ok(connection)
}

fn not_extracted() -> ApiError {
    ApiError::new(StatusCode::CONFLICT, "Document text not extracted yet")
}

/// `fts_query(query)`: up to 20 whitespace-separated terms, each quoted.
fn fts_query(query: &str) -> String {
    query
        .split(pycompat::py_isspace)
        .filter(|t| !t.is_empty())
        .take(20)
        .map(|t| format!("\"{}\"", t.replace('"', "\"\"")))
        .collect::<Vec<_>>()
        .join(" ")
}

fn garage_filter(uri: &Uri) -> Result<Option<String>> {
    let mut errors = Vec::new();
    let garage = query_uuid(&Query::parse(uri), "garage_profile_id", &mut errors);
    check(errors)?;
    Ok(garage)
}

async fn internal_list(State(state): State<AppState>, request: Request) -> Result<Response> {
    channel_auth(&state, &request)?;
    let garage = garage_filter(request.uri())?;
    let root = state.documents.root.clone();
    blocking(move || {
        let documents = filter_by_garage(all_documents(&root).map_err(internal)?, garage);
        let rows: Vec<Value> = documents
            .iter()
            .map(|d| {
                let mut row = citation(d);
                for key in [
                    "status",
                    "reason",
                    "pages_total",
                    "pages_done",
                    "pages_needing_ocr",
                ] {
                    row.insert(key.into(), d.get(key).cloned().unwrap_or(Value::Null));
                }
                Value::Object(row)
            })
            .collect();
        Ok(respond(json!({ "documents": rows }), StatusCode::OK))
    })
    .await
}

async fn internal_search(State(state): State<AppState>, request: Request) -> Result<Response> {
    channel_auth(&state, &request)?;
    let query = Query::parse(request.uri());
    let mut errors = Vec::new();
    let text_query = query.last("query").map(str::to_owned);
    if text_query.is_none() {
        errors.push(missing("query", "query"));
    }
    let document_id = query_uuid(&query, "document_id", &mut errors);
    let limit = query.int("limit", 10, &mut errors);
    check(errors)?;
    let text_query = text_query.unwrap_or_default();
    if !(1..=MAX_SEARCH_LIMIT).contains(&limit) {
        return Err(ApiError::unprocessable("Invalid limit"));
    }
    if pycompat::py_is_blank(&text_query)
        || pycompat::py_len(&text_query) > 200
        || has_control(&text_query)
    {
        return Err(ApiError::unprocessable("Invalid query"));
    }
    let matcher = fts_query(&text_query);
    if matcher.is_empty() {
        return Err(ApiError::unprocessable("Empty query"));
    }
    let root = state.documents.root.clone();
    blocking(move || {
        let candidates = match document_id {
            Some(id) => vec![ready_document(&root, &id)?.1],
            None => all_documents(&root).map_err(internal)?,
        };
        let mut results: Vec<(f64, Value)> = Vec::new();
        let mut searched = 0;
        for document in &candidates {
            if !matches!(text(document, "status"), "ready" | "extracting") {
                continue;
            }
            let Ok(connection) = open_index(&root.join(text(document, "id"))) else {
                continue;
            };
            let rows = search_rows(&connection, &matcher, limit);
            let Ok(rows) = rows else {
                continue;
            };
            searched += 1;
            for (page, score, snippet) in rows {
                let mut row = citation(document);
                row.insert("page".into(), page);
                row.insert(
                    "snippet".into(),
                    snippet.chars().take(600).collect::<String>().into(),
                );
                results.push((score, Value::Object(row)));
            }
        }
        results.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));
        let results: Vec<Value> = results
            .into_iter()
            .take(limit as usize)
            .map(|(_, r)| r)
            .collect();
        Ok(respond(
            json!({"results": results, "documents_searched": searched}),
            StatusCode::OK,
        ))
    })
    .await
}

fn search_rows(
    connection: &rusqlite::Connection,
    matcher: &str,
    limit: i64,
) -> rusqlite::Result<Vec<(Value, f64, String)>> {
    let mut statement = connection.prepare(
        "SELECT rowid, bm25(pages_fts), snippet(pages_fts, 0, '[', ']', ' … ', 24) \
         FROM pages_fts WHERE pages_fts MATCH ? ORDER BY bm25(pages_fts) LIMIT ?",
    )?;
    let rows = statement.query_map(rusqlite::params![matcher, limit], |row| {
        Ok((
            sql_value(row.get_ref(0)?)?,
            row.get::<_, f64>(1)?,
            row.get::<_, String>(2)?,
        ))
    })?;
    rows.collect()
}

/// A SQLite value as Python's `sqlite3` returns it, then as JSON (a BLOB is
/// not JSON-serializable: 500 in Python).
fn sql_value(value: rusqlite::types::ValueRef<'_>) -> rusqlite::Result<Value> {
    use rusqlite::types::ValueRef;
    Ok(match value {
        ValueRef::Null => Value::Null,
        ValueRef::Integer(i) => json!(i),
        ValueRef::Real(f) => json!(f),
        ValueRef::Text(t) => Value::String(
            std::str::from_utf8(t)
                .map_err(|e| rusqlite::Error::Utf8Error(0, e))?
                .to_owned(),
        ),
        ValueRef::Blob(_) => {
            return Err(rusqlite::Error::InvalidColumnType(
                0,
                "blob".into(),
                rusqlite::types::Type::Blob,
            ))
        }
    })
}

/// Python truthiness of a SQLite value (`bool(value)`).
fn truthy(value: &Value) -> bool {
    match value {
        Value::Null => false,
        Value::Number(n) => n.as_f64() != Some(0.0),
        Value::String(s) => !s.is_empty(),
        _ => true,
    }
}

async fn internal_pages(
    State(state): State<AppState>,
    UrlPath(raw): UrlPath<String>,
    request: Request,
) -> Result<Response> {
    route_segment(&raw)?;
    channel_auth(&state, &request)?;
    let query = Query::parse(request.uri());
    let mut errors = Vec::new();
    let identifier = path_uuid_into(&raw, &mut errors);
    let start = required_int(&query, "start", &mut errors);
    let end = required_int(&query, "end", &mut errors);
    check(errors)?;
    if !(1 <= start && start <= end) || end - start + 1 > MAX_READ_SPAN {
        return Err(ApiError::unprocessable("Invalid page range"));
    }
    let root = state.documents.root.clone();
    blocking(move || {
        let (directory, document) = ready_document(&root, &identifier)?;
        if let Some(total) = document.get("pages_total").and_then(Value::as_i64) {
            if start > total {
                return Err(ApiError::unprocessable("Page outside document"));
            }
        }
        let connection = match open_index(&directory) {
            Ok(connection) => connection,
            Err(IndexError::Missing) => return Err(not_extracted()),
            Err(IndexError::Sqlite) => return Err(ApiError::internal()),
        };
        let unavailable = |_| {
            ApiError::new(
                StatusCode::SERVICE_UNAVAILABLE,
                "Document index unavailable",
            )
        };
        let pages = page_rows(&connection, start, end).map_err(unavailable)?;
        Ok(respond(
            json!({
                "document": citation(&document),
                "pages_total": document.get("pages_total"),
                "status": document.get("status"),
                "pages": pages,
            }),
            StatusCode::OK,
        ))
    })
    .await
}

fn page_rows(
    connection: &rusqlite::Connection,
    start: i64,
    end: i64,
) -> rusqlite::Result<Vec<Value>> {
    let mut statement = connection.prepare(
        "SELECT page, chars, needs_ocr, truncated, text FROM pages \
         WHERE page BETWEEN ? AND ? ORDER BY page",
    )?;
    let rows = statement.query_map(rusqlite::params![start, end], |row| {
        let mut values = Vec::with_capacity(5);
        for i in 0..5 {
            values.push(sql_value(row.get_ref(i)?)?);
        }
        Ok(json!({
            "page": values[0],
            "chars": values[1],
            "needs_ocr": truthy(&values[2]),
            "truncated": truthy(&values[3]),
            "text": values[4],
        }))
    })?;
    rows.collect()
}

async fn internal_page_image(
    State(state): State<AppState>,
    UrlPath((raw, raw_page)): UrlPath<(String, String)>,
    request: Request,
) -> Result<Response> {
    route_segment(&raw)?;
    route_segment(&raw_page)?;
    channel_auth(&state, &request)?;
    let query = Query::parse(request.uri());
    let mut errors = Vec::new();
    let identifier = path_uuid_into(&raw, &mut errors);
    let page = pycompat::pydantic_int(&raw_page).unwrap_or_else(|| {
        errors.push(int_error("path", "page", &raw_page));
        0
    });
    let max_edge = query.int("max_edge", RENDER_DEFAULT_EDGE, &mut errors);
    check(errors)?;
    if !(256..=2000).contains(&max_edge) || !(1..=5000).contains(&page) {
        return Err(ApiError::unprocessable("Invalid page image request"));
    }
    let docs = Arc::clone(&state.documents);
    let root = docs.root.clone();
    let (directory, document) = blocking(move || ready_document(&root, &identifier)).await?;
    let total = document.get("pages_total").and_then(Value::as_i64);
    let total = match total {
        Some(total) if matches!(text(&document, "status"), "ready" | "extracting") => total,
        _ => {
            return Err(ApiError::new(
                StatusCode::CONFLICT,
                "Document not available for rendering",
            ))
        }
    };
    if page > total {
        return Err(ApiError::unprocessable("Page outside document"));
    }
    let Ok(_slot) = docs.render_slots.try_acquire() else {
        return Err(ApiError::new(
            StatusCode::TOO_MANY_REQUESTS,
            "Renderer busy",
        ));
    };
    let failed = || ApiError::unprocessable("Page could not be rendered");
    let worker = docs.extractor.worker().ok_or_else(failed)?;
    let data = render(&docs.env, worker, &directory, page, max_edge)
        .await
        .ok_or_else(failed)?;
    if data.is_empty() || data.len() > MAX_IMAGE_BYTES || !data.starts_with(b"\xff\xd8") {
        return Err(failed());
    }
    let mut response = data.into_response();
    let headers = response.headers_mut();
    headers.insert(header::CONTENT_TYPE, HeaderValue::from_static("image/jpeg"));
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    Ok(response)
}

/// Runs `documents_worker.py render` with Python's limits (1 GiB memory,
/// 30 s CPU, 4 MiB files, 45 s wall time). `None` on spawn failure,
/// timeout or a nonzero exit. Output beyond 1 MiB + 1 byte is not read (it
/// is refused anyway).
async fn render(
    env: &EnvSource,
    (python, script): (String, PathBuf),
    directory: &Path,
    page: i64,
    max_edge: i64,
) -> Option<Vec<u8>> {
    let mut child = tokio::process::Command::new(python)
        .arg("-I")
        .arg(script)
        .arg("render")
        .arg(absolute(directory))
        .arg(page.to_string())
        .arg(max_edge.to_string())
        .env_clear()
        .env(
            "PATH",
            env("PATH").unwrap_or_else(|| "/usr/bin:/bin".into()),
        )
        .env("VC_WORKER_MEMORY_BYTES", KIB.pow(3).to_string())
        .env("VC_WORKER_CPU_SECONDS", "30")
        .env("VC_WORKER_FILE_BYTES", (4 * KIB.pow(2)).to_string())
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .current_dir("/")
        .kill_on_drop(true)
        .spawn()
        .ok()?;
    let mut stdout = child.stdout.take()?;
    let outcome = tokio::time::timeout(RENDER_TIMEOUT, async {
        let mut data = Vec::new();
        (&mut stdout)
            .take(MAX_IMAGE_BYTES as u64 + 1)
            .read_to_end(&mut data)
            .await?;
        if data.len() > MAX_IMAGE_BYTES {
            let _ = child.start_kill();
        }
        drop(stdout);
        let status = child.wait().await?;
        Ok::<_, io::Error>((data, status))
    })
    .await;
    match outcome {
        Ok(Ok((data, status))) if status.success() => Some(data),
        _ => None,
    }
}

#[cfg(test)]
#[path = "documents_tests.rs"]
mod tests;
