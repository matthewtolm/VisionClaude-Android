//! Document library route tests on a temporary media directory, with a
//! stdlib-only fake worker (the real worker needs pypdf/pypdfium2; it is
//! exercised against both backends by the contract harness).

use super::*;
use axum::body::to_bytes;
use axum::http::Method;
use std::collections::HashMap;
use tower::ServiceExt;

const MEDIA: &str = "mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm";
const CHANNEL: &str = "cccccccccccccccccccccccccccccccccccccccc";
const PROFILE: &str = "0f8fad5b-d9cb-469f-a165-70867728950e";
const DOC: &str = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f01";
const DOC2: &str = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f02";

const FAKE_WORKER: &str = r#"
import json, os, sqlite3, sys
if sys.argv[1] == "render":
    page = int(sys.argv[3])
    if page == 3:
        sys.exit(6)
    sys.stdout.buffer.write(b"\xff\xd8fake" + sys.argv[4].encode())
    sys.exit(0)
directory = sys.argv[2]
assert os.path.isabs(directory)
with open(os.path.join(directory, "original.pdf"), "rb") as handle:
    data = handle.read()
def status(**fields):
    with open(os.path.join(directory, "status.json"), "w") as handle:
        json.dump(dict({"status": "extracting", "reason": None, "pages_done": 0, "pages_needing_ocr": 0}, **fields), handle)
if b"ENCRYPT" in data:
    status(status="failed", reason="encrypted")
    sys.exit(3)
if b"CRASH" in data:
    sys.exit(1)
db = sqlite3.connect(os.path.join(directory, "text.sqlite"))
db.execute("CREATE TABLE pages(page INTEGER PRIMARY KEY, chars INTEGER NOT NULL, needs_ocr INTEGER NOT NULL, truncated INTEGER NOT NULL, text TEXT NOT NULL)")
db.execute("CREATE VIRTUAL TABLE pages_fts USING fts5(text, content='pages', content_rowid='page', tokenize='unicode61 remove_diacritics 2')")
pages = data.decode("latin-1").split("\n")[1:]
for number, text in enumerate(pages, 1):
    db.execute("INSERT INTO pages VALUES (?, ?, ?, 0, ?)", (number, len(text), int(len(text.strip()) < 16), text))
    db.execute("INSERT INTO pages_fts(rowid, text) VALUES (?, ?)", (number, text))
db.commit()
status(status="ready", pages_total=len(pages), pages_done=len(pages), pages_needing_ocr=sum(len(t.strip()) < 16 for t in pages))
"#;

struct Env {
    _dir: files::TempDir,
    media: PathBuf,
    app: Router,
}

fn temp_dir() -> files::TempDir {
    let base = std::env::temp_dir();
    files::TempDir(files::mkdtemp(&base).unwrap())
}

fn setup(extra: &[(&str, &str)]) -> Env {
    let dir = temp_dir();
    let media = dir.0.join("media");
    let worker = dir.0.join("worker.py");
    fs::write(&worker, FAKE_WORKER).unwrap();
    let mut vars: HashMap<String, String> = [
        ("VISIONCLAUDE_CHANNEL_TOKEN", CHANNEL),
        ("VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES", "0"),
        ("VISIONCLAUDE_DOCUMENTS_PYTHON", "python3"),
    ]
    .iter()
    .map(|(k, v)| (k.to_string(), v.to_string()))
    .collect();
    vars.insert(
        "VISIONCLAUDE_DOCUMENTS_WORKER".into(),
        worker.to_string_lossy().into_owned(),
    );
    vars.insert(
        "PATH".into(),
        std::env::var("PATH").unwrap_or_else(|_| "/usr/bin:/bin".into()),
    );
    for (k, v) in extra {
        if v.is_empty() {
            vars.remove(*k);
        } else {
            vars.insert(k.to_string(), v.to_string());
        }
    }
    let env: EnvSource = Arc::new(move |name| vars.get(name).cloned());
    let app = crate::app_with_media(
        MEDIA.into(),
        env,
        crate::media::MediaState::new(media.clone()),
    );
    Env {
        _dir: dir,
        media,
        app,
    }
}

struct Reply {
    status: u16,
    headers: HeaderMap,
    body: Vec<u8>,
}

