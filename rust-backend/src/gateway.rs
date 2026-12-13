//! `/claude/*` gateway routes, ported from `media/app.py` with the same status
//! codes, JSON shapes, limits and `Cache-Control` headers.

use crate::channel::ChannelClient;
use crate::error::ApiError;
use crate::pycompat::{self, as_bool, py_eq_one};
use crate::vision;
use crate::AppState;
use axum::body::{Body, Bytes};
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, Method, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use http_body_util::{BodyExt, LengthLimitError, Limited};
use serde_json::{json, Map, Value};

pub const MAX_MESSAGE_BODY: usize = 32768;
pub const MAX_MESSAGE_UTF16: usize = 8000;
pub const MAX_VISION_BODY: usize = 1_048_576;
pub const MAX_PROMPT_CHARS: usize = 1000;
pub const MAX_REPLY_CHARS: usize = 16000;
pub const DEFAULT_PROMPT: &str = "Describe what I am looking at.";
const MAX_BUDGET_VALUE: i64 = 100_000;

type Result<T> = std::result::Result<T, ApiError>;

pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/claude/status", get(status))
        .route("/claude/messages", post(messages))
        .route("/claude/vision", post(vision_route))
        .route("/claude/replies/{identifier}", get(reply))
        .route("/claude/replies/{identifier}/ack", post(ack))
        .route("/claude/sessions", get(sessions))
        .route("/claude/active-session", get(active_session))
        .route("/claude/usage", get(usage))
}

pub(crate) fn no_store(value: Value) -> Response {
    ([(header::CACHE_CONTROL, "no-store")], Json(value)).into_response()
}

/// Starlette's `{identifier}` never matches an empty segment: such paths are
/// unrouted (404, before authentication) rather than invalid UUIDs. Starlette
/// also routes on the percent-decoded path, so a segment holding an encoded
/// `/` (`%2F`) spans two segments there and matches no route either.
pub(crate) fn route_segment(raw: &str) -> Result<()> {
    if raw.is_empty() || raw.contains('/') {
        Err(ApiError::new(StatusCode::NOT_FOUND, "Not Found"))
    } else {
        Ok(())
    }
}

pub(crate) fn path_uuid(raw: &str) -> Result<String> {
    uuid::Uuid::parse_str(raw)
        .map(|id| id.hyphenated().to_string())
        .map_err(|e| ApiError::invalid_path_uuid(raw, &e))
}

/// Python `str(uuid.UUID(result["id"]))`, else 502.
fn channel_identifier(result: &Map<String, Value>) -> Result<Value> {
    result
        .get("id")
        .and_then(Value::as_str)
        .and_then(pycompat::py_uuid)
        .map(|id| json!({ "id": id }))
        .ok_or_else(|| ApiError::bad_gateway("Invalid channel identifier"))
}

/// Starlette decodes header values as Latin-1.
pub(crate) fn latin1(bytes: &[u8]) -> String {
    bytes.iter().map(|&b| char::from(b)).collect()
}

pub(crate) async fn read_body(body: Body, limit: usize, too_large: &str) -> Result<Bytes> {
    match Limited::new(body, limit).collect().await {
        Ok(collected) => Ok(collected.to_bytes()),
        Err(e) if e.downcast_ref::<LengthLimitError>().is_some() => {
            Err(ApiError::new(StatusCode::PAYLOAD_TOO_LARGE, too_large))
        }
        Err(_) => Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "There was an error parsing the body",
        )),
    }
}

fn channel(state: &AppState) -> &ChannelClient {
    &state.channel
}

async fn status(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let available = channel(&state).available().await;
    Ok(
        Json(json!({"channel_available": available, "account_status": "unverified"}))
            .into_response(),
    )
}

async fn messages(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Body,
) -> Result<Response> {
    state.authorize(&headers)?;
    let body = read_body(body, MAX_MESSAGE_BODY, "Message too large").await?;
    let text = pycompat::json_loads(&body)
        .and_then(|data| match data {
            Value::Object(mut map) => match map.remove("text") {
                Some(Value::String(text)) => Some(text),
                _ => None,
            },
            _ => None,
        })
        .filter(|t| !pycompat::py_is_blank(t) && t.encode_utf16().count() <= MAX_MESSAGE_UTF16)
        .ok_or_else(|| ApiError::unprocessable("Invalid message"))?;
    let payload = serde_json::to_vec(&json!({ "text": text })).expect("serializable");
    let result = channel(&state)
        .request("/message", Method::POST, Some(payload))
        .await?;
    let id = channel_identifier(&result)?;
    Ok((StatusCode::ACCEPTED, Json(id)).into_response())
}

