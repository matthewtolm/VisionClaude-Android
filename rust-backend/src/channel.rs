//! Loopback client for the Bun Claude channel. Mirrors `channel_base`,
//! `channel_request` and the probe in `claude_status` from `media/app.py`.
//!
//! The client never consults proxy configuration (hyper's `HttpConnector`
//! has no proxy support), never follows redirects (hyper does not), speaks
//! plain HTTP/1.1 only, bounds the whole exchange with a timeout and reads at
//! most a fixed number of response bytes.

use crate::error::ApiError;
use crate::pycompat;
use axum::body::Bytes;
use axum::http::{header, HeaderValue, Method, Request, StatusCode};
use http_body_util::{BodyExt, Full};
use hyper_util::client::legacy::{connect::HttpConnector, Client};
use hyper_util::rt::TokioExecutor;
use serde_json::{Map, Value};
use std::sync::Arc;
use std::time::Duration;

pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(5);
pub const STATUS_TIMEOUT: Duration = Duration::from_secs(3);
pub const MAX_RESPONSE_BYTES: usize = 131072;
pub const STATUS_READ_BYTES: usize = 8193;
pub const DEFAULT_PORT: &str = "18790";

/// Source of configuration values. Production reads the process environment
/// on every request (as the Python backend does); tests inject a map.
pub type EnvSource = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

pub fn process_env() -> EnvSource {
    Arc::new(|name| std::env::var_os(name).map(|v| v.to_string_lossy().into_owned()))
}

#[derive(Clone)]
pub struct ChannelClient {
    http: Client<HttpConnector, Full<Bytes>>,
    env: EnvSource,
}

fn not_configured() -> ApiError {
    ApiError::new(
        StatusCode::SERVICE_UNAVAILABLE,
        "Claude channel not configured",
    )
}

fn unavailable() -> ApiError {
    ApiError::new(
        StatusCode::SERVICE_UNAVAILABLE,
        "Claude channel unavailable",
    )
}

enum Failure {
    /// Channel answered with a non-2xx status (urllib `HTTPError`).
    Status(StatusCode),
    /// Connection, timeout, header encoding or body read failure (`OSError`).
    Transport,
}

impl ChannelClient {
    pub fn new(env: EnvSource) -> Self {
        let mut connector = HttpConnector::new();
        connector.enforce_http(true);
        connector.set_nodelay(true);
        connector.set_connect_timeout(Some(REQUEST_TIMEOUT));
        let http = Client::builder(TokioExecutor::new())
            .pool_max_idle_per_host(0)
            .build(connector);
        Self { http, env }
    }

    fn token(&self) -> String {
        (self.env)("VISIONCLAUDE_CHANNEL_TOKEN").unwrap_or_default()
    }

