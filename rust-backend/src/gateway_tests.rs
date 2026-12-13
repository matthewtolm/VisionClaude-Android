//! Gateway tests against a scripted fake channel on an ephemeral loopback port.
//! Configuration is injected per app instance (no process env mutation), so
//! tests run in parallel without racing.

use super::*;
use crate::vision::tests::{jpeg, with_orientation};
use axum::body::{to_bytes, Body};
use axum::http::{HeaderValue, Method, Request};
use serde_json::Value;
use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Duration;
use tower::ServiceExt;

const MEDIA: &str = "mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm";
const CHANNEL: &str = "cccccccccccccccccccccccccccccccc";
const ID: &str = "0f8fad5b-d9cb-469f-a165-70867728950e";

#[derive(Clone)]
pub(crate) struct Scripted {
    status: u16,
    headers: Vec<(&'static str, String)>,
    body: Vec<u8>,
    delay: Duration,
}

pub(crate) fn reply_json(status: u16, value: Value) -> Scripted {
    Scripted {
        status,
        headers: vec![("content-type", "application/json".into())],
        body: serde_json::to_vec(&value).unwrap(),
        delay: Duration::ZERO,
    }
}

pub(crate) fn reply_raw(status: u16, body: &[u8]) -> Scripted {
    Scripted {
        status,
        headers: vec![],
        body: body.to_vec(),
        delay: Duration::ZERO,
    }
}

#[derive(Clone, Debug)]
pub(crate) struct Seen {
    pub method: String,
    pub path: String,
    pub query: Option<String>,
    pub auth: String,
    pub body: Vec<u8>,
}

#[derive(Clone, Default)]
pub(crate) struct Fake {
    port: u16,
    script: Arc<Mutex<HashMap<String, Scripted>>>,
    seen: Arc<Mutex<Vec<Seen>>>,
}

impl Fake {
    pub(crate) async fn start() -> Self {
        let fake = Fake::default();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let state = fake.clone();
        let router = Router::new().fallback(move |request: Request<Body>| {
            let state = state.clone();
            async move {
                let (parts, body) = request.into_parts();
                let body = to_bytes(body, 4 * 1024 * 1024).await.unwrap().to_vec();
                let path = parts.uri.path().to_owned();
                state.seen.lock().unwrap().push(Seen {
                    method: parts.method.to_string(),
                    path: path.clone(),
                    query: parts.uri.query().map(str::to_owned),
                    auth: parts
                        .headers
                        .get(header::AUTHORIZATION)
                        .map(|v| v.to_str().unwrap().to_owned())
                        .unwrap_or_default(),
                    body,
                });
                let scripted = {
                    let script = state.script.lock().unwrap();
                    script
                        .get(&path)
                        .or_else(|| script.get("*"))
                        .cloned()
                        .unwrap_or_else(|| reply_json(404, json!({"error": "unscripted"})))
                };
                tokio::time::sleep(scripted.delay).await;
                let mut response = Response::builder().status(scripted.status);
                for (name, value) in &scripted.headers {
                    response = response.header(*name, value.as_str());
                }
                response.body(Body::from(scripted.body)).unwrap()
            }
        });
        tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        Fake { port, ..fake }
    }

    pub(crate) fn set(&self, path: &str, scripted: Scripted) {
        self.script.lock().unwrap().insert(path.into(), scripted);
    }

    pub(crate) fn seen(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
    }

