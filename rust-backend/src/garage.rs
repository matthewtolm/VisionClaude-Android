//! Garage (`/garage`) and Visual Part Finder (`/parts`) gateway routes,
//! ported from `media/app.py` (`garage_*`) and `media/parts_routes.py` with
//! the same status codes, JSON shapes, limits and `Cache-Control` headers.
//!
//! Local data kept by the channel; no Claude request. Channel responses are
//! re-validated before they reach Android, and listing URLs are re-checked
//! structurally (never fetched).

use crate::error::ApiError;
use crate::gateway::{no_store, path_uuid, read_body, route_segment};
use crate::media::{check, get_only, path_uuid_into, Query};
use crate::pycompat;
use crate::unicode_tables;
use crate::AppState;
use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::{HeaderMap, Method, Uri};
use axum::response::Response;
use axum::routing::{delete, post};
use axum::Router;
use serde_json::{json, Map, Value};

/// `GARAGE_MAX_BYTES` / `PARTS_MAX_BYTES`: channel response cap for listings
/// and single records. `POST /garage/active` and `DELETE /garage/{id}` keep
/// the default 128 KiB cap, as in Python.
pub const LOCAL_DATA_MAX_BYTES: usize = 1_048_576;
pub const MAX_ACTIVE_BODY: usize = 1024;
pub const MAX_PROFILES: usize = 500;
pub const MAX_SETS: usize = 200;
pub const MAX_RESULTS: usize = 30;
pub const MAX_URL_LENGTH: usize = 2048;
const GROUPS: [&str; 3] = [
    "exact_match",
    "documented_cross_reference",
    "visual_candidate",
];
const BLOCKED_SUFFIXES: [&str; 9] = [
    ".localhost",
    ".local",
    ".internal",
    ".localdomain",
    ".home.arpa",
    ".lan",
    ".intranet",
    ".corp",
    ".private",
];

type Result<T> = std::result::Result<T, ApiError>;

pub fn routes() -> Router<AppState> {
    Router::new()
        .route("/garage", get_only(garage_list))
        // `/garage/active` is only POST in Python; GET and DELETE fall through
        // to `/garage/{identifier}` there (and fail UUID validation).
        .route(
            "/garage/active",
            post(garage_set_active)
                .merge(get_only(garage_get_active))
                .merge(delete(garage_delete_active)),
        )
        .route(
            "/garage/{identifier}",
            get_only(garage_get).merge(delete(garage_delete)),
        )
        .route("/parts", get_only(parts_list))
        .route(
            "/parts/{identifier}",
            get_only(parts_get).merge(delete(parts_delete)),
        )
}

/// Python `is_uuid_text`/`_is_uuid`: a string equal to its own canonical
/// `str(uuid.UUID(value))` form (lowercase, hyphenated).
pub fn is_uuid_text(value: Option<&Value>) -> bool {
    value
        .and_then(Value::as_str)
        .is_some_and(|s| pycompat::py_uuid(s).as_deref() == Some(s))
}

fn invalid_garage() -> ApiError {
    ApiError::bad_gateway("Invalid garage response")
}

fn invalid_parts() -> ApiError {
    ApiError::bad_gateway("Invalid parts response")
}

fn get_or_null(map: &Map<String, Value>, key: &str) -> Value {
    map.get(key).cloned().unwrap_or(Value::Null)
}

// ---------------------------------------------------------------------------
// Garage
// ---------------------------------------------------------------------------

async fn garage_list(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let result = state
        .channel
        .request_capped("/garage", Method::GET, None, LOCAL_DATA_MAX_BYTES)
        .await?;
    let active = get_or_null(&result, "active_id");
    let profiles = match result.get("profiles") {
        Some(Value::Array(items))
            if items.len() <= MAX_PROFILES
                && items
                    .iter()
                    .all(|p| p.is_object() && is_uuid_text(p.get("id"))) =>
        {
            items
        }
        _ => return Err(invalid_garage()),
    };
    if !active.is_null() && !is_uuid_text(Some(&active)) {
        return Err(invalid_garage());
    }
    Ok(no_store(json!({"profiles": profiles, "active_id": active})))
}

async fn garage_get(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(raw): Path<String>,
) -> Result<Response> {
    garage_get_raw(&state, &headers, &raw).await
}

async fn garage_get_active(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    garage_get_raw(&state, &headers, "active").await
}

