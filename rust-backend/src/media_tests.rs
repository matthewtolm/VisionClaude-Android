//! Media route tests: locks, path safety, disk checks and the documented
//! divergences from Python's unhandled exceptions. Each test gets its own
//! media directory and app instance (no process-wide state).

use super::*;
use crate::recorder::tests::{have_ffmpeg, temp_dir};
use axum::body::to_bytes;
use axum::http::{Method, Request};
use tower::ServiceExt;

const TOKEN: &str = "mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm";
const SID: &str = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f01";
const SID2: &str = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f02";
const SEG1: &str = "a0000000-0000-4000-8000-000000000001";
const SEG2: &str = "a0000000-0000-4000-8000-000000000002";

struct Fixture {
    root: PathBuf,
    app: Router,
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.root);
    }
}

fn fixture_with(configure: impl FnOnce(&mut MediaState)) -> Fixture {
    let root = temp_dir("media");
    std::fs::create_dir_all(root.join("videos")).unwrap();
    let mut media = MediaState::new(root.clone());
    configure(&mut media);
    let app = crate::app_with_media(TOKEN.into(), Arc::new(|_| None), media);
    Fixture { root, app }
}

fn fixture() -> Fixture {
    fixture_with(|_| {})
}

impl Fixture {
    fn videos(&self) -> PathBuf {
        self.root.join("videos")
    }

    fn write(&self, name: &str, data: &str) {
        std::fs::write(self.videos().join(name), data).unwrap();
    }

    fn manifest(&self, sid: &str, status: &str, segments: &[&str]) {
        let segments: Vec<Value> = segments
            .iter()
            .map(|s| json!({"id": s, "frames": 1}))
            .collect();
        self.write(
            &format!("{sid}.session.json"),
            &json!({"id": sid, "status": status, "segments": segments}).to_string(),
        );
    }

    async fn call(&self, method: Method, uri: &str) -> (StatusCode, Value) {
        let request = Request::builder()
            .method(method)
            .uri(uri)
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .body(Body::empty())
            .unwrap();
        let response = self.app.clone().oneshot(request).await.unwrap();
        let status = response.status();
        let bytes = to_bytes(response.into_body(), 1 << 20).await.unwrap();
        (
            status,
            serde_json::from_slice(&bytes).unwrap_or(Value::Null),
        )
    }
}

#[tokio::test]
async fn delete_requires_confirmation_and_refuses_shared_segments() {
    let f = fixture();
    f.write(&format!("{SEG1}.mp4"), "x");
    f.write(&format!("{SEG2}.mp4"), "x");
    f.manifest(SID, "completed", &[SEG1, SEG2]);
    f.manifest(SID2, "completed", &[SEG2]);
    let (status, _) = f.call(Method::DELETE, &format!("/recordings/{SID}")).await;
    assert_eq!(status, StatusCode::UNPROCESSABLE_ENTITY);
    let (status, body) = f
        .call(Method::DELETE, &format!("/recordings/{SID}?confirm=true"))
        .await;
    assert_eq!(
        (status, body),
        (
            StatusCode::CONFLICT,
            json!({"detail": "Shared segment reference"})
        )
    );
    assert!(f.videos().join(format!("{SEG1}.mp4")).exists());
    std::fs::remove_file(f.videos().join(format!("{SID2}.session.json"))).unwrap();
    let (status, body) = f
        .call(Method::DELETE, &format!("/recordings/{SID}?confirm=true"))
        .await;
    assert_eq!(
        (status, body),
        (StatusCode::OK, json!({"removed_segments": 2}))
    );
    assert!(files::glob_suffix(&f.videos(), "").is_empty());
}

#[tokio::test]
async fn delete_refuses_symlinks_and_unfinalized() {
    let f = fixture();
    f.manifest(SID, "recording", &[]);
    let (status, body) = f
        .call(Method::DELETE, &format!("/recordings/{SID}?confirm=true"))
        .await;
    assert_eq!(
        (status, body),
        (
            StatusCode::CONFLICT,
            json!({"detail": "Recording not finalized"})
        )
    );
    f.manifest(SID, "completed", &[SEG1]);
    std::fs::write(f.root.join("outside.mp4"), "keep").unwrap();
    std::os::unix::fs::symlink(
        f.root.join("outside.mp4"),
        f.videos().join(format!("{SEG1}.mp4")),
    )
    .unwrap();
    let (status, body) = f
        .call(Method::DELETE, &format!("/recordings/{SID}?confirm=true"))
        .await;
    assert_eq!(
        (status, body),
        (
            StatusCode::CONFLICT,
            json!({"detail": "Unable to validate recording"})
        )
    );
    assert!(f.root.join("outside.mp4").exists());
}