    pub(crate) fn app(&self) -> Router {
        env_app(&[
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", &self.port.to_string()),
        ])
    }
}

pub(crate) fn env_app(vars: &[(&str, &str)]) -> Router {
    let map: HashMap<String, String> = vars
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect();
    app_with_env(MEDIA.into(), Arc::new(move |name| map.get(name).cloned()))
}

pub(crate) struct Reply {
    pub status: StatusCode,
    pub headers: HeaderMap,
    pub json: Value,
}

pub(crate) async fn send(
    app: &Router,
    method: Method,
    uri: &str,
    body: Body,
    extra: &[(&str, &str)],
) -> Reply {
    let mut request = Request::builder()
        .method(method)
        .uri(uri)
        .header(header::AUTHORIZATION, format!("Bearer {MEDIA}"));
    for (name, value) in extra {
        request = request.header(*name, HeaderValue::from_str(value).unwrap());
    }
    let response = app
        .clone()
        .oneshot(request.body(body).unwrap())
        .await
        .unwrap();
    let status = response.status();
    let headers = response.headers().clone();
    let bytes = to_bytes(response.into_body(), 1 << 20).await.unwrap();
    let json = serde_json::from_slice(&bytes).unwrap_or(Value::Null);
    Reply {
        status,
        headers,
        json,
    }
}

pub(crate) async fn get_(app: &Router, uri: &str) -> Reply {
    send(app, Method::GET, uri, Body::empty(), &[]).await
}

pub(crate) async fn post_json(app: &Router, uri: &str, body: Value) -> Reply {
    send(app, Method::POST, uri, Body::from(body.to_string()), &[]).await
}

async fn post_jpeg(app: &Router, uri: &str, body: Vec<u8>) -> Reply {
    send(
        app,
        Method::POST,
        uri,
        Body::from(body),
        &[("content-type", "image/jpeg")],
    )
    .await
}

fn detail(message: &str) -> Value {
    json!({ "detail": message })
}

pub(crate) fn assert_error(reply: &Reply, status: u16, message: &str) {
    assert_eq!(reply.status.as_u16(), status, "{:?}", reply.json);
    assert_eq!(reply.json, detail(message));
}

pub(crate) fn no_store(reply: &Reply) -> bool {
    reply
        .headers
        .get(header::CACHE_CONTROL)
        .map(|v| v.as_bytes())
        == Some(b"no-store")
}

fn health(extra: Value) -> Value {
    let mut base = json!({
        "service": "visionclaude-channel", "version": 1, "mcp_initialized": true,
        "active_session": "repair", "usage_suspended": false, "draining": false,
    });
    for (k, v) in extra.as_object().unwrap() {
        base[k] = v.clone();
    }
    base
}

fn reply_path() -> String {
    format!("/claude/replies/{ID}")
}

/// All authenticated gateway routes with a request that reaches the channel.
fn every_route() -> Vec<(Method, String)> {
    vec![
        (Method::GET, "/claude/status".into()),
        (Method::POST, "/claude/messages".into()),
        (Method::POST, "/claude/vision".into()),
        (Method::GET, reply_path()),
        (Method::POST, format!("{}/ack", reply_path())),
        (Method::GET, "/claude/sessions".into()),
        (Method::GET, "/claude/active-session".into()),
        (Method::GET, "/claude/usage".into()),
    ]
}

#[tokio::test]
async fn every_route_requires_media_token() {
    let fake = Fake::start().await;
    fake.set("*", reply_json(200, health(json!({}))));
    let app = fake.app();
    for (method, path) in every_route() {
        for auth in [
            None,
            Some("Bearer wrong"),
            Some("bearer mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm"),
        ] {
            let mut request = Request::builder().method(method.clone()).uri(&path);
            if let Some(auth) = auth {
                request = request.header(header::AUTHORIZATION, auth);
            }
            let response = app
                .clone()
                .oneshot(request.body(Body::from("{\"text\":\"hi\"}")).unwrap())
                .await
                .unwrap();
            assert_eq!(response.status(), StatusCode::UNAUTHORIZED, "{path}");
            let bytes = to_bytes(response.into_body(), 1024).await.unwrap();
            assert_eq!(
                serde_json::from_slice::<Value>(&bytes).unwrap(),
                detail("Unauthorized")
            );
        }
    }
    // Unauthenticated requests with an invalid path UUID still get 401 first.
    let response = app
        .clone()
        .oneshot(
            Request::builder()
                .uri("/claude/replies/nope")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
    assert!(fake.seen().is_empty(), "channel must not be contacted");
}

#[tokio::test]
async fn unconfigured_channel_is_503() {
    let fake = Fake::start().await;
    fake.set("*", reply_json(200, health(json!({}))));
    let port = fake.port.to_string();
    let configs: Vec<Vec<(&str, &str)>> = vec![
        vec![],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", "short"),
            ("VISIONCLAUDE_CHANNEL_PORT", &port),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", ""),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", "80"),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", "65536"),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", "abc"),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", "-1"),
        ],
        vec![
            ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
            ("VISIONCLAUDE_CHANNEL_PORT", " 18790"),
        ],
    ];
    for vars in configs {
        let app = env_app(&vars);
        let reply = post_json(&app, "/claude/messages", json!({"text": "hi"})).await;
        assert_error(&reply, 503, "Claude channel not configured");
        let reply = get_(&app, "/claude/usage").await;
        assert_error(&reply, 503, "Claude channel not configured");
        let reply = get_(&app, "/claude/status").await;
        assert_eq!(reply.status, StatusCode::OK);
        assert_eq!(
            reply.json,
            json!({"channel_available": false, "account_status": "unverified"})
        );
    }
    assert!(fake.seen().is_empty());
    // A leading zero is still a valid decimal port, as in Python.
    let app = env_app(&[
        ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
        ("VISIONCLAUDE_CHANNEL_PORT", &format!("0{port}")),
    ]);
    assert_eq!(get_(&app, "/claude/usage").await.status, StatusCode::OK);
}

