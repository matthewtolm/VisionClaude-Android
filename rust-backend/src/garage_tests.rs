//! Garage and parts route tests against the scripted fake channel.

use super::*;
use crate::gateway_tests::{
    assert_error, env_app, get_, no_store, post_json, reply_json, reply_raw, send, Fake,
};
use axum::http::{Method, StatusCode};

const PROFILE: &str = "0f8fad5b-d9cb-469f-a165-70867728950e";
const MESSAGE: &str = "7c9e6679-7425-40de-944b-e07fc1f90ae7";

fn listing(overrides: Value) -> Value {
    let mut item = json!({
        "group": "exact_match", "title": "Injector", "merchant": "Example Parts",
        "url": "https://shop.example.com/p/1", "price": {"amount": "89.50", "currency": "USD"},
        "condition": "new", "shipping": null, "availability": "In stock",
        "checked_at": "2026-12-13T11:55:00Z", "match_evidence": "Part number matches",
        "uncertainty": "None identified", "source": "claude_web_research", "verified_by_app": false,
    });
    for (k, v) in overrides.as_object().unwrap() {
        item[k] = v.clone();
    }
    item
}

fn full_set(overrides: Value) -> Value {
    let mut item = json!({
        "id": PROFILE, "message_id": MESSAGE, "garage_profile_id": null,
        "created_at": "2026-12-13T12:00:00.000Z",
        "query": {"markings": [], "part_numbers": ["0280158117"]},
        "results": [listing(json!({}))], "notes": null,
    });
    for (k, v) in overrides.as_object().unwrap() {
        item[k] = v.clone();
    }
    json!({ "set": item })
}

#[tokio::test]
async fn garage_requires_token_and_configured_channel() {
    use axum::http::{header, Request};
    use tower::ServiceExt;
    let fake = Fake::start().await;
    let app = fake.app();
    fake.set("*", reply_json(200, json!({"deleted": true})));
    let paths = [
        (Method::GET, "/garage".to_string()),
        (Method::GET, format!("/garage/{PROFILE}")),
        (Method::GET, "/garage/nope".to_string()),
        (Method::POST, "/garage/active".to_string()),
        (Method::DELETE, format!("/garage/{PROFILE}?confirm=true")),
        (Method::GET, "/parts".to_string()),
        (Method::GET, format!("/parts/{PROFILE}")),
        (Method::DELETE, format!("/parts/{PROFILE}?confirm=true")),
    ];
    for (method, path) in paths {
        for auth in [None, Some("Bearer wrong")] {
            let mut request = Request::builder().method(method.clone()).uri(&path);
            if let Some(auth) = auth {
                request = request.header(header::AUTHORIZATION, auth);
            }
            let response = app
                .clone()
                .oneshot(request.body(Body::from("{\"id\":null}")).unwrap())
                .await
                .unwrap();
            assert_eq!(response.status(), StatusCode::UNAUTHORIZED, "{path}");
        }
    }
    assert!(fake.seen().is_empty(), "channel must not be contacted");
    let unconfigured = env_app(&[]);
    assert_error(
        &get_(&unconfigured, "/garage").await,
        503,
        "Claude channel not configured",
    );
    assert_error(
        &get_(&unconfigured, "/parts").await,
        503,
        "Claude channel not configured",
    );
}