async fn vision_route(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    body: Body,
) -> Result<Response> {
    state.authorize(&headers)?;
    let content_type = headers
        .get(header::CONTENT_TYPE)
        .map(|v| latin1(v.as_bytes()))
        .unwrap_or_default();
    if content_type.split(';').next() != Some("image/jpeg") {
        return Err(ApiError::new(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "JPEG required",
        ));
    }
    // Starlette keeps the last value of a repeated query parameter.
    let prompt = form_urlencoded::parse(uri.query().unwrap_or("").as_bytes())
        .filter(|(k, _)| k == "text")
        .last()
        .map(|(_, v)| v.into_owned())
        .unwrap_or_else(|| DEFAULT_PROMPT.to_owned());
    if pycompat::py_is_blank(&prompt) || pycompat::py_len(&prompt) > MAX_PROMPT_CHARS {
        return Err(ApiError::unprocessable("Invalid visual question"));
    }
    let body = read_body(body, MAX_VISION_BODY, "Image too large").await?;
    let encoded = tokio::task::spawn_blocking(move || vision::normalize(&body))
        .await
        .ok()
        .flatten()
        .ok_or_else(|| ApiError::unprocessable("Invalid JPEG"))?;
    let payload = serde_json::to_vec(&json!({
        "text": prompt,
        "image": vision::base64(&encoded),
    }))
    .expect("serializable");
    let result = channel(&state)
        .request("/message", Method::POST, Some(payload))
        .await?;
    let id = channel_identifier(&result)?;
    Ok((StatusCode::ACCEPTED, Json(id)).into_response())
}

async fn reply(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(identifier): Path<String>,
) -> Result<Response> {
    route_segment(&identifier)?;
    state.authorize(&headers)?;
    let identifier = path_uuid(&identifier)?;
    let result = channel(&state)
        .request(&format!("/reply/{identifier}"), Method::GET, None)
        .await?;
    let status = result.get("status").and_then(Value::as_str);
    let data = match (status, result.get("text")) {
        (Some("pending"), _) => json!({"status": "pending"}),
        (Some("completed"), Some(Value::String(text)))
            if pycompat::py_len(text) <= MAX_REPLY_CHARS =>
        {
            json!({"status": "completed", "text": text})
        }
        _ => return Err(ApiError::bad_gateway("Invalid channel reply")),
    };
    Ok(no_store(data))
}

async fn ack(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(identifier): Path<String>,
) -> Result<Response> {
    route_segment(&identifier)?;
    state.authorize(&headers)?;
    let identifier = path_uuid(&identifier)?;
    let result = channel(&state)
        .request(
            &format!("/ack/{identifier}"),
            Method::POST,
            Some(b"{}".to_vec()),
        )
        .await?;
    if result.get("acknowledged") != Some(&Value::Bool(true)) {
        return Err(ApiError::bad_gateway("Invalid acknowledgement"));
    }
    Ok(no_store(json!({"acknowledged": true})))
}