#[tokio::test]
async fn status_reports_channel_health() {
    let fake = Fake::start().await;
    let app = fake.app();
    for (body, expected) in [
        (health(json!({})), true),
        (health(json!({"version": 1.0})), true),
        (health(json!({"version": true})), true),
        (health(json!({"mcp_initialized": false})), false),
        (health(json!({"mcp_initialized": 1})), false),
        (health(json!({"service": "other"})), false),
        (health(json!({"version": 2})), false),
        (json!([1, 2]), false),
    ] {
        fake.set("/health", reply_json(200, body.clone()));
        let reply = get_(&app, "/claude/status").await;
        assert_eq!(reply.status, StatusCode::OK);
        assert!(!no_store(&reply));
        assert_eq!(
            reply.json,
            json!({"channel_available": expected, "account_status": "unverified"}),
            "{body}"
        );
    }
    for scripted in [
        reply_json(500, health(json!({}))),
        reply_raw(200, b"not json"),
    ] {
        fake.set("/health", scripted);
        assert_eq!(
            get_(&app, "/claude/status").await.json["channel_available"],
            false
        );
    }
    // Only the first 8193 bytes are parsed, like response.read(8193).
    let mut padded = serde_json::to_vec(&health(json!({}))).unwrap();
    padded.resize(20000, b' ');
    fake.set("/health", reply_raw(200, &padded));
    assert_eq!(
        get_(&app, "/claude/status").await.json["channel_available"],
        true
    );
    let mut long = b"{\"pad\":\"".to_vec();
    long.resize(9000, b'x');
    long.extend_from_slice(b"\"}");
    fake.set("/health", reply_raw(200, &long));
    assert_eq!(
        get_(&app, "/claude/status").await.json["channel_available"],
        false
    );
    let seen = fake.seen();
    assert!(seen
        .iter()
        .all(|s| s.path == "/health" && s.method == "GET"));
    assert!(seen.iter().all(|s| s.auth == format!("Bearer {CHANNEL}")));
}

#[tokio::test]
async fn status_times_out_after_three_seconds() {
    let fake = Fake::start().await;
    let mut slow = reply_json(200, health(json!({})));
    slow.delay = Duration::from_millis(3500);
    fake.set("/health", slow);
    let started = std::time::Instant::now();
    let reply = get_(&fake.app(), "/claude/status").await;
    assert_eq!(reply.json["channel_available"], false);
    assert!(started.elapsed() < Duration::from_millis(3400));
}

#[tokio::test]
async fn message_happy_path_and_forwarding() {
    let fake = Fake::start().await;
    fake.set(
        "/message",
        reply_json(202, json!({"id": ID.to_uppercase()})),
    );
    let app = fake.app();
    let reply = post_json(
        &app,
        "/claude/messages",
        json!({"text": "héllo 👋", "extra": 1}),
    )
    .await;
    assert_eq!(reply.status, StatusCode::ACCEPTED);
    assert_eq!(reply.json, json!({"id": ID}));
    let seen = fake.seen();
    assert_eq!(seen.len(), 1);
    assert_eq!(
        (seen[0].method.as_str(), seen[0].path.as_str()),
        ("POST", "/message")
    );
    assert_eq!(seen[0].auth, format!("Bearer {CHANNEL}"));
    assert_eq!(
        serde_json::from_slice::<Value>(&seen[0].body).unwrap(),
        json!({"text": "héllo 👋"})
    );
    // Python uuid.UUID() accepts braces, urn prefixes and missing hyphens.
    for id in [
        format!("{{{ID}}}"),
        format!("urn:uuid:{ID}"),
        ID.replace('-', ""),
    ] {
        fake.set("/message", reply_json(202, json!({ "id": id })));
        let reply = post_json(&app, "/claude/messages", json!({"text": "x"})).await;
        assert_eq!(reply.json, json!({"id": ID}));
    }
    for id in [json!("nope"), json!(5), json!(null)] {
        fake.set("/message", reply_json(202, json!({ "id": id })));
        let reply = post_json(&app, "/claude/messages", json!({"text": "x"})).await;
        assert_error(&reply, 502, "Invalid channel identifier");
    }
    fake.set("/message", reply_json(202, json!({})));
    let reply = post_json(&app, "/claude/messages", json!({"text": "x"})).await;
    assert_error(&reply, 502, "Invalid channel identifier");
}