impl Reply {
    fn json(&self) -> Value {
        serde_json::from_slice(&self.body).unwrap_or(Value::Null)
    }
}

async fn call(
    app: &Router,
    method: Method,
    uri: &str,
    headers: &[(&str, &str)],
    body: Vec<u8>,
    peer: Option<&str>,
) -> Reply {
    let mut request = axum::http::Request::builder().method(method).uri(uri);
    for (name, value) in headers {
        request = request.header(*name, *value);
    }
    let mut request = request.body(Body::from(body)).unwrap();
    if let Some(peer) = peer {
        let addr: SocketAddr = peer.parse().unwrap();
        request.extensions_mut().insert(ConnectInfo(addr));
    }
    let response = app.clone().oneshot(request).await.unwrap();
    let status = response.status().as_u16();
    let headers = response.headers().clone();
    let body = to_bytes(response.into_body(), 1 << 24)
        .await
        .unwrap()
        .to_vec();
    Reply {
        status,
        headers,
        body,
    }
}

const MEDIA_AUTH: (&str, &str) = ("authorization", "Bearer mmmmmmmmmmmmmmmmmmmmmmmmmmmmmmmm");
const CHANNEL_AUTH: (&str, &str) = (
    "authorization",
    "Bearer cccccccccccccccccccccccccccccccccccccccc",
);
const LOOPBACK: Option<&str> = Some("127.0.0.1:50000");

async fn get(app: &Router, uri: &str) -> Reply {
    call(app, Method::GET, uri, &[MEDIA_AUTH], vec![], None).await
}

async fn internal(app: &Router, uri: &str) -> Reply {
    call(app, Method::GET, uri, &[CHANNEL_AUTH], vec![], LOOPBACK).await
}

async fn upload(app: &Router, query: &str, body: &[u8]) -> Reply {
    call(
        app,
        Method::POST,
        &format!("/documents?{query}"),
        &[MEDIA_AUTH, ("content-type", "application/pdf")],
        body.to_vec(),
        None,
    )
    .await
}

fn detail(reply: &Reply) -> Value {
    reply.json()["detail"].clone()
}