async fn garage_get_raw(state: &AppState, headers: &HeaderMap, raw: &str) -> Result<Response> {
    route_segment(raw)?;
    state.authorize(headers)?;
    let identifier = path_uuid(raw)?;
    let result = state
        .channel
        .request_capped(
            &format!("/garage/{identifier}"),
            Method::GET,
            None,
            LOCAL_DATA_MAX_BYTES,
        )
        .await?;
    let profile = match result.get("profile") {
        Some(Value::Object(p)) if p.get("id").and_then(Value::as_str) == Some(&identifier) => {
            p.clone()
        }
        _ => return Err(invalid_garage()),
    };
    let active = pycompat::as_bool(result.get("active")).ok_or_else(invalid_garage)?;
    Ok(no_store(json!({
        "profile": profile,
        "active": active,
        "vin_inspection": get_or_null(&result, "vin_inspection"),
    })))
}

/// The body must be exactly `{"id": <canonical uuid or null>}`.
fn active_request(body: &[u8]) -> Option<Value> {
    let Value::Object(data) = pycompat::json_loads(body)? else {
        return None;
    };
    if data.len() != 1 {
        return None;
    }
    let id = data.get("id")?;
    (id.is_null() || is_uuid_text(Some(id))).then(|| id.clone())
}

async fn garage_set_active(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Body,
) -> Result<Response> {
    state.authorize(&headers)?;
    let body = read_body(body, MAX_ACTIVE_BODY, "Request too large").await?;
    let id = active_request(&body).ok_or_else(|| ApiError::unprocessable("Invalid active profile"))?;
    let payload = serde_json::to_vec(&json!({ "id": id })).expect("serializable");
    let result = state
        .channel
        .request("/garage/active", Method::POST, Some(payload))
        .await?;
    if get_or_null(&result, "active_id") != id {
        return Err(invalid_garage());
    }
    Ok(no_store(json!({ "active_id": id })))
}

async fn garage_delete(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    Path(raw): Path<String>,
) -> Result<Response> {
    confirmed_delete(&state, &headers, &uri, &raw, "/garage", None).await
}

async fn garage_delete_active(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
) -> Result<Response> {
    confirmed_delete(&state, &headers, &uri, "active", "/garage", None).await
}

/// `DELETE /garage/{id}` and `/parts/{id}`: confirmation first (the channel
/// is not called without it), then the channel's own confirmed delete.
async fn confirmed_delete(
    state: &AppState,
    headers: &HeaderMap,
    uri: &Uri,
    raw: &str,
    prefix: &str,
    cap: Option<usize>,
) -> Result<Response> {
    route_segment(raw)?;
    state.authorize(headers)?;
    let mut errors = Vec::new();
    let identifier = path_uuid_into(raw, &mut errors);
    let confirm = Query::parse(uri).bool("confirm", false, &mut errors);
    check(errors)?;
    if !confirm {
        return Err(ApiError::unprocessable("Explicit confirmation required"));
    }
    let path = format!("{prefix}/{identifier}?confirm=true");
    let result = match cap {
        Some(cap) => {
            state
                .channel
                .request_capped(&path, Method::DELETE, None, cap)
                .await?
        }
        None => state.channel.request(&path, Method::DELETE, None).await?,
    };
    if result.get("deleted") != Some(&Value::Bool(true)) {
        return Err(if prefix == "/garage" {
            invalid_garage()
        } else {
            invalid_parts()
        });
    }
    Ok(no_store(json!({"deleted": true})))
}

// ---------------------------------------------------------------------------
// Parts
// ---------------------------------------------------------------------------

async fn parts_list(State(state): State<AppState>, headers: HeaderMap) -> Result<Response> {
    state.authorize(&headers)?;
    let result = state
        .channel
        .request_capped("/parts", Method::GET, None, LOCAL_DATA_MAX_BYTES)
        .await?;
    match result.get("sets") {
        Some(Value::Array(sets))
            if sets.len() <= MAX_SETS
                && sets.iter().all(|s| {
                    s.is_object() && is_uuid_text(s.get("id")) && is_uuid_text(s.get("message_id"))
                }) =>
        {
            Ok(no_store(json!({ "sets": sets })))
        }
        _ => Err(invalid_parts()),
    }
}

async fn parts_get(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(raw): Path<String>,
) -> Result<Response> {
    route_segment(&raw)?;
    state.authorize(&headers)?;
    let identifier = path_uuid(&raw)?;
    let result = state
        .channel
        .request_capped(
            &format!("/parts/{identifier}"),
            Method::GET,
            None,
            LOCAL_DATA_MAX_BYTES,
        )
        .await?;
    let item = match result.get("set") {
        Some(Value::Object(item)) => item,
        _ => return Err(invalid_parts()),
    };
    let valid = item.get("id").and_then(Value::as_str) == Some(&identifier)
        && is_uuid_text(item.get("message_id"))
        && match item.get("results") {
            Some(Value::Array(results)) => {
                results.len() <= MAX_RESULTS && results.iter().all(valid_result)
            }
            _ => false,
        };
    if !valid {
        return Err(invalid_parts());
    }
    Ok(no_store(json!({ "set": item })))
}