#[tokio::test]
async fn message_validation() {
    let fake = Fake::start().await;
    fake.set("/message", reply_json(202, json!({ "id": ID })));
    let app = fake.app();
    let invalid = [
        json!({}),
        json!({"text": " "}),
        json!({"text": "\u{1c}\u{3000}\n"}),
        json!({"text": 123}),
        json!({"text": null}),
        json!({"text": "x".repeat(8001)}),
        json!({"text": "👋".repeat(4001)}),
        json!(["text"]),
        json!("text"),
    ];
    for body in invalid {
        let reply = post_json(&app, "/claude/messages", body.clone()).await;
        assert_error(&reply, 422, "Invalid message");
    }
    for raw in ["", "not json", "{\"text\": \"\\ud800\"}"] {
        let reply = send(&app, Method::POST, "/claude/messages", Body::from(raw), &[]).await;
        assert_error(&reply, 422, "Invalid message");
    }
    for ok in ["x".repeat(8000), "👋".repeat(4000)] {
        let reply = post_json(&app, "/claude/messages", json!({ "text": ok })).await;
        assert_eq!(reply.status, StatusCode::ACCEPTED);
    }
    let reply = send(
        &app,
        Method::POST,
        "/claude/messages",
        Body::from(vec![b' '; 32769]),
        &[],
    )
    .await;
    assert_error(&reply, 413, "Message too large");
    let mut exact = br#"{"text":"hi"}"#.to_vec();
    exact.resize(32768, b' ');
    let reply = send(
        &app,
        Method::POST,
        "/claude/messages",
        Body::from(exact),
        &[],
    )
    .await;
    assert_eq!(reply.status, StatusCode::ACCEPTED);
    assert_eq!(fake.seen().len(), 3);
}

#[tokio::test]
async fn channel_http_errors_are_mapped() {
    let fake = Fake::start().await;
    let app = fake.app();
    for (code, expected) in [
        (404, 404),
        (422, 422),
        (429, 429),
        (400, 503),
        (401, 503),
        (403, 503),
        (409, 503),
        (500, 503),
        (502, 503),
        (503, 503),
        (301, 503),
        (302, 503),
        (307, 503),
    ] {
        fake.set(
            "*",
            reply_json(code, json!({"id": ID, "status": "pending"})),
        );
        for (method, path) in every_route() {
            if path == "/claude/status" {
                continue;
            }
            let reply = if path == "/claude/vision" {
                post_jpeg(&app, &path, jpeg(16, 16)).await
            } else if method == Method::POST {
                post_json(&app, &path, json!({"text": "hi"})).await
            } else {
                get_(&app, &path).await
            };
            assert_error(&reply, expected, "Claude channel request unsuccessful");
            assert!(!no_store(&reply));
        }
    }
}

#[tokio::test]
async fn redirects_are_not_followed() {
    let fake = Fake::start().await;
    let mut redirect = reply_json(302, json!({}));
    redirect.headers.push((
        "location",
        format!("http://127.0.0.1:{}/elsewhere", fake.port),
    ));
    fake.set("/sessions", redirect);
    fake.set("/elsewhere", reply_json(200, json!({"sessions": []})));
    let reply = get_(&fake.app(), "/claude/sessions").await;
    assert_error(&reply, 503, "Claude channel request unsuccessful");
    let seen = fake.seen();
    assert_eq!(seen.len(), 1);
    assert_eq!(seen[0].path, "/sessions");
}

#[tokio::test]
async fn transport_failures_are_503() {
    // Nothing listens on a port we just released.
    let port = {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.local_addr().unwrap().port()
    };
    let app = env_app(&[
        ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
        ("VISIONCLAUDE_CHANNEL_PORT", &port.to_string()),
    ]);
    let reply = post_json(&app, "/claude/messages", json!({"text": "hi"})).await;
    assert_error(&reply, 503, "Claude channel unavailable");
    assert_eq!(
        get_(&app, "/claude/status").await.json["channel_available"],
        false
    );
    // Token characters that http.client cannot send are a transport failure.
    let fake = Fake::start().await;
    let app = env_app(&[
        ("VISIONCLAUDE_CHANNEL_TOKEN", &format!("{CHANNEL}\u{2603}")),
        ("VISIONCLAUDE_CHANNEL_PORT", &fake.port.to_string()),
    ]);
    let reply = get_(&app, "/claude/sessions").await;
    assert_error(&reply, 503, "Claude channel unavailable");
    assert!(fake.seen().is_empty());
}

#[tokio::test]
async fn request_times_out_after_five_seconds() {
    let fake = Fake::start().await;
    let mut slow = reply_json(200, json!({"sessions": []}));
    slow.delay = Duration::from_millis(5600);
    fake.set("/sessions", slow);
    let started = std::time::Instant::now();
    let reply = get_(&fake.app(), "/claude/sessions").await;
    assert_error(&reply, 503, "Claude channel unavailable");
    assert!(started.elapsed() < Duration::from_millis(5500));
}