async fn wait_status(app: &Router, id: &str) -> Value {
    for _ in 0..200 {
        let document = get(app, &format!("/documents/{id}")).await.json();
        if matches!(document["status"].as_str(), Some("ready" | "failed")) {
            return document;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("extraction did not finish");
}

/// A document directory as the Python backend writes it.
fn write_document(media: &Path, id: &str, meta: Value, status: Option<Value>) -> PathBuf {
    let directory = media.join("documents").join(id);
    fs::create_dir_all(&directory).unwrap();
    fs::write(directory.join("meta.json"), meta.to_string()).unwrap();
    if let Some(status) = status {
        fs::write(directory.join("status.json"), status.to_string()).unwrap();
    }
    directory
}

fn meta(id: &str, created: &str) -> Value {
    json!({"version": 1, "id": id, "title": "Manual", "revision": null, "language": null,
           "garage_profile_id": null, "bytes": 10, "sha256": "x", "created_at": created, "translations": []})
}

#[tokio::test]
async fn upload_validation_and_limits() {
    let env = setup(&[]);
    let app = &env.app;
    let pdf = b"%PDF-1.4\nTorque the head bolts to 45 Nm".to_vec();
    // Authentication first.
    let reply = call(
        app,
        Method::POST,
        "/documents?title=x",
        &[],
        pdf.clone(),
        None,
    )
    .await;
    assert_eq!(reply.status, 401);
    let channel = call(
        app,
        Method::GET,
        "/documents",
        &[CHANNEL_AUTH],
        vec![],
        None,
    )
    .await;
    assert_eq!(channel.status, 401);
    // Content type, then metadata, then the magic bytes.
    let reply = call(
        app,
        Method::POST,
        "/documents?title=x",
        &[MEDIA_AUTH, ("content-type", "image/jpeg")],
        pdf.clone(),
        None,
    )
    .await;
    assert_eq!((reply.status, detail(&reply)), (415, json!("PDF required")));
    let reply = call(
        app,
        Method::POST,
        "/documents?title=x",
        &[MEDIA_AUTH, ("content-type", " Application/PDF ; q=1")],
        pdf.clone(),
        None,
    )
    .await;
    assert_eq!(reply.status, 201, "{:?}", reply.json());
    let lowered = reply.json()["id"].as_str().unwrap().to_owned();
    for (query, message) in [
        ("", "Missing title"),
        ("title=%20%0A", "Missing title"),
        ("title=bad%00", "Invalid title"),
        (&format!("title={}", "a".repeat(201)), "Invalid title"),
        ("title=x&revision=ba%1fd", "Invalid revision"),
        ("title=x&language=english!", "Invalid language tag"),
        ("title=x&language=de-DE-a-b-c-d-e-f", "Invalid language tag"),
        (
            "title=x&garage_profile_id=nope",
            "Invalid garage profile id",
        ),
        (
            "title=x&garage_profile_id=0F8FAD5B-D9CB-469F-A165-70867728950E",
            "Invalid garage profile id",
        ),
    ] {
        let reply = upload(app, query, &pdf).await;
        assert_eq!(
            (reply.status, detail(&reply)),
            (422, json!(message)),
            "{query}"
        );
    }
    for body in [&b"%PDX-1.4"[..], b"%PD", b""] {
        let reply = upload(app, "title=x", body).await;
        assert_eq!((reply.status, detail(&reply)), (415, json!("Not a PDF")));
    }
    // Declared size over 200 MiB.
    let reply = call(
        app,
        Method::POST,
        "/documents?title=x",
        &[
            MEDIA_AUTH,
            ("content-type", "application/pdf"),
            ("content-length", "209715201"),
        ],
        vec![],
        None,
    )
    .await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (413, json!("Document too large"))
    );
    // Failed uploads leave nothing behind.
    let names: Vec<_> = fs::read_dir(env.media.join("documents"))
        .unwrap()
        .map(|e| e.unwrap().file_name().into_string().unwrap())
        .collect();
    assert_eq!(names, vec![lowered]);

    // Quota (1 MiB) and invalid configuration.
    let env = setup(&[("VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES", "1048576")]);
    let big = [b"%PDF-".to_vec(), vec![b'x'; 1_048_576]].concat();
    let reply = upload(&env.app, "title=x", &big).await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (507, json!("Document storage quota exceeded"))
    );
    let env = setup(&[("VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES", "12")]);
    let reply = upload(&env.app, "title=x", &pdf).await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (503, json!("Invalid VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES"))
    );
    let reply = get(&env.app, "/documents").await;
    assert_eq!(reply.status, 503);
    let env = setup(&[("VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES", "1125899906842624")]);
    let reply = upload(&env.app, "title=x", &pdf).await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (507, json!("Insufficient storage"))
    );
}

