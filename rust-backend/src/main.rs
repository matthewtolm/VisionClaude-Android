mod channel;
mod documents;
mod error;
mod files;
mod garage;
mod gateway;
mod media;
mod photo;
mod process;
mod pycompat;
mod recorder;
mod timeline;
mod transport;
mod unicode_tables;
mod vision;

use axum::{
    extract::State,
    http::{header, HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{any, get},
    Json, Router,
};
use channel::{ChannelClient, EnvSource};
use error::ApiError;
use media::MediaState;
use serde_json::json;
use std::path::PathBuf;
use std::sync::Arc;
use subtle::ConstantTimeEq;

#[derive(Clone)]
pub struct AppState {
    token: Arc<str>,
    channel: ChannelClient,
    media: Arc<MediaState>,
    documents: Arc<documents::DocumentsState>,
}

impl AppState {
    /// Constant-time comparison of the whole `Authorization` header value.
    pub fn authorize(&self, headers: &HeaderMap) -> Result<(), ApiError> {
        let expected = format!("Bearer {}", self.token);
        let supplied = headers
            .get(header::AUTHORIZATION)
            .map(|v| v.as_bytes())
            .unwrap_or_default();
        if supplied.ct_eq(expected.as_bytes()).into() {
            Ok(())
        } else {
            Err(ApiError::unauthorized())
        }
    }
}

async fn health() -> Json<serde_json::Value> {
    Json(json!({"ok": true}))
}

async fn capabilities(State(state): State<AppState>, headers: HeaderMap) -> Response {
    if let Err(error) = state.authorize(&headers) {
        return error.into_response();
    }
    // Recording v1/v2 and audio are advertised now that the media stack passes
    // the cross-backend contract harness; `experimental` stays until the
    // default backend is switched.
    (
        [(header::CACHE_CONTROL, "no-store")],
        Json(json!({
            "service": "visionclaude-media",
            "api_version": 1,
            "recording_versions": [1, 2],
            "audio": true,
            "experimental": true,
            "claude_gateway": true
        })),
    )
        .into_response()
}

/// Every route pattern, for Starlette's `redirect_slashes` emulation.
const ROUTES: &[&str] = &[
    "/health",
    "/capabilities",
    "/ws/media",
    "/claude/status",
    "/claude/messages",
    "/claude/vision",
    "/claude/replies/{identifier}",
    "/claude/replies/{identifier}/ack",
    "/claude/sessions",
    "/claude/active-session",
    "/claude/usage",
    "/photos",
    "/photos/{identifier}",
    "/videos/{identifier}",
    "/videos/{identifier}/thumbnail",
    "/recordings",
    "/recordings/{identifier}",
    "/recordings/{identifier}/merge",
    "/storage",
    "/storage/cleanup-merged",
    "/garage",
    "/garage/active",
    "/garage/{identifier}",
    "/parts",
    "/parts/{identifier}",
    "/documents",
    "/documents/{identifier}",
    "/documents/{identifier}/original",
    "/internal/documents",
    "/internal/documents/search",
    "/internal/documents/{identifier}/pages",
    "/internal/documents/{identifier}/pages/{page}/image",
];

/// Starlette path matching: a `{param}` matches one non-empty segment.
fn route_matches(path: &str) -> bool {
    ROUTES.iter().any(|pattern| {
        let (a, b): (Vec<&str>, Vec<&str>) =
            (pattern.split('/').collect(), path.split('/').collect());
        a.len() == b.len()
            && a.iter().zip(&b).all(|(p, s)| {
                if p.starts_with('{') {
                    !s.is_empty()
                } else {
                    p == s
                }
            })
    })
}

/// Unrouted request. Like Starlette (`redirect_slashes=True`), a path with a
/// trailing slash that matches a route without it (for any method) is
/// redirected with 307 to the absolute URL built from the Host header.
async fn not_found(headers: HeaderMap, uri: axum::http::Uri) -> axum::response::Response {
    let path = uri.path();
    if path != "/" && path.ends_with('/') && route_matches(&path[..path.len() - 1]) {
        if let Some(host) = headers.get(header::HOST).and_then(|h| h.to_str().ok()) {
            let query = uri.query().map(|q| format!("?{q}")).unwrap_or_default();
            let location = format!("http://{host}{}{query}", &path[..path.len() - 1]);
            if let Ok(location) = axum::http::HeaderValue::from_str(&location) {
                return (
                    StatusCode::TEMPORARY_REDIRECT,
                    [(header::LOCATION, location)],
                )
                    .into_response();
            }
        }
    }
    ApiError::new(StatusCode::NOT_FOUND, "Not Found").into_response()
}

async fn method_not_allowed() -> ApiError {
    ApiError::new(StatusCode::METHOD_NOT_ALLOWED, "Method Not Allowed")
}

/// `MEDIA_DIRECTORY` (default `media-data`, relative to the working
/// directory), read once at startup like Python's module-level `ROOT`.
fn media_root(env: &EnvSource) -> PathBuf {
    match env("MEDIA_DIRECTORY") {
        None => PathBuf::from("media-data"),
        Some(raw) if raw.is_empty() => PathBuf::from("."),
        Some(raw) => PathBuf::from(raw),
    }
}

#[cfg(test)]
fn app_with_env(token: String, env: EnvSource) -> Router {
    let media = MediaState::new(media_root(&env));
    app_with_media(token, env, media)
}

#[cfg(test)]
fn app_with_media(token: String, env: EnvSource, media: MediaState) -> Router {
    let documents = Arc::new(documents::DocumentsState::new(&media.root, env.clone()));
    app_with_state(token, env, media, documents)
}

fn app_with_state(
    token: String,
    env: EnvSource,
    media: MediaState,
    documents: Arc<documents::DocumentsState>,
) -> Router {
    Router::new()
        .route("/health", get(health))
        .route("/capabilities", get(capabilities))
        .route("/ws/media", any(transport::media_socket))
        .merge(gateway::routes())
        .merge(media::routes())
        .merge(garage::routes())
        .merge(documents::routes())
        .fallback(not_found)
        .method_not_allowed_fallback(method_not_allowed)
        .with_state(AppState {
            token: Arc::from(token),
            documents,
            channel: ChannelClient::new(env),
            media: Arc::new(media),
        })
}

#[cfg(test)]
fn app(token: String) -> Router {
    app_with_env(token, Arc::new(|_| None))
}

/// `VISIONCLAUDE_CORE_PORT`: loopback listen port, 1024-65535, default 8081.
fn core_port(raw: Option<String>) -> Result<u16, Box<dyn std::error::Error>> {
    match raw {
        None => Ok(8081),
        Some(raw) => match raw.parse::<u16>() {
            Ok(port) if port >= 1024 && raw.bytes().all(|b| b.is_ascii_digit()) => Ok(port),
            _ => Err("Invalid VISIONCLAUDE_CORE_PORT".into()),
        },
    }
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let token = std::env::var("MEDIA_TOKEN")?;
    if token.len() < 32 || token.len() > 4096 || !token.bytes().all(|b| b.is_ascii_graphic()) {
        return Err("Invalid MEDIA_TOKEN".into());
    }
    let port = core_port(std::env::var("VISIONCLAUDE_CORE_PORT").ok())?;
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", port)).await?;
    let env = channel::process_env();
    let media = MediaState::new(media_root(&env));
    let documents = Arc::new(documents::DocumentsState::new(&media.root, env.clone()));
    // Python's startup event: resume queued and interrupted extractions.
    documents.extractor.ensure_started();
    let app = app_with_state(token, env, media, documents);
    // The peer address is needed for the loopback-only internal document routes.
    axum::serve(
        listener,
        app.into_make_service_with_connect_info::<std::net::SocketAddr>(),
    )
    .await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{
        body::{to_bytes, Body},
        http::Request,
    };
    use tower::ServiceExt;

    #[tokio::test]
    async fn health_is_public() {
        let response = app("a".repeat(32))
            .oneshot(
                Request::builder()
                    .uri("/health")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let bytes = to_bytes(response.into_body(), 1024).await.unwrap();
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(&bytes).unwrap(),
            json!({"ok": true})
        );
    }

    #[tokio::test]
    async fn capabilities_requires_token() {
        for token in ["", "Bearer wrong"] {
            let response = app("a".repeat(32))
                .oneshot(
                    Request::builder()
                        .uri("/capabilities")
                        .header(header::AUTHORIZATION, token)
                        .body(Body::empty())
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
        }
        let response = app("a".repeat(32))
            .oneshot(
                Request::builder()
                    .uri("/capabilities")
                    .header(header::AUTHORIZATION, format!("Bearer {}", "a".repeat(32)))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::OK);
        let bytes = to_bytes(response.into_body(), 2048).await.unwrap();
        let value: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(value["recording_versions"], json!([1, 2]));
        assert_eq!(value["audio"], json!(true));
        assert_eq!(value["experimental"], json!(true));
        assert_eq!(value["claude_gateway"], json!(true));
    }

    #[test]
    fn core_port_validation() {
        assert_eq!(core_port(None).unwrap(), 8081);
        assert_eq!(core_port(Some("18081".into())).unwrap(), 18081);
        for bad in ["", "80", "1023", "65536", "+9000", "abc", " 9000"] {
            assert!(core_port(Some(bad.into())).is_err(), "{bad}");
        }
    }
}

#[cfg(test)]
mod gateway_tests;