#[tokio::test]
async fn garage_list_validates_channel_response() {
    let fake = Fake::start().await;
    let app = fake.app();
    let payload = json!({"profiles": [{"id": PROFILE, "name": "Truck"}], "active_id": PROFILE});
    fake.set("/garage", reply_json(200, payload.clone()));
    let reply = get_(&app, "/garage").await;
    assert_eq!(reply.status, StatusCode::OK);
    assert_eq!(reply.json, payload);
    assert!(no_store(&reply));
    // A missing active_id is null.
    fake.set("/garage", reply_json(200, json!({"profiles": []})));
    assert_eq!(
        get_(&app, "/garage").await.json,
        json!({"profiles": [], "active_id": null})
    );
    let many: Vec<Value> = (0..501).map(|_| json!({"id": PROFILE})).collect();
    for bad in [
        json!({"profiles": "x", "active_id": null}),
        json!({"profiles": [{"id": "nope"}], "active_id": null}),
        json!({"profiles": [{"id": PROFILE.to_uppercase()}]}),
        json!({"profiles": [], "active_id": "nope"}),
        json!({"profiles": [], "active_id": 5}),
        json!({"profiles": [5]}),
        json!({"profiles": many}),
    ] {
        fake.set("/garage", reply_json(200, bad.clone()));
        assert_error(&get_(&app, "/garage").await, 502, "Invalid garage response");
    }
    // The listing cap is 1 MiB, not the default 128 KiB.
    let padded = format!("{{\"profiles\": []}}{}", " ".repeat(500_000));
    fake.set("/garage", reply_raw(200, padded.as_bytes()));
    assert_eq!(get_(&app, "/garage").await.status, StatusCode::OK);
    let oversized = format!("{{\"profiles\": []}}{}", " ".repeat(1_048_577));
    fake.set("/garage", reply_raw(200, oversized.as_bytes()));
    assert_error(
        &get_(&app, "/garage").await,
        502,
        "Oversized channel response",
    );
}

#[tokio::test]
async fn garage_get_and_routing() {
    let fake = Fake::start().await;
    let app = fake.app();
    let payload = json!({"profile": {"id": PROFILE, "name": "Truck"}, "active": false});
    fake.set(&format!("/garage/{PROFILE}"), reply_json(200, payload));
    let reply = get_(&app, &format!("/garage/{}", PROFILE.to_uppercase())).await;
    assert_eq!(reply.status, StatusCode::OK);
    assert_eq!(
        reply.json,
        json!({"profile": {"id": PROFILE, "name": "Truck"}, "active": false, "vin_inspection": null})
    );
    // GET /garage/active is the {identifier} route in Python: invalid UUID.
    let reply = get_(&app, "/garage/active").await;
    assert_eq!(reply.status, StatusCode::UNPROCESSABLE_ENTITY);
    assert_eq!(reply.json["detail"][0]["input"], json!("active"));
    // An encoded slash spans two segments in Starlette: unrouted.
    assert_eq!(
        get_(&app, "/garage/a%2Fb").await.status,
        StatusCode::NOT_FOUND
    );
    for bad in [
        json!({"profile": {"id": MESSAGE}, "active": true}),
        json!({"profile": {"id": PROFILE}, "active": 1}),
        json!({"profile": [PROFILE], "active": true}),
        json!({"active": true}),
    ] {
        fake.set(&format!("/garage/{PROFILE}"), reply_json(200, bad));
        assert_error(
            &get_(&app, &format!("/garage/{PROFILE}")).await,
            502,
            "Invalid garage response",
        );
    }
    for (method, uri) in [
        (Method::POST, "/garage".to_string()),
        (Method::POST, format!("/garage/{PROFILE}")),
        (Method::HEAD, "/garage".to_string()),
        (Method::PUT, "/garage/active".to_string()),
    ] {
        let reply = send(&app, method, &uri, Body::empty(), &[]).await;
        assert_eq!(reply.status, StatusCode::METHOD_NOT_ALLOWED, "{uri}");
    }
}