#[tokio::test]
async fn upload_extract_list_download_delete() {
    let env = setup(&[]);
    let app = &env.app;
    let pdf = b"%PDF-1.4\nIntroduction to the hydraulic pump\n\nTighten flange bolts M10 to 45 Nm"
        .to_vec();
    let reply = upload(
        app,
        &format!("title=%20Engine%20manual%20&language=de-DE&revision=Rev%20C&garage_profile_id={PROFILE}"),
        &pdf,
    )
    .await;
    assert_eq!(reply.status, 201, "{:?}", reply.json());
    assert_eq!(reply.headers[header::CACHE_CONTROL], "no-store");
    let document = reply.json();
    let id = document["id"].as_str().unwrap().to_owned();
    assert_eq!(document["title"], "Engine manual");
    assert_eq!(document["bytes"], json!(pdf.len()));
    assert_eq!(document["sha256"], json!(hex(&sha2::Sha256::digest(&pdf))));
    assert_eq!(document["translations"], json!([]));
    let directory = env.media.join("documents").join(&id);
    use std::os::unix::fs::PermissionsExt;
    assert_eq!(
        fs::metadata(&directory).unwrap().permissions().mode() & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(directory.join("original.pdf"))
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o600
    );
    // meta.json uses Python's json.dumps layout and key order.
    let raw = fs::read_to_string(directory.join("meta.json")).unwrap();
    assert!(
        raw.starts_with(&format!(
            "{{\"version\": 1, \"id\": \"{id}\", \"title\": \"Engine manual\""
        )),
        "{raw}"
    );

    let ready = wait_status(app, &id).await;
    assert_eq!(ready["status"], "ready");
    assert_eq!(
        (
            &ready["pages_total"],
            &ready["pages_done"],
            &ready["pages_needing_ocr"]
        ),
        (&json!(3), &json!(3), &json!(1))
    );

    let listed = get(app, "/documents").await.json();
    assert_eq!(listed["documents"][0]["id"], json!(id));
    assert_eq!(listed["quota_bytes"], json!(DEFAULT_QUOTA_BYTES));
    assert!(listed["used_bytes"].as_u64().unwrap() > pdf.len() as u64);
    let filtered = get(app, &format!("/documents?garage_profile_id={DOC}"))
        .await
        .json();
    assert_eq!(filtered["documents"], json!([]));
    let bad = get(app, "/documents?garage_profile_id=nope").await;
    assert_eq!(bad.status, 422);
    assert_eq!(
        bad.json()["detail"][0]["loc"],
        json!(["query", "garage_profile_id"])
    );

    let original = get(app, &format!("/documents/{id}/original")).await;
    assert_eq!(original.status, 200);
    assert_eq!(original.body, pdf);
    assert_eq!(original.headers[header::CONTENT_TYPE], "application/pdf");
    assert_eq!(original.headers[header::CACHE_CONTROL], "no-store");

    // Internal routes.
    let search = internal(app, "/internal/documents/search?query=flange%2045").await;
    assert_eq!(search.status, 200, "{:?}", search.json());
    let results = search.json();
    assert_eq!(results["documents_searched"], json!(1));
    assert_eq!(results["results"][0]["page"], json!(3));
    assert_eq!(results["results"][0]["revision"], json!("Rev C"));
    assert!(results["results"][0]["snippet"]
        .as_str()
        .unwrap()
        .contains("[flange]"));
    let quoted = internal(
        app,
        "/internal/documents/search?query=pump%22%20OR%20%22x%20NEAR(",
    )
    .await;
    assert_eq!(quoted.status, 200);
    let pages = internal(
        app,
        &format!("/internal/documents/{id}/pages?start=1&end=3"),
    )
    .await
    .json();
    assert_eq!(pages["pages"][1]["needs_ocr"], json!(true));
    assert_eq!(pages["pages"][2]["needs_ocr"], json!(false));
    assert_eq!(pages["pages"][2]["truncated"], json!(false));
    assert_eq!(pages["document"]["title"], json!("Engine manual"));
    assert_eq!(pages["pages_total"], json!(3));
    let image = internal(
        app,
        &format!("/internal/documents/{id}/pages/1/image?max_edge=300"),
    )
    .await;
    assert_eq!(image.status, 200);
    assert_eq!(image.body, b"\xff\xd8fake300");
    assert_eq!(image.headers[header::CONTENT_TYPE], "image/jpeg");
    let failed = internal(app, &format!("/internal/documents/{id}/pages/3/image")).await;
    assert_eq!(
        (failed.status, detail(&failed)),
        (422, json!("Page could not be rendered"))
    );

    // Delete needs confirmation.
    let uri = format!("/documents/{id}");
    let reply = call(app, Method::DELETE, &uri, &[MEDIA_AUTH], vec![], None).await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (422, json!("Explicit confirmation required"))
    );
    let uri = format!("/documents/{id}?confirm=true");
    let reply = call(app, Method::DELETE, &uri, &[MEDIA_AUTH], vec![], None).await;
    assert_eq!(reply.json(), json!({"deleted": true}));
    assert!(!directory.exists());
    let reply = call(app, Method::DELETE, &uri, &[MEDIA_AUTH], vec![], None).await;
    assert_eq!(reply.status, 404);
}

#[tokio::test]
async fn worker_failures_are_recorded() {
    let env = setup(&[]);
    let app = &env.app;
    let encrypted = upload(app, "title=x", b"%PDF-1.4 ENCRYPT").await.json();
    let document = wait_status(app, encrypted["id"].as_str().unwrap()).await;
    assert_eq!(
        (&document["status"], &document["reason"]),
        (&json!("failed"), &json!("encrypted"))
    );
    let crashed = upload(app, "title=y", b"%PDF-1.4 CRASH").await.json();
    let id = crashed["id"].as_str().unwrap();
    let document = wait_status(app, id).await;
    assert_eq!(document["reason"], json!("worker_error"));
    let reply = internal(app, &format!("/internal/documents/{id}/pages/1/image")).await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (409, json!("Document not available for rendering"))
    );
    let reply = internal(
        app,
        &format!("/internal/documents/{id}/pages?start=1&end=1"),
    )
    .await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (409, json!("Document text not extracted yet"))
    );
    let status: Value = serde_json::from_slice(
        &fs::read(env.media.join("documents").join(id).join("status.json")).unwrap(),
    )
    .unwrap();
    assert_eq!(status["attempts"], json!(1));
}