#[tokio::test]
async fn response_body_rules() {
    let fake = Fake::start().await;
    let app = fake.app();
    // Exactly 131072 bytes is accepted; one more is 502.
    let mut exact = br#"{"sessions":["a"]}"#.to_vec();
    exact.resize(131072, b' ');
    fake.set("/sessions", reply_raw(200, &exact));
    let reply = get_(&app, "/claude/sessions").await;
    assert_eq!(reply.status, StatusCode::OK);
    assert_eq!(reply.json, json!({"sessions": ["a"]}));
    exact.push(b' ');
    fake.set("/sessions", reply_raw(200, &exact));
    assert_error(
        &get_(&app, "/claude/sessions").await,
        502,
        "Oversized channel response",
    );
    // Several megabytes are still only read up to the cap.
    fake.set("/sessions", reply_raw(200, &vec![b' '; 4 * 1024 * 1024]));
    assert_error(
        &get_(&app, "/claude/sessions").await,
        502,
        "Oversized channel response",
    );
    for body in [&b"[]"[..], b"\"x\"", b"3", b"null"] {
        fake.set("/sessions", reply_raw(200, body));
        assert_error(
            &get_(&app, "/claude/sessions").await,
            502,
            "Invalid channel response",
        );
    }
    for body in [&b""[..], b"{", b"not json", b"{\"a\": NaN"] {
        fake.set("/sessions", reply_raw(200, body));
        assert_error(
            &get_(&app, "/claude/sessions").await,
            503,
            "Claude channel unavailable",
        );
    }
    fake.set(
        "/sessions",
        reply_raw(200, b"\xef\xbb\xbf{\"sessions\":[]}"),
    );
    assert_eq!(get_(&app, "/claude/sessions").await.status, StatusCode::OK);
}

#[tokio::test]
async fn replies_and_acknowledgements() {
    let fake = Fake::start().await;
    let app = fake.app();
    for body in [
        json!({"status": "pending"}),
        json!({"status": "pending", "text": 5}),
        json!({"status": "completed", "text": "done"}),
        json!({"status": "completed", "text": "é".repeat(16000)}),
    ] {
        fake.set(&format!("/reply/{ID}"), reply_json(200, body.clone()));
        let reply = get_(&app, &reply_path()).await;
        assert_eq!(reply.status, StatusCode::OK);
        assert!(no_store(&reply));
        let mut expected = body.clone();
        if body["status"] == "pending" {
            expected = json!({"status": "pending"});
        }
        assert_eq!(reply.json, expected);
    }
    for body in [
        json!({"status": "completed", "text": 42}),
        json!({"status": "completed"}),
        json!({"status": "completed", "text": "x".repeat(16001)}),
        json!({"status": "failed"}),
        json!({}),
    ] {
        fake.set(&format!("/reply/{ID}"), reply_json(200, body));
        assert_error(
            &get_(&app, &reply_path()).await,
            502,
            "Invalid channel reply",
        );
    }
    // Path UUIDs are normalized like pydantic.
    let upper = format!("/claude/replies/{}", ID.to_uppercase().replace('-', ""));
    fake.set(
        &format!("/reply/{ID}"),
        reply_json(200, json!({"status": "pending"})),
    );
    assert_eq!(get_(&app, &upper).await.status, StatusCode::OK);

    let ack = format!("{}/ack", reply_path());
    fake.set(
        &format!("/ack/{ID}"),
        reply_json(200, json!({"acknowledged": true})),
    );
    let reply = send(&app, Method::POST, &ack, Body::empty(), &[]).await;
    assert_eq!(reply.status, StatusCode::OK);
    assert!(no_store(&reply));
    assert_eq!(reply.json, json!({"acknowledged": true}));
    let last = fake.seen().pop().unwrap();
    assert_eq!(
        (last.method.as_str(), last.body.as_slice()),
        ("POST", &b"{}"[..])
    );
    for body in [
        json!({"acknowledged": false}),
        json!({"acknowledged": 1}),
        json!({}),
    ] {
        fake.set(&format!("/ack/{ID}"), reply_json(200, body));
        let reply = send(&app, Method::POST, &ack, Body::empty(), &[]).await;
        assert_error(&reply, 502, "Invalid acknowledgement");
    }
}

#[tokio::test]
async fn invalid_path_uuids_are_422() {
    let fake = Fake::start().await;
    let app = fake.app();
    for (raw, error) in [
        ("xyz", "invalid character: found `x` at 0"),
        (
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "invalid group count: expected 5, found 1",
        ),
    ] {
        for path in [
            format!("/claude/replies/{raw}"),
            format!("/claude/replies/{raw}/ack"),
        ] {
            let method = if path.ends_with("/ack") {
                Method::POST
            } else {
                Method::GET
            };
            let reply = send(&app, method, &path, Body::empty(), &[]).await;
            assert_eq!(reply.status, StatusCode::UNPROCESSABLE_ENTITY);
            assert_eq!(
                reply.json,
                json!({"detail": [{
                    "type": "uuid_parsing", "loc": ["path", "identifier"],
                    "msg": format!("Input should be a valid UUID, {error}"),
                    "input": raw, "ctx": {"error": error},
                }]})
            );
        }
    }
    assert!(fake.seen().is_empty());
}