/// `re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name)`
fn valid_session_name(name: &str) -> bool {
    (1..=64).contains(&name.len())
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

async fn sessions(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let result = channel(&state)
        .request("/sessions", Method::GET, None)
        .await?;
    let names: Vec<&str> = match result.get("sessions") {
        Some(Value::Array(items)) if items.len() <= 1000 => items
            .iter()
            .map(|v| v.as_str().filter(|n| valid_session_name(n)))
            .collect::<Option<Vec<_>>>()
            .ok_or_else(|| ApiError::bad_gateway("Invalid conversation catalog"))?,
        _ => return Err(ApiError::bad_gateway("Invalid conversation catalog")),
    };
    let unique: std::collections::HashSet<&str> = names.iter().copied().collect();
    if unique.len() != names.len() {
        return Err(ApiError::bad_gateway("Duplicate conversation names"));
    }
    Ok(no_store(json!({ "sessions": names })))
}

fn is_channel_health(result: &Map<String, Value>) -> bool {
    result.get("service").and_then(Value::as_str) == Some("visionclaude-channel")
        && py_eq_one(result.get("version"))
}

async fn active_session(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let result = channel(&state)
        .request("/health", Method::GET, None)
        .await?;
    if !is_channel_health(&result) {
        return Err(ApiError::bad_gateway("Invalid channel health"));
    }
    let invalid = || ApiError::bad_gateway("Invalid active session");
    let ready = as_bool(result.get("mcp_initialized")).ok_or_else(invalid)?;
    let name = match result.get("active_session") {
        None | Some(Value::Null) => Value::Null,
        Some(Value::String(name)) if ready && valid_session_name(name) => {
            Value::String(name.clone())
        }
        Some(_) => return Err(invalid()),
    };
    Ok(no_store(json!({"ready": ready, "active_session": name})))
}

const USAGE_UNAVAILABLE: &str = "Usage protection status unavailable";
const SUSPENSION_REASONS: [&str; 3] = ["operator", "provider_exhausted", "invalid_state"];
const BUDGET_WINDOWS: [(&str, i64); 3] = [("minute", 60), ("hour", 3600), ("day", 86400)];

/// JSON integer within `min..=max` (booleans and floats are rejected).
fn bounded_int(value: Option<&Value>, min: i64, max: i64) -> Option<i64> {
    value
        .and_then(Value::as_i64)
        .filter(|n| (min..=max).contains(n))
}

/// Validated copy of the channel's `local_budget` (Batch 2 contract).
fn validate_local_budget(value: &Value) -> Option<Value> {
    let budget = value.as_object()?;
    let persistent = budget.get("persistent")?.as_bool()?;
    let windows = budget.get("windows")?.as_array()?;
    if windows.len() != BUDGET_WINDOWS.len() {
        return None;
    }
    let mut copied = Vec::with_capacity(windows.len());
    for (window, (name, seconds)) in windows.iter().zip(BUDGET_WINDOWS) {
        let window = window.as_object()?;
        if window.get("window")?.as_str()? != name
            || bounded_int(window.get("seconds"), seconds, seconds).is_none()
        {
            return None;
        }
        let requests = bounded_int(window.get("requests"), 0, MAX_BUDGET_VALUE)?;
        let request_limit = bounded_int(window.get("request_limit"), 1, MAX_BUDGET_VALUE)?;
        let images = bounded_int(window.get("images"), 0, MAX_BUDGET_VALUE)?;
        let image_limit = bounded_int(window.get("image_limit"), 0, request_limit)?;
        copied.push(json!({
            "window": name,
            "seconds": seconds,
            "requests": requests,
            "request_limit": request_limit,
            "images": images,
            "image_limit": image_limit,
        }));
    }
    Some(json!({"persistent": persistent, "windows": copied}))
}

/// Builds the `/claude/usage` body from the channel health, or `None` (502).
pub fn usage_from_health(result: &Map<String, Value>) -> Option<Value> {
    if !is_channel_health(result) {
        return None;
    }
    let suspended = as_bool(result.get("usage_suspended"))?;
    let reason = match result.get("usage_suspension_reason") {
        // Legacy channel: no reason reported, no consistency check.
        None => Value::Null,
        Some(Value::Null) if !suspended => Value::Null,
        Some(Value::String(r)) if suspended && SUSPENSION_REASONS.contains(&r.as_str()) => {
            Value::String(r.clone())
        }
        Some(_) => return None,
    };
    let reset_at = match result.get("usage_suspension_reset_at") {
        None | Some(Value::Null) => Value::Null,
        Some(Value::String(s))
            if pycompat::py_len(s) <= 64 && reason.as_str() == Some("provider_exhausted") =>
        {
            Value::String(s.clone())
        }
        Some(_) => return None,
    };
    let local_budget = match result.get("local_budget") {
        None => Value::Null,
        Some(value) => validate_local_budget(value)?,
    };
    Some(json!({
        "suspended": suspended,
        "suspension_reason": reason,
        "suspension_reset_at": reset_at,
        "billing_verified": false,
        "remaining_percent": null,
        "reset_at": null,
        "local_budget": local_budget,
    }))
}

async fn usage(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let result = channel(&state)
        .request("/health", Method::GET, None)
        .await?;
    let body =
        usage_from_health(&result).ok_or_else(|| ApiError::bad_gateway(USAGE_UNAVAILABLE))?;
    Ok(no_store(body))
}