#[tokio::test]
async fn interrupted_extraction_gives_up_after_three_attempts() {
    let env = setup(&[]);
    write_document(
        &env.media,
        DOC,
        meta(DOC, "2026-12-13T00:00:00Z"),
        Some(json!({"status": "extracting", "attempts": 3})),
    );
    let _ = get(&env.app, "/documents").await;
    let document = wait_status(&env.app, DOC).await;
    assert_eq!(document["reason"], json!("interrupted_repeatedly"));
}

#[tokio::test]
async fn without_a_worker_uploads_stay_queued() {
    let env = setup(&[("VISIONCLAUDE_DOCUMENTS_WORKER", "")]);
    let reply = upload(&env.app, "title=x", b"%PDF-1.4\nhello").await;
    assert_eq!(reply.status, 201);
    let id = reply.json()["id"].as_str().unwrap().to_owned();
    tokio::time::sleep(Duration::from_millis(200)).await;
    assert_eq!(
        get(&env.app, &format!("/documents/{id}")).await.json()["status"],
        json!("queued")
    );
}

#[tokio::test]
async fn internal_access_rules() {
    let env = setup(&[]);
    let app = &env.app;
    let ok = internal(app, "/internal/documents").await;
    assert_eq!((ok.status, ok.json()), (200, json!({"documents": []})));
    let ipv6 = call(
        app,
        Method::GET,
        "/internal/documents",
        &[CHANNEL_AUTH],
        vec![],
        Some("[::1]:5000"),
    )
    .await;
    assert_eq!(ipv6.status, 200);
    for peer in [
        None,
        Some("127.0.0.2:5000"),
        Some("203.0.113.5:5000"),
        Some("[::ffff:127.0.0.1]:5000"),
    ] {
        let reply = call(
            app,
            Method::GET,
            "/internal/documents",
            &[CHANNEL_AUTH],
            vec![],
            peer,
        )
        .await;
        assert_eq!(
            (reply.status, detail(&reply)),
            (403, json!("Loopback only")),
            "{peer:?}"
        );
    }
    for name in [
        "X-Forwarded-For",
        "Forwarded",
        "X-Real-IP",
        "X-Forwarded-Host",
    ] {
        let reply = call(
            app,
            Method::GET,
            "/internal/documents",
            &[CHANNEL_AUTH, (name, "")],
            vec![],
            LOOPBACK,
        )
        .await;
        assert_eq!(reply.status, 403, "{name}");
    }
    // The media token is refused; the token check precedes the peer check.
    let reply = call(
        app,
        Method::GET,
        "/internal/documents",
        &[MEDIA_AUTH],
        vec![],
        None,
    )
    .await;
    assert_eq!(reply.status, 401);
    let reply = call(
        app,
        Method::GET,
        "/internal/documents/search?limit=x",
        &[],
        vec![],
        LOOPBACK,
    )
    .await;
    assert_eq!(reply.status, 401);
    let short = setup(&[("VISIONCLAUDE_CHANNEL_TOKEN", "short")]);
    let reply = internal(&short.app, "/internal/documents").await;
    assert_eq!(
        (reply.status, detail(&reply)),
        (503, json!("Channel token not configured"))
    );
}