    /// `channel_base()`: ASCII digits only, 1024..=65535, host fixed to loopback.
    fn port(&self) -> Result<u16, ApiError> {
        let raw = (self.env)("VISIONCLAUDE_CHANNEL_PORT").unwrap_or_else(|| DEFAULT_PORT.into());
        if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_digit()) {
            return Err(not_configured());
        }
        let digits = raw.trim_start_matches('0');
        if digits.len() > 5 {
            return Err(not_configured());
        }
        match digits.parse::<u32>().unwrap_or(0) {
            port @ 1024..=65535 => Ok(port as u16),
            _ => Err(not_configured()),
        }
    }

    async fn exchange(
        &self,
        port: u16,
        token: &str,
        method: Method,
        path: &str,
        payload: Option<Vec<u8>>,
        read_limit: usize,
    ) -> Result<Vec<u8>, Failure> {
        // http.client encodes header values as Latin-1 and rejects control characters.
        let mut auth = b"Bearer ".to_vec();
        for c in token.chars() {
            let code = u32::from(c);
            if code > 0xff {
                return Err(Failure::Transport);
            }
            auth.push(code as u8);
        }
        let auth = HeaderValue::from_bytes(&auth).map_err(|_| Failure::Transport)?;
        let uri = format!("http://127.0.0.1:{port}{path}");
        let request = Request::builder()
            .method(method)
            .uri(uri)
            .header(header::AUTHORIZATION, auth)
            .header(header::CONTENT_TYPE, "application/json")
            .body(Full::new(Bytes::from(payload.unwrap_or_default())))
            .map_err(|_| Failure::Transport)?;
        let response = self
            .http
            .request(request)
            .await
            .map_err(|_| Failure::Transport)?;
        let status = response.status();
        if !status.is_success() {
            return Err(Failure::Status(status));
        }
        let mut body = response.into_body();
        let mut data = Vec::new();
        while data.len() < read_limit {
            match body.frame().await {
                None => break,
                Some(Err(_)) => return Err(Failure::Transport),
                Some(Ok(frame)) => {
                    if let Ok(chunk) = frame.into_data() {
                        data.extend_from_slice(&chunk);
                    }
                }
            }
        }
        data.truncate(read_limit);
        Ok(data)
    }

    /// `channel_request(path, method, payload)`: returns the decoded JSON object.
    pub async fn request(
        &self,
        path: &str,
        method: Method,
        payload: Option<Vec<u8>>,
    ) -> Result<Map<String, Value>, ApiError> {
        self.request_capped(path, method, payload, MAX_RESPONSE_BYTES)
            .await
    }

    /// `channel_request(path, method, payload, max_bytes)`: as `request`, with
    /// a different response size cap (the garage and parts routes use 1 MiB).
    pub async fn request_capped(
        &self,
        path: &str,
        method: Method,
        payload: Option<Vec<u8>>,
        max_bytes: usize,
    ) -> Result<Map<String, Value>, ApiError> {
        let token = self.token();
        if pycompat::py_len(&token) < 32 {
            return Err(not_configured());
        }
        let port = self.port()?;
        let exchange = self.exchange(port, &token, method, path, payload, max_bytes + 1);
        let raw = match tokio::time::timeout(REQUEST_TIMEOUT, exchange).await {
            Err(_) | Ok(Err(Failure::Transport)) => return Err(unavailable()),
            Ok(Err(Failure::Status(code))) => {
                let mapped = match code.as_u16() {
                    404 | 422 | 429 => code,
                    _ => StatusCode::SERVICE_UNAVAILABLE,
                };
                return Err(ApiError::new(mapped, "Claude channel request unsuccessful"));
            }
            Ok(Ok(raw)) => raw,
        };
        if raw.len() > max_bytes {
            return Err(ApiError::new(
                StatusCode::BAD_GATEWAY,
                "Oversized channel response",
            ));
        }
        // json.loads failures are ValueError in Python and map to 503.
        match pycompat::json_loads(&raw) {
            None => Err(unavailable()),
            Some(Value::Object(map)) => Ok(map),
            Some(_) => Err(ApiError::new(
                StatusCode::BAD_GATEWAY,
                "Invalid channel response",
            )),
        }
    }

    /// The `claude_status` probe: any failure means "not available".
    pub async fn available(&self) -> bool {
        let token = self.token();
        if pycompat::py_len(&token) < 32 {
            return false;
        }
        let Ok(port) = self.port() else {
            return false;
        };
        let exchange = self.exchange(
            port,
            &token,
            Method::GET,
            "/health",
            None,
            STATUS_READ_BYTES,
        );
        let Ok(Ok(raw)) = tokio::time::timeout(STATUS_TIMEOUT, exchange).await else {
            return false;
        };
        let Some(Value::Object(data)) = pycompat::json_loads(&raw) else {
            return false;
        };
        data.get("service").and_then(Value::as_str) == Some("visionclaude-channel")
            && pycompat::py_eq_one(data.get("version"))
            && data.get("mcp_initialized") == Some(&Value::Bool(true))
    }
}