#[tokio::test]
async fn session_catalog_validation() {
    let fake = Fake::start().await;
    let app = fake.app();
    for names in [
        json!([]),
        json!(["repair", "general_1", "a-b"]),
        json!(["x".repeat(64)]),
    ] {
        fake.set("/sessions", reply_json(200, json!({ "sessions": names })));
        let reply = get_(&app, "/claude/sessions").await;
        assert_eq!(reply.status, StatusCode::OK);
        assert!(no_store(&reply));
        assert_eq!(reply.json, json!({ "sessions": names }));
    }
    let many: Vec<String> = (0..1001).map(|i| format!("s{i}")).collect();
    for names in [
        json!(null),
        json!("repair"),
        json!(["../escape"]),
        json!([42]),
        json!([""]),
        json!(["x".repeat(65)]),
        json!(["é"]),
        json!(many),
    ] {
        fake.set("/sessions", reply_json(200, json!({ "sessions": names })));
        assert_error(
            &get_(&app, "/claude/sessions").await,
            502,
            "Invalid conversation catalog",
        );
    }
    fake.set("/sessions", reply_json(200, json!({})));
    assert_error(
        &get_(&app, "/claude/sessions").await,
        502,
        "Invalid conversation catalog",
    );
    fake.set(
        "/sessions",
        reply_json(200, json!({"sessions": ["same", "same"]})),
    );
    assert_error(
        &get_(&app, "/claude/sessions").await,
        502,
        "Duplicate conversation names",
    );
}

#[tokio::test]
async fn active_session_validation() {
    let fake = Fake::start().await;
    let app = fake.app();
    for (ready, name, ok) in [
        (json!(true), json!("repair"), true),
        (json!(false), json!(null), true),
        (json!(true), json!(null), true),
        (json!(false), json!("repair"), false),
        (json!(true), json!("../bad"), false),
        (json!(true), json!(5), false),
        (json!("yes"), json!(null), false),
    ] {
        fake.set(
            "/health",
            reply_json(
                200,
                health(json!({"mcp_initialized": ready, "active_session": name})),
            ),
        );
        let reply = get_(&app, "/claude/active-session").await;
        if ok {
            assert_eq!(reply.status, StatusCode::OK);
            assert!(no_store(&reply));
            assert_eq!(reply.json, json!({"ready": ready, "active_session": name}));
        } else {
            assert_error(&reply, 502, "Invalid active session");
        }
    }
    // Missing active_session is treated as null.
    fake.set(
        "/health",
        reply_json(
            200,
            json!({"service": "visionclaude-channel", "version": 1, "mcp_initialized": false}),
        ),
    );
    let reply = get_(&app, "/claude/active-session").await;
    assert_eq!(reply.json, json!({"ready": false, "active_session": null}));
    for body in [
        health(json!({"service": "x"})),
        health(json!({"version": 2})),
    ] {
        fake.set("/health", reply_json(200, body));
        assert_error(
            &get_(&app, "/claude/active-session").await,
            502,
            "Invalid channel health",
        );
    }
}

fn budget() -> Value {
    json!({"persistent": true, "windows": [
        {"window": "minute", "seconds": 60, "requests": 1, "request_limit": 6, "images": 0, "image_limit": 2},
        {"window": "hour", "seconds": 3600, "requests": 3, "request_limit": 60, "images": 1, "image_limit": 20},
        {"window": "day", "seconds": 86400, "requests": 9, "request_limit": 300, "images": 2, "image_limit": 100},
    ]})
}