async fn parts_delete(
    State(state): State<AppState>,
    headers: HeaderMap,
    uri: Uri,
    Path(raw): Path<String>,
) -> Result<Response> {
    confirmed_delete(
        &state,
        &headers,
        &uri,
        &raw,
        "/parts",
        Some(LOCAL_DATA_MAX_BYTES),
    )
    .await
}

/// Python `_valid_result`: group, URL, provenance and string fields.
fn valid_result(result: &Value) -> bool {
    let Some(result) = result.as_object() else {
        return false;
    };
    let is_str = |key: &str| result.get(key).is_some_and(Value::is_string);
    result
        .get("group")
        .and_then(Value::as_str)
        .is_some_and(|g| GROUPS.contains(&g))
        && result
            .get("url")
            .and_then(Value::as_str)
            .is_some_and(is_public_https_url)
        && result.get("source").and_then(Value::as_str) == Some("claude_web_research")
        && result.get("verified_by_app") == Some(&Value::Bool(false))
        && is_str("title")
        && is_str("merchant")
        && is_str("checked_at")
}

/// Python `str.isprintable()` for one character.
fn py_isprintable(c: char) -> bool {
    !unicode_tables::contains(unicode_tables::NOT_PRINTABLE, c)
}

/// Python `str.isdigit()` (non-empty, every character a digit).
fn py_isdigit(s: &str) -> bool {
    !s.is_empty()
        && s
            .chars()
            .all(|c| unicode_tables::contains(unicode_tables::PY_DIGIT, c))
}

fn is_scheme_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'+' | b'-' | b'.')
}

/// `ipaddress.IPv4Address(host)` succeeds: four decimal octets, no leading
/// zeros, each at most 255.
fn is_ipv4(host: &str) -> bool {
    let octets: Vec<&str> = host.split('.').collect();
    octets.len() == 4
        && octets.iter().all(|o| {
            !o.is_empty()
                && o.len() <= 3
                && o.bytes().all(|b| b.is_ascii_digit())
                && (*o == "0" || !o.starts_with('0'))
                && o.parse::<u16>().is_ok_and(|n| n <= 255)
        })
}

/// `parts_routes.is_public_https_url`: https, public DNS hostname, no
/// credentials or port, at most 2048 characters. A structural check only,
/// reproducing `urllib.parse.urlsplit` (scheme lowercasing, netloc split at
/// the first `/`, `?` or `#`, the NFKC netloc check, `hostname`
/// lowercasing outside a `%` zone, and port parsing).
///
/// Deliberate difference: Python accepts a bracketed IPvFuture literal such as
/// `https://[v1.example.com]/` (it is not an `ipaddress` value and contains a
/// dot); that is an IP literal, so every bracketed host is refused here.
pub fn is_public_https_url(value: &str) -> bool {
    let length = pycompat::py_len(value);
    if length == 0
        || length > MAX_URL_LENGTH
        || !value.chars().all(py_isprintable)
        || value.chars().any(|c| pycompat::py_isspace(c) || c == '\\')
    {
        return false;
    }
    // urlsplit: the C0/space stripping and tab/newline removal cannot apply
    // after the checks above.
    let mut rest = value;
    let mut scheme = String::new();
    if let Some(i) = value.find(':') {
        if i > 0
            && value.as_bytes()[0].is_ascii_alphabetic()
            && value.as_bytes()[..i].iter().copied().all(is_scheme_char)
        {
            scheme = value[..i].to_ascii_lowercase();
            rest = &value[i + 1..];
        }
    }
    let Some(after) = rest.strip_prefix("//") else {
        return false; // no netloc: no hostname
    };
    let netloc = &after[..after.find(['/', '?', '#']).unwrap_or(after.len())];
    if netloc.contains(['[', ']']) {
        return false;
    }
    if !netloc.is_ascii()
        && netloc
            .chars()
            .any(|c| unicode_tables::contains(unicode_tables::NFKC_DELIMITER, c))
    {
        return false; // ValueError from _checknetloc
    }
    if netloc.contains('@') {
        return false;
    }
    let (hostname, port) = netloc.split_once(':').unwrap_or((netloc, ""));
    if !port.is_empty() {
        return false; // an explicit port, or a ValueError for a non-numeric one
    }
    let hostname = match hostname.split_once('%') {
        Some((name, zone)) => format!("{}%{zone}", name.to_lowercase()),
        None => hostname.to_lowercase(),
    };
    let host = hostname.trim_end_matches('.');
    if scheme != "https" || !host.contains('.') || is_ipv4(host) {
        return false;
    }
    if host == "localhost" || BLOCKED_SUFFIXES.iter().any(|s| host.ends_with(s)) {
        return false;
    }
    !py_isdigit(host.rsplit('.').next().unwrap_or(""))
}

#[cfg(test)]
#[path = "garage_tests.rs"]
mod tests;
