//! `/ws/media`, ported from `media/transport.py`.
//!
//! Handshake: a wrong token or a busy session is refused before the upgrade.
//! Python closes the ASGI WebSocket before accepting it (code 1008 or 1013),
//! which uvicorn turns into an HTTP 403 response with an empty body; Rust
//! answers the same 403. After the upgrade, protocol errors close with 1008.
//!
//! Message handling is sequential, as in Python: the loop does not read the
//! next message until the current one is processed. Encoder input goes
//! through the recorder's bounded queue (see `recorder.rs`), so a slow
//! encoder stalls this loop, and TCP flow control then slows the client.

use crate::error::ApiError;
use crate::photo;
use crate::pycompat;
use crate::recorder::{ContinuousRecorder, Options, RecError, Stopped};
use crate::timeline::{parse_packet, Tag, VideoPacer};
use crate::AppState;
use axum::body::Bytes;
use axum::extract::ws::rejection::WebSocketUpgradeRejection;
use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use serde_json::{json, Value};
use std::time::Duration;
use tokio::sync::OwnedMutexGuard;
use tokio::time::Instant;

pub const IDLE_TIMEOUT: Duration = Duration::from_secs(30);
pub const MAX_CONTROL_CHARS: usize = 1024;
/// uvicorn's default `ws_max_size`.
pub const MAX_MESSAGE_BYTES: usize = 16 * 1024 * 1024;
pub const POLICY_VIOLATION: u16 = 1008;

/// Ends the session: `Close` sends 1008 (Python's `except` branch);
/// `Disconnected` is a client close or a broken connection.
enum End {
    Close(String),
    Disconnected,
}

impl From<RecError> for End {
    fn from(e: RecError) -> Self {
        End::Close(e.to_string())
    }
}

impl From<&'static str> for End {
    fn from(e: &'static str) -> Self {
        End::Close(e.to_owned())
    }
}

fn close(reason: &str) -> End {
    End::Close(reason.to_owned())
}

fn refuse() -> Response {
    (
        StatusCode::FORBIDDEN,
        [
            (header::CONTENT_TYPE, "text/plain"),
            (header::CONNECTION, "close"),
        ],
        "",
    )
        .into_response()
}

pub async fn media_socket(
    State(state): State<AppState>,
    headers: HeaderMap,
    upgrade: Result<WebSocketUpgrade, WebSocketUpgradeRejection>,
) -> Response {
    // Python has no HTTP route at this path.
    let Ok(upgrade) = upgrade else {
        return ApiError::new(StatusCode::NOT_FOUND, "Not Found").into_response();
    };
    if state.authorize(&headers).is_err() {
        return refuse();
    }
    let Ok(guard) = state.media.session_lock.clone().try_lock_owned() else {
        return refuse();
    };
    upgrade
        .max_message_size(MAX_MESSAGE_BYTES)
        .max_frame_size(MAX_MESSAGE_BYTES)
        .on_upgrade(move |socket| session(socket, state, guard))
}

struct Session {
    socket: WebSocket,
    state: AppState,
    recorder: ContinuousRecorder,
    pacer: Option<VideoPacer<Bytes>>,
}

async fn session(socket: WebSocket, state: AppState, guard: OwnedMutexGuard<()>) {
    let directory = state.media.root.join("videos");
    let recorder =
        ContinuousRecorder::new(directory, state.media.recorder.clone(), Options::default());
    let mut session = Session {
        socket,
        state,
        recorder,
        pacer: None,
    };
    if let Err(End::Close(reason)) = session.run().await {
        // Python logs nothing here; one line helps operators, no payload data.
        eprintln!("ws/media: closing with 1008: {reason}");
        let frame = CloseFrame {
            code: POLICY_VIOLATION,
            reason: "".into(),
        };
        let _ = session.socket.send(Message::Close(Some(frame))).await;
    }
    // Python's `finally`: a recording left open is finalized as interrupted.
    if session.recorder.session_id.is_some() {
        let _ = session.recorder.stop(true).await;
    }
    drop(guard);
}

impl Session {
    async fn send(&mut self, value: Value) -> Result<(), End> {
        let text = serde_json::to_string(&value).expect("serializable");
        self.socket
            .send(Message::Text(text.into()))
            .await
            .map_err(|_| close("send failed"))
    }