#[tokio::test]
async fn non_string_segment_ids_are_invalid_not_500() {
    // Python raises AttributeError (unhandled, 500) for these; Rust follows the
    // documented contract (listing skips, delete 409, cleanup skips).
    let f = fixture();
    f.write(
        &format!("{SID}.session.json"),
        &json!({"id": SID, "status": "completed", "segments": [{"id": 5}]}).to_string(),
    );
    let (status, body) = f.call(Method::GET, "/recordings").await;
    assert_eq!(
        (status, body),
        (
            StatusCode::OK,
            json!({"recordings": [], "next_offset": null})
        )
    );
    let (status, _) = f
        .call(Method::DELETE, &format!("/recordings/{SID}?confirm=true"))
        .await;
    assert_eq!(status, StatusCode::CONFLICT);
    let merged = "b0000000-0000-4000-8000-000000000001";
    f.write(
        &format!("{merged}.merged.json"),
        &json!({"id": merged, "source": 7}).to_string(),
    );
    f.write(&format!("{merged}.mp4"), "x");
    let (status, body) = f
        .call(Method::POST, "/storage/cleanup-merged?confirm=true")
        .await;
    assert_eq!(
        (status, body),
        (
            StatusCode::OK,
            json!({"removed": 0, "reclaimed_bytes": 0, "skipped": 1})
        )
    );
}

#[tokio::test]
async fn merge_checks_free_space() {
    let f = fixture_with(|m| {
        m.disk = Arc::new(|_| {
            Ok(DiskUsage {
                total: 1 << 40,
                used: 0,
                free: MERGE_RESERVE + 1,
            })
        });
    });
    f.write(&format!("{SEG1}.mp4"), "xx");
    f.manifest(SID, "completed", &[SEG1]);
    let (status, body) = f
        .call(Method::POST, &format!("/recordings/{SID}/merge"))
        .await;
    assert_eq!(
        (status, body),
        (
            StatusCode::INSUFFICIENT_STORAGE,
            json!({"detail": "Insufficient storage"})
        )
    );
    // The lock was released.
    let (status, _) = f
        .call(Method::POST, &format!("/recordings/{SID}/merge"))
        .await;
    assert_eq!(status, StatusCode::INSUFFICIENT_STORAGE);
}

#[tokio::test]
async fn storage_lock_is_exclusive() {
    let f = fixture();
    // Hold the router's merge lock through a second app sharing the state.
    let media = MediaState::new(f.root.clone());
    let lock = media.merge_lock.clone();
    let app = crate::app_with_media(TOKEN.into(), Arc::new(|_| None), media);
    let _held = lock.try_lock().unwrap();
    f.manifest(SID, "completed", &[SEG1]);
    for (method, uri, detail) in [
        (
            Method::POST,
            format!("/recordings/{SID}/merge"),
            "Another merge is running",
        ),
        (
            Method::POST,
            "/storage/cleanup-merged?confirm=true".to_owned(),
            "Merge in progress",
        ),
        (
            Method::DELETE,
            format!("/recordings/{SID}?confirm=true"),
            "Storage operation in progress",
        ),
    ] {
        let request = Request::builder()
            .method(method)
            .uri(uri)
            .header(header::AUTHORIZATION, format!("Bearer {TOKEN}"))
            .body(Body::empty())
            .unwrap();
        let response = app.clone().oneshot(request).await.unwrap();
        assert_eq!(response.status(), StatusCode::CONFLICT);
        let bytes = to_bytes(response.into_body(), 4096).await.unwrap();
        assert_eq!(
            serde_json::from_slice::<Value>(&bytes).unwrap(),
            json!({"detail": detail})
        );
    }
}

#[tokio::test]
async fn thumbnail_slots_are_bounded() {
    let media = MediaState::new(PathBuf::from("/nonexistent"));
    let a = media.thumbnails.clone().try_acquire_owned().unwrap();
    let _b = media.thumbnails.clone().try_acquire_owned().unwrap();
    assert!(media.thumbnails.clone().try_acquire_owned().is_err());
    drop(a);
    assert!(media.thumbnails.clone().try_acquire_owned().is_ok());
}