#[tokio::test]
async fn usage_shape_and_validation() {
    let fake = Fake::start().await;
    let app = fake.app();
    let expected = |suspended: bool, reason: Value, reset: Value, local: Value| {
        json!({"suspended": suspended, "suspension_reason": reason, "suspension_reset_at": reset,
               "billing_verified": false, "remaining_percent": null, "reset_at": null,
               "local_budget": local})
    };
    let mut extra_window = budget();
    extra_window["windows"][0]["note"] = json!("dropped");
    let ok_cases = [
        // Legacy channel: only usage_suspended.
        (
            health(json!({})),
            expected(false, json!(null), json!(null), json!(null)),
        ),
        (
            health(json!({"usage_suspended": true})),
            expected(true, json!(null), json!(null), json!(null)),
        ),
        (
            health(
                json!({"usage_suspended": false, "usage_suspension_reason": null, "usage_suspension_reset_at": null, "local_budget": budget()}),
            ),
            expected(false, json!(null), json!(null), budget()),
        ),
        (
            health(json!({"usage_suspended": true, "usage_suspension_reason": "operator"})),
            expected(true, json!("operator"), json!(null), json!(null)),
        ),
        (
            health(json!({"usage_suspended": true, "usage_suspension_reason": "invalid_state"})),
            expected(true, json!("invalid_state"), json!(null), json!(null)),
        ),
        (
            health(
                json!({"usage_suspended": true, "usage_suspension_reason": "provider_exhausted",
                          "usage_suspension_reset_at": "2026-12-13T05:00:00Z"}),
            ),
            expected(
                true,
                json!("provider_exhausted"),
                json!("2026-12-13T05:00:00Z"),
                json!(null),
            ),
        ),
        (
            health(json!({"usage_suspended": false, "local_budget": extra_window})),
            expected(false, json!(null), json!(null), budget()),
        ),
    ];
    for (body, want) in ok_cases {
        fake.set("/health", reply_json(200, body.clone()));
        let reply = get_(&app, "/claude/usage").await;
        assert_eq!(reply.status, StatusCode::OK, "{body}");
        assert!(no_store(&reply));
        assert_eq!(reply.json, want, "{body}");
    }

    let mutate = |f: &dyn Fn(&mut Value)| {
        let mut b = budget();
        f(&mut b);
        health(json!({ "local_budget": b }))
    };
    let invalid = vec![
        health(json!({"service": "other"})),
        health(json!({"version": 2})),
        health(json!({"usage_suspended": "false"})),
        health(json!({"usage_suspended": 0})),
        health(json!({"usage_suspended": null})),
        json!({"service": "visionclaude-channel", "version": 1}),
        // Reason outside the enum, wrong type, or inconsistent with suspended.
        health(json!({"usage_suspended": true, "usage_suspension_reason": "quota"})),
        health(json!({"usage_suspended": true, "usage_suspension_reason": 1})),
        health(json!({"usage_suspended": true, "usage_suspension_reason": null})),
        health(json!({"usage_suspended": false, "usage_suspension_reason": "operator"})),
        // Reset time only with provider_exhausted, string of at most 64 chars.
        health(
            json!({"usage_suspended": true, "usage_suspension_reason": "operator", "usage_suspension_reset_at": "2026-12-13T05:00:00Z"}),
        ),
        health(
            json!({"usage_suspended": false, "usage_suspension_reset_at": "2026-12-13T05:00:00Z"}),
        ),
        health(
            json!({"usage_suspended": true, "usage_suspension_reason": "provider_exhausted", "usage_suspension_reset_at": 5}),
        ),
        health(
            json!({"usage_suspended": true, "usage_suspension_reason": "provider_exhausted", "usage_suspension_reset_at": "x".repeat(65)}),
        ),
        // local_budget malformed.
        health(json!({"local_budget": null})),
        health(json!({"local_budget": []})),
        mutate(&|b| b["persistent"] = json!("yes")),
        mutate(&|b| {
            b.as_object_mut().unwrap().remove("persistent");
        }),
        mutate(&|b| b["windows"].as_array_mut().unwrap().truncate(2)),
        mutate(&|b| b["windows"].as_array_mut().unwrap().swap(0, 1)),
        mutate(&|b| b["windows"][0]["window"] = json!("second")),
        mutate(&|b| b["windows"][1]["seconds"] = json!(60)),
        mutate(&|b| b["windows"][0]["requests"] = json!(-1)),
        mutate(&|b| b["windows"][0]["requests"] = json!(1.5)),
        mutate(&|b| b["windows"][0]["requests"] = json!(1.0)),
        mutate(&|b| b["windows"][0]["requests"] = json!(true)),
        mutate(&|b| b["windows"][0]["requests"] = json!(100001)),
        mutate(&|b| b["windows"][0]["images"] = json!(100001)),
        mutate(&|b| b["windows"][0]["request_limit"] = json!(0)),
        mutate(&|b| b["windows"][0]["request_limit"] = json!(100001)),
        mutate(&|b| b["windows"][0]["image_limit"] = json!(7)),
        mutate(&|b| b["windows"][0]["image_limit"] = json!(-1)),
        mutate(&|b| {
            b["windows"][2].as_object_mut().unwrap().remove("images");
        }),
        mutate(&|b| b["windows"][2] = json!("day")),
    ];
    for body in invalid {
        fake.set("/health", reply_json(200, body.clone()));
        let reply = get_(&app, "/claude/usage").await;
        assert_error(&reply, 502, "Usage protection status unavailable");
        assert!(!no_store(&reply), "{body}");
    }
}

fn b64decode(text: &str) -> Vec<u8> {
    let table = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = Vec::new();
    let mut buffer = 0u32;
    let mut bits = 0;
    for c in text.bytes().filter(|&c| c != b'=') {
        buffer = (buffer << 6) | table.iter().position(|&t| t == c).unwrap() as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buffer >> bits) as u8);
        }
    }
    out
}

fn forwarded_image(fake: &Fake) -> (Value, image::RgbImage) {
    let last = fake.seen().pop().unwrap();
    assert_eq!(last.path, "/message");
    let body: Value = serde_json::from_slice(&last.body).unwrap();
    let bytes = b64decode(body["image"].as_str().unwrap());
    let image = image::load_from_memory_with_format(&bytes, image::ImageFormat::Jpeg)
        .unwrap()
        .into_rgb8();
    (body, image)
}