#[tokio::test]
async fn internal_validation() {
    let env = setup(&[]);
    let app = &env.app;
    let reply = internal(app, "/internal/documents/search").await;
    assert_eq!(
        reply.json()["detail"],
        json!([{"type": "missing", "loc": ["query", "query"], "msg": "Field required", "input": null}])
    );
    let reply = internal(
        app,
        "/internal/documents/search?query=x&document_id=nope&limit=x",
    )
    .await;
    let detail = reply.json()["detail"].clone();
    assert_eq!(detail[0]["loc"], json!(["query", "document_id"]));
    assert_eq!(detail[1]["loc"], json!(["query", "limit"]));
    for (query, message) in [
        ("query=x&limit=21", "Invalid limit"),
        ("query=x&limit=0", "Invalid limit"),
        ("query=%20%1c", "Invalid query"),
        ("query=a%00b", "Invalid query"),
        (&format!("query={}", "x".repeat(201)), "Invalid query"),
    ] {
        let reply = internal(app, &format!("/internal/documents/search?{query}")).await;
        assert_eq!(
            (reply.status, super::tests::detail(&reply)),
            (422, json!(message)),
            "{query}"
        );
    }
    let reply = internal(
        app,
        &format!("/internal/documents/search?query=x&document_id={DOC}"),
    )
    .await;
    assert_eq!(reply.status, 404);
    let reply = internal(app, &format!("/internal/documents/{DOC}/pages")).await;
    assert_eq!(reply.json()["detail"][0]["loc"], json!(["query", "start"]));
    assert_eq!(reply.json()["detail"][1]["loc"], json!(["query", "end"]));
    let reply = internal(app, "/internal/documents/nope/pages?start=x&end=1").await;
    assert_eq!(
        reply.json()["detail"][0]["loc"],
        json!(["path", "identifier"])
    );
    assert_eq!(reply.json()["detail"][1]["loc"], json!(["query", "start"]));
    for range in ["start=1&end=6", "start=0&end=1", "start=3&end=2"] {
        let reply = internal(app, &format!("/internal/documents/{DOC}/pages?{range}")).await;
        assert_eq!(
            (reply.status, super::tests::detail(&reply)),
            (422, json!("Invalid page range"))
        );
    }
    let reply = internal(
        app,
        &format!("/internal/documents/{DOC}/pages/x/image?max_edge=y"),
    )
    .await;
    let detail = reply.json()["detail"].clone();
    assert_eq!(detail[0]["loc"], json!(["path", "page"]));
    assert_eq!(detail[1]["loc"], json!(["query", "max_edge"]));
    for path in [
        "0/image",
        "5001/image",
        "1/image?max_edge=255",
        "1/image?max_edge=2001",
    ] {
        let reply = internal(app, &format!("/internal/documents/{DOC}/pages/{path}")).await;
        assert_eq!(
            (reply.status, super::tests::detail(&reply)),
            (422, json!("Invalid page image request")),
            "{path}"
        );
    }
    let reply = internal(app, &format!("/internal/documents/{DOC}/pages/1/image")).await;
    assert_eq!(reply.status, 404);
}

#[tokio::test]
async fn load_document_rules_and_listing_order() {
    let env = setup(&[("VISIONCLAUDE_DOCUMENTS_WORKER", "")]);
    let media = &env.media;
    // version true and 1.0 compare equal to 1 in Python; a missing status is queued.
    let mut m = meta(DOC, "2026-12-13T00:00:00Z");
    m["version"] = json!(true);
    write_document(media, DOC, m, None);
    let mut m = meta(DOC2, "");
    m["created_at"] = json!(5);
    m["version"] = json!(1.0);
    m.as_object_mut().unwrap().remove("translations");
    write_document(
        media,
        DOC2,
        m,
        Some(
            json!({"status": "weird", "pages_total": 1_000_001, "pages_done": true, "pages_needing_ocr": 2}),
        ),
    );
    // Invalid entries are skipped.
    let wrong_id = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f03";
    write_document(media, wrong_id, meta(DOC, "z"), None);
    let upper = "6F1C1A52-6A4B-4A7E-9D3E-0B8A2A6C1F04";
    write_document(media, upper, meta(upper, "z"), None);
    let unversioned = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f05";
    let mut m = meta(unversioned, "z");
    m["version"] = json!(2);
    write_document(media, unversioned, m, None);
    let bad_status = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f06";
    let directory = write_document(media, bad_status, meta(bad_status, "z"), None);
    fs::write(directory.join("status.json"), "[]").unwrap();

    let listed = get(&env.app, "/documents").await.json();
    let documents = listed["documents"].as_array().unwrap();
    assert_eq!(documents.len(), 2, "{listed}");
    assert_eq!(documents[0]["id"], json!(DOC));
    assert_eq!(documents[0]["status"], json!("queued"));
    assert_eq!(documents[0]["reason"], json!(null));
    assert_eq!(documents[1]["id"], json!(DOC2));
    assert_eq!(documents[1]["created_at"], json!(5));
    assert_eq!(documents[1]["status"], json!("failed"));
    assert_eq!(documents[1]["reason"], json!("invalid_status"));
    assert_eq!(documents[1]["pages_total"], json!(null));
    assert_eq!(documents[1]["pages_done"], json!(0));
    assert_eq!(documents[1]["pages_needing_ocr"], json!(2));
    assert_eq!(documents[1]["translations"], json!([]));
    let internal_list = internal(&env.app, "/internal/documents").await.json();
    assert_eq!(
        internal_list["documents"][0],
        json!({"id": DOC, "title": "Manual", "revision": null, "language": null,
               "garage_profile_id": null, "status": "queued", "reason": null, "pages_total": null,
               "pages_done": 0, "pages_needing_ocr": 0})
    );
    // A symlinked document directory is refused.
    let outside = media.join("outside");
    fs::create_dir_all(&outside).unwrap();
    let link = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f07";
    std::os::unix::fs::symlink(&outside, media.join("documents").join(link)).unwrap();
    assert_eq!(
        get(&env.app, &format!("/documents/{link}")).await.status,
        404
    );
    let uri = format!("/documents/{link}?confirm=true");
    let reply = call(&env.app, Method::DELETE, &uri, &[MEDIA_AUTH], vec![], None).await;
    assert_eq!(reply.status, 404);
    assert!(outside.exists());
    assert_eq!(get(&env.app, "/documents/..%2F..%2Fetc").await.status, 404);
    assert_eq!(get(&env.app, "/documents/nope").await.status, 422);
}