#[tokio::test]
async fn listing_orders_by_mtime_and_paginates() {
    let f = fixture();
    for (i, sid) in [SID, SID2].iter().enumerate() {
        f.manifest(sid, "completed", &[]);
        let path = f.videos().join(format!("{sid}.session.json"));
        let time = std::time::SystemTime::UNIX_EPOCH + Duration::from_secs(1_000 + i as u64);
        std::fs::File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_modified(time)
            .unwrap();
    }
    f.write("not-a-uuid.session.json", "{}");
    let (_, body) = f.call(Method::GET, "/recordings?limit=1").await;
    assert_eq!(body["recordings"][0]["id"], SID2);
    assert_eq!(body["recordings"][0]["updated_ms"], 1_001_000);
    assert_eq!(body["next_offset"], 1);
    let (_, body) = f.call(Method::GET, "/recordings?limit=1&offset=1").await;
    assert_eq!(
        (
            body["recordings"][0]["id"].clone(),
            body["next_offset"].clone()
        ),
        (json!(SID), Value::Null)
    );
}

#[tokio::test]
async fn merge_produces_marker_and_output() {
    if !have_ffmpeg() {
        return;
    }
    let f = fixture();
    let segment = f.videos().join(format!("{SEG1}.mp4"));
    let status = std::process::Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=red:s=64x48:r=10:d=1",
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
        ])
        .arg(&segment)
        .status()
        .unwrap();
    assert!(status.success());
    f.manifest(SID, "interrupted", &[SEG1, SEG1]);
    let (status, body) = f
        .call(Method::POST, &format!("/recordings/{SID}/merge"))
        .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    assert_eq!(body["segments"], 2);
    let id = body["id"].as_str().unwrap();
    let marker = std::fs::read_to_string(f.videos().join(format!("{id}.merged.json"))).unwrap();
    assert_eq!(
        marker,
        format!("{{\"id\": \"{id}\", \"source\": \"{SID}\"}}")
    );
    assert!(f.videos().join(format!("{id}.mp4")).is_file());
    // The temporary work directory is gone.
    assert!(files::glob_suffix(&f.videos(), "")
        .iter()
        .all(|n| !n.starts_with("tmp")));
    let (_, body) = f.call(Method::GET, "/storage").await;
    assert_eq!(body["merged_count"], 1);
}

mod websocket {
    use super::*;
    use tokio_tungstenite::tungstenite::{client::IntoClientRequest, Error, Message};

    async fn serve(root: PathBuf) -> u16 {
        let app = crate::app_with_media(TOKEN.into(), Arc::new(|_| None), MediaState::new(root));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        port
    }

    async fn connect(
        port: u16,
        token: &str,
    ) -> std::result::Result<
        tokio_tungstenite::WebSocketStream<
            tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
        >,
        Error,
    > {
        let mut request = format!("ws://127.0.0.1:{port}/ws/media")
            .into_client_request()
            .unwrap();
        request
            .headers_mut()
            .insert("authorization", format!("Bearer {token}").parse().unwrap());
        tokio_tungstenite::connect_async(request)
            .await
            .map(|(ws, _)| ws)
    }

    fn rejected_403(result: std::result::Result<impl Sized, Error>) -> bool {
        matches!(result, Err(Error::Http(response)) if response.status() == 403)
    }

    #[tokio::test]
    async fn auth_single_session_ready_ping_and_policy_close() {
        use futures_util::{SinkExt, StreamExt};
        let root = temp_dir("ws");
        let port = serve(root.clone()).await;
        assert!(rejected_403(connect(port, "wrong").await));
        let mut ws = connect(port, TOKEN).await.unwrap();
        let ready = ws.next().await.unwrap().unwrap();
        assert_eq!(
            serde_json::from_str::<Value>(ready.to_text().unwrap()).unwrap(),
            json!({"type": "ready", "version": 1, "recording_versions": [1, 2]})
        );
        // One connection per process.
        assert!(rejected_403(connect(port, TOKEN).await));
        ws.send(Message::text(r#"{"type":"ping"}"#)).await.unwrap();
        assert_eq!(
            ws.next().await.unwrap().unwrap().to_text().unwrap(),
            r#"{"type":"pong"}"#
        );
        // Binary outside a recording is discarded.
        ws.send(Message::binary(vec![1, 2, 3])).await.unwrap();
        ws.send(Message::text(r#"{"type":"bogus"}"#)).await.unwrap();
        match ws.next().await.unwrap().unwrap() {
            Message::Close(Some(frame)) => assert_eq!(u16::from(frame.code), 1008),
            other => panic!("expected close, got {other:?}"),
        }
        drop(ws);
        // The lock is released once the session ends.
        let mut reconnected = None;
        for _ in 0..50 {
            if let Ok(ws) = connect(port, TOKEN).await {
                reconnected = Some(ws);
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert!(reconnected.is_some());
        std::fs::remove_dir_all(root).unwrap();
    }
}