    async fn run(&mut self) -> Result<(), End> {
        self.send(json!({"type": "ready", "version": 1, "recording_versions": [1, 2]}))
            .await?;
        let mut deadline = Instant::now() + IDLE_TIMEOUT;
        loop {
            let message = match tokio::time::timeout_at(deadline, self.socket.recv()).await {
                Err(_) => return Err(close("idle timeout")),
                Ok(None) | Ok(Some(Err(_))) | Ok(Some(Ok(Message::Close(_)))) => {
                    return Err(End::Disconnected)
                }
                Ok(Some(Ok(message))) => message,
            };
            match message {
                // Control frames are answered by the protocol layer and, as
                // in uvicorn, do not reach the application or reset the timer.
                Message::Ping(_) | Message::Pong(_) => continue,
                Message::Binary(data) => self.binary(data).await?,
                Message::Text(text) => self.text(text.as_str()).await?,
                Message::Close(_) => unreachable!("handled above"),
            }
            deadline = Instant::now() + IDLE_TIMEOUT;
        }
    }

    async fn stopped(&mut self, result: Stopped) -> Result<(), End> {
        self.send(result.message()).await
    }

    async fn binary(&mut self, payload: Bytes) -> Result<(), End> {
        if self.recorder.session_id.is_none() {
            return Ok(()); // frames outside a recording are discarded
        }
        if self.pacer.is_some() {
            let (tag, timestamp, data) = parse_packet(&payload)?;
            if tag == Tag::Audio {
                return Ok(self
                    .recorder
                    .append_timestamped_audio(timestamp, data)
                    .await?);
            }
            let frame = validated(payload.slice_ref(data)).await?;
            let frames = self
                .pacer
                .as_mut()
                .expect("checked")
                .frames(timestamp, frame)?;
            for paced in frames {
                if let Some(result) = self.recorder.append(paced).await? {
                    self.stopped(result).await?;
                    break;
                }
            }
            return Ok(());
        }
        if payload.starts_with(b"PCM1") {
            if payload.len() < 10 {
                return Err(close("Invalid audio packet"));
            }
            let offset = u32::from_be_bytes(payload[4..8].try_into().expect("4 bytes"));
            return Ok(self
                .recorder
                .append_audio(&payload[8..], u64::from(offset))
                .await?);
        }
        let frame = validated(payload).await?;
        let previous = self.recorder.segments.len();
        let result = self.recorder.append(frame).await?;
        if self.recorder.audio_enabled
            && result.is_none()
            && self.recorder.segments.len() != previous
        {
            let index = self.recorder.segments.len();
            self.send(json!({"type": "record.segment", "index": index}))
                .await?;
        }
        if let Some(result) = result {
            self.stopped(result).await?;
        }
        Ok(())
    }

    async fn text(&mut self, raw: &str) -> Result<(), End> {
        if pycompat::py_len(raw) > MAX_CONTROL_CHARS {
            return Err(close("Control message too large"));
        }
        // json.loads(str): no byte-order mark handling, unlike HTTP bodies.
        let command: Value = serde_json::from_str(raw).map_err(|_| close("Invalid JSON"))?;
        let command = command
            .as_object()
            .ok_or_else(|| close("Invalid command"))?;
        match command.get("type").and_then(Value::as_str) {
            Some("ping") => self.send(json!({"type": "pong"})).await,
            Some("record.start") => {
                let start = StartCommand::parse(command, self.recorder.session_id.is_some())?;
                self.pacer = (start.version == 2).then(|| VideoPacer::new(start.fps));
                self.recorder = ContinuousRecorder::new(
                    self.state.media.root.join("videos"),
                    self.state.media.recorder.clone(),
                    Options {
                        segment_seconds: start.segment_seconds,
                        duration_seconds: start.duration_seconds,
                        audio: start.audio,
                        capture_timed: start.version == 2,
                    },
                );
                let id = self.recorder.start(start.fps).await?;
                self.send(json!({"type": "record.started", "id": id})).await
            }
            Some("record.stop") => {
                let result = self.recorder.stop(false).await?;
                self.stopped(result).await
            }
            _ => Err(close("Unknown command")),
        }
    }
}

/// Re-encodes a frame on a blocking thread (`validated_frame`).
async fn validated(data: Bytes) -> Result<Bytes, End> {
    tokio::task::spawn_blocking(move || photo::validated_frame(&data))
        .await
        .ok()
        .flatten()
        .map(Bytes::from)
        .ok_or_else(|| close("Invalid frame"))
}