#[test]
fn helpers_match_python() {
    let env: EnvSource = Arc::new(|name| match name {
        "A" => Some("0010".into()),
        "B" => Some("\u{b2}".into()),
        "C" => Some("99999999999999999999999".into()),
        _ => None,
    });
    assert_eq!(env_int(&env, "A", 1, 0, 100).unwrap(), 10);
    assert_eq!(env_int(&env, "D", 7, 0, 1).unwrap(), 7);
    assert!(env_int(&env, "B", 1, 0, 100).is_err());
    assert!(env_int(&env, "C", 1, 0, u64::MAX - 1).is_err());
    for good in [
        "en",
        "deu",
        "de-DE",
        "zh-Hant-TW",
        "a1-b-c-d-e-f-g".replacen("a1", "ab", 1).as_str(),
    ] {
        assert!(is_language_tag(good), "{good}");
    }
    for bad in [
        "e",
        "engl",
        "de_DE",
        "de-",
        "de-123456789",
        "dé",
        "en-a-b-c-d-e-f-g",
    ] {
        assert!(!is_language_tag(bad), "{bad}");
    }
    assert_eq!(
        fts_query("  pump\u{1c}\"x  NEAR( "),
        "\"pump\" \"\"\"x\" \"NEAR(\""
    );
    let many: String = (0..25).map(|i| format!("t{i} ")).collect();
    assert_eq!(fts_query(&many).matches('"').count(), 40);
    assert_eq!(
        String::from_utf8(py_dumps_ordered(&[
            ("a", json!(1)),
            ("b", json!([1, "é\n"])),
            ("c", json!({"x": null}))
        ]))
        .unwrap(),
        "{\"a\": 1, \"b\": [1, \"é\\n\"], \"c\": {\"x\": null}}"
    );
    assert_eq!(now_iso().len(), 20);
    assert!(now_iso().starts_with("20"));
}

#[test]
fn cleanup_removes_interrupted_deletions_and_stale_partial_uploads() {
    let dir = temp_dir();
    let root = dir.0.join("documents");
    fs::create_dir_all(root.join(".deleting-x")).unwrap();
    fs::create_dir_all(root.join(DOC)).unwrap();
    fs::create_dir_all(root.join("not-a-uuid")).unwrap();
    write_document(&dir.0, DOC2, meta(DOC2, "z"), None);
    cleanup_orphans(&root, 3600.0);
    assert!(!root.join(".deleting-x").exists());
    assert!(root.join(DOC).exists(), "fresh partial upload kept");
    cleanup_orphans(&root, -1.0);
    assert!(!root.join(DOC).exists());
    assert!(root.join("not-a-uuid").exists());
    assert!(root.join(DOC2).exists());
}