#[tokio::test]
async fn garage_set_active_rules() {
    let fake = Fake::start().await;
    let app = fake.app();
    for value in [json!(PROFILE), Value::Null] {
        fake.set(
            "/garage/active",
            reply_json(200, json!({ "active_id": value })),
        );
        let reply = post_json(&app, "/garage/active", json!({ "id": value })).await;
        assert_eq!(reply.status, StatusCode::OK);
        assert_eq!(reply.json, json!({ "active_id": value }));
        assert!(no_store(&reply));
        let seen = fake.seen().pop().unwrap();
        assert_eq!(
            (seen.method.as_str(), seen.path.as_str()),
            ("POST", "/garage/active")
        );
        assert_eq!(
            serde_json::from_slice::<Value>(&seen.body).unwrap(),
            json!({ "id": value })
        );
    }
    for body in [
        json!({}),
        json!({"id": "x"}),
        json!({"id": 5}),
        json!({"id": PROFILE.to_uppercase()}),
        json!({"id": PROFILE, "extra": 1}),
        json!([]),
    ] {
        assert_error(
            &post_json(&app, "/garage/active", body).await,
            422,
            "Invalid active profile",
        );
    }
    let big = send(
        &app,
        Method::POST,
        "/garage/active",
        Body::from(vec![b' '; 1025]),
        &[],
    )
    .await;
    assert_error(&big, 413, "Request too large");
    // A channel that answers with another id is rejected.
    fake.set(
        "/garage/active",
        reply_json(200, json!({"active_id": null})),
    );
    assert_error(
        &post_json(&app, "/garage/active", json!({ "id": PROFILE })).await,
        502,
        "Invalid garage response",
    );
}

#[tokio::test]
async fn deletes_require_confirmation_before_the_channel() {
    let fake = Fake::start().await;
    let app = fake.app();
    fake.set("*", reply_json(200, json!({"deleted": true})));
    for prefix in ["/garage", "/parts"] {
        for query in ["", "?confirm=false", "?confirm=0"] {
            let reply = send(
                &app,
                Method::DELETE,
                &format!("{prefix}/{PROFILE}{query}"),
                Body::empty(),
                &[],
            )
            .await;
            assert_error(&reply, 422, "Explicit confirmation required");
        }
        let before = fake.seen().len();
        assert_eq!(before, if prefix == "/garage" { 0 } else { 1 });
        let reply = send(
            &app,
            Method::DELETE,
            &format!("{prefix}/{PROFILE}?confirm=yes"),
            Body::empty(),
            &[],
        )
        .await;
        assert_eq!(reply.status, StatusCode::OK);
        assert_eq!(reply.json, json!({"deleted": true}));
        let seen = fake.seen().pop().unwrap();
        assert_eq!(seen.method, "DELETE");
        assert_eq!(seen.path, format!("{prefix}/{PROFILE}"));
        assert_eq!(seen.query.as_deref(), Some("confirm=true"));
    }
    // Path and query errors are reported together.
    let reply = send(
        &app,
        Method::DELETE,
        "/garage/active?confirm=maybe",
        Body::empty(),
        &[],
    )
    .await;
    assert_eq!(reply.json["detail"].as_array().unwrap().len(), 2);
    fake.set("*", reply_json(200, json!({"deleted": 1})));
    assert_error(
        &send(
            &app,
            Method::DELETE,
            &format!("/parts/{PROFILE}?confirm=true"),
            Body::empty(),
            &[],
        )
        .await,
        502,
        "Invalid parts response",
    );
}