#[tokio::test]
async fn vision_happy_path_resize_and_orientation() {
    let fake = Fake::start().await;
    fake.set("/message", reply_json(202, json!({ "id": ID })));
    let app = fake.app();
    let reply = post_jpeg(&app, "/claude/vision", jpeg(1600, 900)).await;
    assert_eq!(reply.status, StatusCode::ACCEPTED);
    assert_eq!(reply.json, json!({ "id": ID }));
    let (body, image) = forwarded_image(&fake);
    assert_eq!(body["text"], "Describe what I am looking at.");
    assert_eq!(body.as_object().unwrap().len(), 2);
    assert_eq!((image.width(), image.height()), (1280, 720));

    // Rotated portrait: orientation 6 swaps the dimensions before fitting.
    let rotated = with_orientation(&jpeg(1800, 1000), 6);
    let reply = send(
        &app,
        Method::POST,
        "/claude/vision?text=What+is+this%3F&text=last+wins",
        Body::from(rotated),
        &[("content-type", "image/jpeg; charset=binary")],
    )
    .await;
    assert_eq!(reply.status, StatusCode::ACCEPTED);
    let (body, image) = forwarded_image(&fake);
    assert_eq!(body["text"], "last wins");
    assert_eq!((image.width(), image.height()), (711, 1280));
    assert!(
        image.get_pixel(355, 100)[0] > 200,
        "red half must be on top"
    );
    assert!(
        image.get_pixel(355, 1180)[2] > 200,
        "blue half must be at the bottom"
    );

    // Exactly 1000 characters (code points) is accepted.
    let prompt = "é".repeat(1000);
    let uri = format!("/claude/vision?text={}", "%C3%A9".repeat(1000));
    assert_eq!(
        post_jpeg(&app, &uri, jpeg(8, 8)).await.status,
        StatusCode::ACCEPTED
    );
    assert_eq!(forwarded_image(&fake).0["text"], json!(prompt));
}

#[tokio::test]
async fn vision_validation() {
    let fake = Fake::start().await;
    fake.set("/message", reply_json(202, json!({ "id": ID })));
    let app = fake.app();
    for content_type in [
        None,
        Some("image/png"),
        Some("IMAGE/JPEG"),
        Some("image/jpeg ;q=1"),
        Some(" image/jpeg"),
        Some("image/jpg"),
    ] {
        let mut extra = vec![];
        if let Some(ct) = content_type {
            extra.push(("content-type", ct));
        }
        // Content type is checked before the prompt and the body size.
        let reply = send(
            &app,
            Method::POST,
            "/claude/vision?text=",
            Body::from(vec![0u8; 2 * 1024 * 1024]),
            &extra,
        )
        .await;
        assert_error(&reply, 415, "JPEG required");
    }
    let long = "x".repeat(1001);
    for query in [
        "?text=",
        "?text",
        "?text=%20%20",
        "?text=+",
        &format!("?text={long}")[..],
    ] {
        let reply = post_jpeg(
            &app,
            &format!("/claude/vision{query}"),
            vec![0u8; 2 * 1024 * 1024],
        )
        .await;
        assert_error(&reply, 422, "Invalid visual question");
    }
    let reply = post_jpeg(&app, "/claude/vision", vec![0xff; 1_048_577]).await;
    assert_error(&reply, 413, "Image too large");
    let mut truncated = jpeg(64, 64);
    truncated.truncate(10);
    let mut too_large = jpeg(1500, 1500);
    too_large.truncate(1_048_576.min(too_large.len()));
    for body in [
        b"not a jpeg".to_vec(),
        vec![],
        truncated,
        jpeg(1500, 1500),
        b"\xff\xd8\xff".to_vec(),
    ] {
        let reply = post_jpeg(&app, "/claude/vision", body).await;
        assert_error(&reply, 422, "Invalid JPEG");
    }
    assert!(fake.seen().is_empty());
    // Channel errors and identifiers are handled as for messages.
    fake.set("/message", reply_json(429, json!({})));
    assert_error(
        &post_jpeg(&app, "/claude/vision", jpeg(8, 8)).await,
        429,
        "Claude channel request unsuccessful",
    );
    fake.set("/message", reply_json(202, json!({"id": "bad"})));
    assert_error(
        &post_jpeg(&app, "/claude/vision", jpeg(8, 8)).await,
        502,
        "Invalid channel identifier",
    );
}

#[tokio::test]
async fn unknown_routes_match_fastapi() {
    let app = env_app(&[]);
    let reply = get_(&app, "/claude/nope").await;
    assert_error(&reply, 404, "Not Found");
    let reply = get_(&app, "/claude/messages").await;
    assert_error(&reply, 405, "Method Not Allowed");
}

#[tokio::test]
async fn empty_identifier_segments_are_unrouted() {
    let app = env_app(&[]);
    for (method, path) in [
        (Method::GET, "/claude/replies/"),
        (Method::POST, "/claude/replies//ack"),
    ] {
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(method)
                    .uri(path)
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::NOT_FOUND, "{path}");
    }
}