#[derive(Debug, PartialEq, Eq)]
pub struct StartCommand {
    pub fps: u32,
    pub segment_seconds: u32,
    pub duration_seconds: Option<u32>,
    pub audio: bool,
    pub version: u32,
}

/// Python `type(value) is int and low <= value <= high` on a JSON value.
fn int_in(value: &Value, low: u32, high: u32) -> Option<u32> {
    value
        .as_i64()
        .filter(|n| (i64::from(low)..=i64::from(high)).contains(n))
        .map(|n| n as u32)
}

impl StartCommand {
    /// Validation in Python's order: fps, duration, segment, active session,
    /// audio, version. A field given as `null` is invalid except
    /// `duration_seconds` (Python `dict.get` only defaults a missing key).
    pub fn parse(
        command: &serde_json::Map<String, Value>,
        active: bool,
    ) -> Result<Self, &'static str> {
        let fps = match command.get("fps") {
            None => 10,
            Some(v) => int_in(v, 1, 30).ok_or("Invalid fps")?,
        };
        let duration_seconds = match command.get("duration_seconds") {
            None | Some(Value::Null) => None,
            Some(v) => Some(int_in(v, 1, 86400).ok_or("Invalid duration")?),
        };
        let segment_seconds = match command.get("segment_seconds") {
            None => 600,
            Some(v) => int_in(v, 1, 600).ok_or("Invalid segment")?,
        };
        if active {
            return Err("Recording already active");
        }
        let audio = match command.get("audio") {
            None => false,
            Some(Value::Bool(b)) => *b,
            Some(_) => return Err("Invalid audio preference"),
        };
        let version = match command.get("version") {
            None => 1,
            Some(v) => int_in(v, 1, 2).ok_or("Unsupported recording protocol")?,
        };
        Ok(Self {
            fps,
            segment_seconds,
            duration_seconds,
            audio,
            version,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(text: &str) -> Result<StartCommand, &'static str> {
        let value: Value = serde_json::from_str(text).unwrap();
        StartCommand::parse(value.as_object().unwrap(), false)
    }

    #[test]
    fn start_command_validation_matches_python() {
        assert_eq!(
            parse(r#"{"type":"record.start"}"#),
            Ok(StartCommand {
                fps: 10,
                segment_seconds: 600,
                duration_seconds: None,
                audio: false,
                version: 1
            })
        );
        assert_eq!(
            parse(
                r#"{"fps":30,"segment_seconds":1,"duration_seconds":86400,"audio":true,"version":2}"#
            ),
            Ok(StartCommand {
                fps: 30,
                segment_seconds: 1,
                duration_seconds: Some(86400),
                audio: true,
                version: 2
            })
        );
        assert_eq!(
            parse(r#"{"duration_seconds":null}"#)
                .unwrap()
                .duration_seconds,
            None
        );
        for bad in [
            r#"{"fps":0}"#,
            r#"{"fps":31}"#,
            r#"{"fps":10.0}"#,
            r#"{"fps":true}"#,
            r#"{"fps":null}"#,
            r#"{"fps":"10"}"#,
            r#"{"duration_seconds":0}"#,
            r#"{"duration_seconds":86401}"#,
            r#"{"duration_seconds":1.5}"#,
            r#"{"segment_seconds":0}"#,
            r#"{"segment_seconds":601}"#,
            r#"{"segment_seconds":null}"#,
            r#"{"audio":1}"#,
            r#"{"audio":null}"#,
            r#"{"version":3}"#,
            r#"{"version":null}"#,
            r#"{"version":2.0}"#,
            r#"{"fps":99999999999999999999999}"#,
        ] {
            assert!(parse(bad).is_err(), "{bad}");
        }
        // The active-session check comes after fps/duration/segment and before audio/version.
        let value: Value = serde_json::from_str(r#"{"fps":0}"#).unwrap();
        assert_eq!(
            StartCommand::parse(value.as_object().unwrap(), true),
            Err("Invalid fps")
        );
        let value: Value = serde_json::from_str(r#"{"version":9}"#).unwrap();
        assert_eq!(
            StartCommand::parse(value.as_object().unwrap(), true),
            Err("Recording already active")
        );
    }
}