#[tokio::test]
async fn parts_list_and_get_validation() {
    let fake = Fake::start().await;
    let app = fake.app();
    let sets = json!({"sets": [{"id": PROFILE, "message_id": MESSAGE, "result_count": 1}]});
    fake.set("/parts", reply_json(200, sets.clone()));
    let reply = get_(&app, "/parts").await;
    assert_eq!(reply.json, sets);
    assert!(no_store(&reply));
    let many: Vec<Value> = (0..201)
        .map(|_| json!({"id": PROFILE, "message_id": MESSAGE}))
        .collect();
    for bad in [
        json!({"sets": "x"}),
        json!({}),
        json!({"sets": [{"id": "nope", "message_id": MESSAGE}]}),
        json!({"sets": [{"id": PROFILE}]}),
        json!({ "sets": many }),
    ] {
        fake.set("/parts", reply_json(200, bad));
        assert_error(&get_(&app, "/parts").await, 502, "Invalid parts response");
    }
    let path = format!("/parts/{PROFILE}");
    fake.set(&path, reply_json(200, full_set(json!({}))));
    let reply = get_(&app, &path).await;
    assert_eq!(reply.status, StatusCode::OK);
    assert_eq!(reply.json, full_set(json!({})));
    let too_many: Vec<Value> = (0..31)
        .map(|i| listing(json!({"url": format!("https://shop.example.com/p/{i}")})))
        .collect();
    for bad in [
        full_set(json!({"id": MESSAGE})),
        full_set(json!({"message_id": "x"})),
        full_set(json!({"results": "x"})),
        full_set(json!({ "results": too_many })),
        full_set(json!({"results": [listing(json!({"url": "http://shop.example.com/"}))]})),
        full_set(json!({"results": [listing(json!({"url": "https://127.0.0.1/"}))]})),
        full_set(json!({"results": [listing(json!({"verified_by_app": true}))]})),
        full_set(json!({"results": [listing(json!({"verified_by_app": 0}))]})),
        full_set(json!({"results": [listing(json!({"source": "app"}))]})),
        full_set(json!({"results": [listing(json!({"group": "maybe"}))]})),
        full_set(json!({"results": [listing(json!({"title": 5}))]})),
        full_set(json!({"results": [5]})),
        json!({"set": null}),
        json!({}),
    ] {
        fake.set(&path, reply_json(200, bad.clone()));
        assert_error(&get_(&app, &path).await, 502, "Invalid parts response");
    }
    fake.set(&path, reply_json(404, json!({})));
    assert_eq!(get_(&app, &path).await.status, StatusCode::NOT_FOUND);
    assert_eq!(
        get_(&app, "/parts/not-a-uuid").await.status,
        StatusCode::UNPROCESSABLE_ENTITY
    );
}

#[test]
fn url_check_matches_python() {
    // media/test_parts_routes.py test_url_check, plus urlsplit details.
    for good in [
        "https://www.ebay.com/itm/1",
        "https://shop.example.com/a?b=c#d",
        "HTTPS://Shop.Example.COM/x",
        "https://example.com./x",
        "https://example.com:/x",
        "https://bücher.de/katalog",
        "https://example.com%25zone/",
        "https://a.b",
        "https://shop.example.com/a[1]?b=[2]",
    ] {
        assert!(is_public_https_url(good), "{good}");
    }
    let long = format!("https://{}.com/", "a".repeat(2048));
    for bad in [
        "http://example.com/",
        "https://user:pw@example.com/",
        "https://example.com@evil.com/",
        "https://127.0.0.1/",
        "https://[::1]/",
        "https://localhost/",
        "https://a.local/",
        "https://metadata.internal/",
        "https://intranet/",
        "https://example.com:8443/",
        "https://example.com:443/",
        "https://example.com:x/",
        "https://example.com/a b",
        "https://example.com/a\\b",
        long.as_str(),
        "",
        "https:example.com",
        "//example.com/",
        "https://1.2.3.4/",
        "https://example.123/",
        "https://example.\u{0663}/",
        "https://example.\u{b2}/",
        "https://LOCALHOST./",
        "https://router.LAN/",
        "https://exa\u{fe56}mple.com/",
        "https://example.com\u{2100}x.com/",
        "https://example.com/\u{200b}",
        "https://example.com/\u{0085}",
        "https://[",
        "https://example.com]/",
        "1https://example.com/",
    ] {
        assert!(!is_public_https_url(bad), "{bad}");
    }
}

#[test]
fn bracketed_ipvfuture_host_is_refused() {
    // Python bug: urlsplit accepts the IPvFuture literal, it is not an
    // `ipaddress` value and it contains a dot, so parts_routes accepts it.
    // It is an IP literal, not a public DNS hostname: Rust refuses it.
    assert!(!is_public_https_url("https://[v1.example.com]/"));
    assert!(!is_public_https_url("https://[v7.shop.example]:/p"));
}
