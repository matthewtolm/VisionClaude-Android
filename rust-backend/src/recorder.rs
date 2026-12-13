//! Segmented recording engine, ported from `media/recorder.py`,
//! `media/audio_mux.py` and `media/continuous_recorder.py`. On-disk layout,
//! FFmpeg arguments, limits, manifest format and status values are identical,
//! so either backend can read the other's recordings.
//!
//! Design difference: Python writes each JPEG to the encoder's stdin with a
//! blocking call on a worker thread. Here frames go through a bounded channel
//! to a dedicated writer task, so a slow encoder applies backpressure to the
//! WebSocket loop (which stops reading, so TCP pushes back on the client)
//! without blocking a runtime thread or buffering without bound. A stalled
//! encoder is reported after `WRITE_TIMEOUT` instead of blocking forever.

use crate::files;
use crate::process::{Run, RunError};
use crate::timeline::{AudioBuffer, SAMPLE_RATE};
use axum::body::Bytes;
use std::io;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncWriteExt;
use tokio::process::{Child, Command};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;

pub const MAX_SEGMENT_FRAMES: u64 = 18000;
pub const MAX_FRAME_BYTES: usize = 8 * 1024 * 1024;
pub const ENCODER_QUEUE: usize = 4;
pub const WRITE_TIMEOUT: Duration = Duration::from_secs(20);
pub const STOP_TIMEOUT: Duration = Duration::from_secs(20);
pub const MUX_TIMEOUT: Duration = Duration::from_secs(180);
pub const MAX_PCM_BYTES: u64 = SAMPLE_RATE * 2 * 600;
pub const SPACE_MARGIN: u64 = 536_870_912;
pub const DEFAULT_RESERVE: u64 = 1024 * 1024 * 1024;

/// Python exception classes the transport distinguishes.
#[derive(Debug)]
pub enum RecError {
    Value(&'static str),
    Runtime(&'static str),
    Io(io::Error),
}

impl std::fmt::Display for RecError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            RecError::Value(m) | RecError::Runtime(m) => f.write_str(m),
            RecError::Io(e) => write!(f, "{e}"),
        }
    }
}

impl From<io::Error> for RecError {
    fn from(e: io::Error) -> Self {
        RecError::Io(e)
    }
}

type Result<T> = std::result::Result<T, RecError>;

// ---------------------------------------------------------------------------
// Recorder: one FFmpeg encoder per segment
// ---------------------------------------------------------------------------

struct Active {
    id: String,
    child: Child,
    queue: mpsc::Sender<Bytes>,
    writer: JoinHandle<io::Result<()>>,
}

pub struct Recorder {
    directory: PathBuf,
    active: Option<Active>,
    pub frames: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Segment {
    pub id: String,
    pub frames: u64,
    pub audio: Option<bool>,
    pub audio_error: bool,
}

impl Segment {
    pub fn to_json(&self) -> serde_json::Value {
        let mut value = serde_json::json!({"id": self.id, "frames": self.frames});
        if let Some(audio) = self.audio {
            value["audio"] = audio.into();
        }
        if self.audio_error {
            value["audio_error"] = true.into();
        }
        value
    }

    /// `json.dumps` text of the Python dict (key order id, frames, audio, audio_error).
    fn py_json(&self) -> String {
        let mut out = format!(
            "{{\"id\": {}, \"frames\": {}",
            files::py_json_str(&self.id),
            self.frames
        );
        if let Some(audio) = self.audio {
            out.push_str(&format!(", \"audio\": {audio}"));
        }
        if self.audio_error {
            out.push_str(", \"audio_error\": true");
        }
        out.push('}');
        out
    }
}

fn encoder_args(fps: u32, target: &Path) -> Vec<std::ffi::OsString> {
    let fps = fps.to_string();
    let mut args: Vec<std::ffi::OsString> = [
        "-nostdin",
        "-loglevel",
        "error",
        "-n",
        "-f",
        "image2pipe",
        "-framerate",
        &fps,
        "-vcodec",
        "mjpeg",
        "-i",
        "pipe:0",
        "-an",
        "-vf",
        "scale=trunc(iw/2)*2:trunc(ih/2)*2",
        "-c:v",
        "libx264",
        "-preset",
        "veryfast",
        "-pix_fmt",
        "yuv420p",
        "-movflags",
        "+faststart",
        "-fs",
        "536870912",
    ]
    .iter()
    .map(Into::into)
    .collect();
    args.push(target.into());
    args
}

impl Recorder {
    pub fn new(directory: PathBuf) -> Self {
        Self {
            directory,
            active: None,
            frames: 0,
        }
    }

    pub fn is_running(&self) -> bool {
        self.active.is_some()
    }

    pub fn start(&mut self, fps: u32) -> Result<String> {
        if !(1..=30).contains(&fps) {
            return Err(RecError::Value("Invalid frame rate"));
        }
        if self.active.is_some() {
            return Err(RecError::Runtime("Recording already active"));
        }
        files::mkdir_p(&self.directory, 0o700)?;
        let id = uuid::Uuid::new_v4().to_string();
        let target = self.directory.join(format!("{id}.partial.mp4"));
        let mut child = Command::new("ffmpeg")
            .args(encoder_args(fps, &target))
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()?;
        let mut stdin = child.stdin.take().expect("piped stdin");
        let (queue, mut frames) = mpsc::channel::<Bytes>(ENCODER_QUEUE);
        let writer = tokio::spawn(async move {
            while let Some(frame) = frames.recv().await {
                stdin.write_all(&frame).await?;
            }
            stdin.shutdown().await
        });
        self.active = Some(Active {
            id: id.clone(),
            child,
            queue,
            writer,
        });
        self.frames = 0;
        Ok(id)
    }

    pub async fn append(&mut self, jpeg: Bytes) -> Result<()> {
        if !(4..=MAX_FRAME_BYTES).contains(&jpeg.len()) {
            return Err(RecError::Value("Invalid frame size"));
        }
        if !jpeg.starts_with(b"\xff\xd8") || !jpeg.ends_with(b"\xff\xd9") {
            return Err(RecError::Value("Invalid JPEG markers"));
        }
        let Some(active) = self.active.as_mut() else {
            return Err(RecError::Runtime("No running recorder"));
        };
        if !matches!(active.child.try_wait(), Ok(None)) {
            return Err(RecError::Runtime("No running recorder"));
        }
        if self.frames >= MAX_SEGMENT_FRAMES {
            return Err(RecError::Runtime("Frame limit reached; stop recording"));
        }
        match tokio::time::timeout(WRITE_TIMEOUT, active.queue.send(jpeg)).await {
            Ok(Ok(())) => {}
            // The writer stopped: the encoder closed its input (Python: BrokenPipeError).
            Ok(Err(_)) => return Err(RecError::Io(io::ErrorKind::BrokenPipe.into())),
            Err(_) => return Err(RecError::Runtime("Encoder stalled")),
        }
        self.frames += 1;
        Ok(())
    }

    pub async fn stop(&mut self) -> Result<Segment> {
        let Some(active) = self.active.take() else {
            return Err(RecError::Runtime("No active recording"));
        };
        let frames = std::mem::take(&mut self.frames);
        let partial = self.directory.join(format!("{}.partial.mp4", active.id));
        let result = self.finish(active, frames, &partial).await;
        let _ = files::remove_missing_ok(&partial);
        result
    }

    async fn finish(&self, active: Active, frames: u64, partial: &Path) -> Result<Segment> {
        let Active {
            id,
            mut child,
            queue,
            writer,
        } = active;
        drop(queue);
        // Draining the queue and closing stdin are inside the same deadline
        // as Python's `process.wait(timeout=20)`.
        let outcome = tokio::time::timeout(STOP_TIMEOUT, async {
            let _ = writer.await;
            child.wait().await
        })
        .await;
        let status = match outcome {
            Ok(status) => status?,
            Err(_) => {
                let _ = child.start_kill();
                let _ = child.wait().await;
                return Err(RecError::Runtime("Encoder timed out"));
            }
        };
        if !status.success() || frames == 0 || !files::is_file(partial) {
            return Err(RecError::Runtime("Recording failed"));
        }
        std::fs::rename(partial, self.directory.join(format!("{id}.mp4")))?;
        Ok(Segment {
            id,
            frames,
            audio: None,
            audio_error: false,
        })
    }
}

// ---------------------------------------------------------------------------
// SegmentAudio: per-segment 24 kHz mono s16le sidecar, muxed as AAC
// ---------------------------------------------------------------------------

pub struct SegmentAudio {
    pub path: PathBuf,
    pub samples: u64,
    file: Option<tokio::fs::File>,
}

impl SegmentAudio {
    pub async fn create(path: PathBuf) -> Result<Self> {
        let file = tokio::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&path)
            .await?;
        Ok(Self {
            path,
            samples: 0,
            file: Some(file),
        })
    }

    pub async fn append(&mut self, pcm: &[u8], offset_samples: u64) -> Result<()> {
        if pcm.is_empty() || !pcm.len().is_multiple_of(2) || pcm.len() as u64 > SAMPLE_RATE * 2 {
            return Err(RecError::Value("Invalid PCM chunk"));
        }
        if offset_samples < self.samples {
            return Err(RecError::Value("Overlapping audio"));
        }
        let end = offset_samples + (pcm.len() / 2) as u64;
        if end * 2 > MAX_PCM_BYTES {
            return Err(RecError::Value("Audio segment limit"));
        }
        let file = self
            .file
            .as_mut()
            .ok_or_else(|| io::Error::other("closed audio sidecar"))?;
        let mut gap = offset_samples - self.samples;
        let silence = vec![0u8; (SAMPLE_RATE * 2) as usize];
        while gap > 0 {
            let count = gap.min(SAMPLE_RATE);
            file.write_all(&silence[..(count * 2) as usize]).await?;
            gap -= count;
        }
        file.write_all(pcm).await?;
        self.samples = end;
        Ok(())
    }

    pub async fn close(&mut self) {
        if let Some(mut file) = self.file.take() {
            let _ = file.flush().await;
        }
    }

    /// Replaces `video` with a copy that carries the AAC track.
    /// `Ok(false)` when no audio arrived.
    pub async fn mux(&mut self, video: &Path) -> Result<bool> {
        self.close().await;
        if self.samples == 0 {
            files::remove_missing_ok(&self.path)?;
            return Ok(false);
        }
        let output = video.with_extension("audio.partial.mp4");
        let result = self.mux_into(video, &output).await;
        let _ = files::remove_missing_ok(&output);
        result
    }

    async fn mux_into(&self, video: &Path, output: &Path) -> Result<bool> {
        let rate = SAMPLE_RATE.to_string();
        Run::new("ffmpeg", MUX_TIMEOUT)
            .args(["-nostdin", "-v", "error", "-n", "-i"])
            .arg(video)
            .args(["-f", "s16le", "-ar", &rate, "-ac", "1", "-i"])
            .arg(&self.path)
            .args([
                "-map",
                "0:v:0",
                "-map",
                "1:a:0",
                "-c:v",
                "copy",
                "-c:a",
                "aac",
                "-b:a",
                "96k",
                "-af",
                "apad",
                "-shortest",
                "-movflags",
                "+faststart",
            ])
            .arg(output)
            .output()
            .await
            .map_err(|e| match e {
                RunError::Spawn(e) | RunError::Io(e) => RecError::Io(e),
                RunError::Timeout | RunError::Status => RecError::Runtime("Audio mux failed"),
            })?;
        match std::fs::metadata(output) {
            Ok(meta) if meta.is_file() && meta.len() > 0 => {}
            _ => return Err(RecError::Runtime("Empty mux output")),
        }
        std::fs::rename(output, video)?;
        std::fs::remove_file(&self.path)?;
        Ok(true)
    }
}

// ---------------------------------------------------------------------------
// ContinuousRecorder: session, segment rotation, manifest
// ---------------------------------------------------------------------------

pub type Clock = Arc<dyn Fn() -> f64 + Send + Sync>;
pub type FreeSpace = Arc<dyn Fn(&Path) -> io::Result<u64> + Send + Sync>;

/// Process-wide recorder configuration (tests inject the clock and disk probe).
#[derive(Clone)]
pub struct RecorderConfig {
    pub reserve_bytes: u64,
    pub clock: Clock,
    pub free_space: FreeSpace,
}

impl Default for RecorderConfig {
    fn default() -> Self {
        let origin = std::time::Instant::now();
        Self {
            reserve_bytes: DEFAULT_RESERVE,
            clock: Arc::new(move || origin.elapsed().as_secs_f64()),
            free_space: Arc::new(|path| files::disk_usage(path).map(|u| u.free)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Stopped {
    pub id: String,
    pub segments: Vec<Segment>,
    pub partial: bool,
}

impl Stopped {
    /// `{"type": "record.stopped", **result}`
    pub fn message(&self) -> serde_json::Value {
        serde_json::json!({
            "type": "record.stopped",
            "id": self.id,
            "segments": self.segments.iter().map(Segment::to_json).collect::<Vec<_>>(),
            "partial": self.partial,
        })
    }
}

pub struct Options {
    pub segment_seconds: u32,
    pub duration_seconds: Option<u32>,
    pub audio: bool,
    pub capture_timed: bool,
}

impl Default for Options {
    fn default() -> Self {
        Self {
            segment_seconds: 600,
            duration_seconds: None,
            audio: false,
            capture_timed: false,
        }
    }
}

pub struct ContinuousRecorder {
    directory: PathBuf,
    config: RecorderConfig,
    segment_seconds: u32,
    duration_seconds: Option<u32>,
    capture_timed: bool,
    pub audio_enabled: bool,
    recorder: Recorder,
    pub session_id: Option<String>,
    pub segments: Vec<Segment>,
    fps: u32,
    total_frames: u64,
    audio: Option<SegmentAudio>,
    audio_buffer: Option<AudioBuffer>,
    started: f64,
    segment_started: f64,
}

impl ContinuousRecorder {
    pub fn new(directory: PathBuf, config: RecorderConfig, options: Options) -> Self {
        assert!(
            (1..=600).contains(&options.segment_seconds),
            "validated by the caller"
        );
        let audio_buffer = (options.audio && options.capture_timed)
            .then(|| AudioBuffer::new(options.segment_seconds));
        Self {
            recorder: Recorder::new(directory.clone()),
            directory,
            config,
            segment_seconds: options.segment_seconds,
            duration_seconds: options.duration_seconds,
            capture_timed: options.capture_timed,
            audio_enabled: options.audio,
            session_id: None,
            segments: Vec::new(),
            fps: 10,
            total_frames: 0,
            audio: None,
            audio_buffer,
            started: 0.0,
            segment_started: 0.0,
        }
    }

    async fn open_audio(&mut self) -> Result<()> {
        if self.audio_enabled {
            let path = self.directory.join(format!("{}.pcm", uuid::Uuid::new_v4()));
            self.audio = Some(SegmentAudio::create(path).await?);
        }
        Ok(())
    }

    /// v1 `PCM1`: sample offset relative to the current segment.
    pub async fn append_audio(&mut self, pcm: &[u8], offset_samples: u64) -> Result<()> {
        match (&self.session_id, self.audio.as_mut()) {
            (Some(_), Some(audio)) => audio.append(pcm, offset_samples).await,
            _ => Err(RecError::Value("Audio not enabled")),
        }
    }

    /// v2 `PCM2`: absolute capture timestamp, staged until video reaches it.
    pub async fn append_timestamped_audio(&mut self, timestamp_us: u64, pcm: &[u8]) -> Result<()> {
        let current = self.segments.len();
        match (&self.session_id, self.audio_buffer.as_mut()) {
            (Some(_), Some(buffer)) => buffer
                .push(timestamp_us, pcm, current)
                .map_err(RecError::Value)?,
            _ => return Err(RecError::Value("Timestamped audio not enabled")),
        }
        self.flush_audio().await
    }

    async fn flush_audio(&mut self) -> Result<()> {
        let (Some(buffer), Some(audio)) = (self.audio_buffer.as_mut(), self.audio.as_mut()) else {
            return Ok(());
        };
        let through =
            u128::from(self.recorder.frames) * u128::from(SAMPLE_RATE) / u128::from(self.fps);
        for (offset, pcm) in buffer.drain(self.segments.len(), through) {
            let skip = u128::from(audio.samples).saturating_sub(offset);
            if skip < (pcm.len() / 2) as u128 {
                let skip = skip as usize;
                audio
                    .append(&pcm[skip * 2..], (offset + skip as u128) as u64)
                    .await?;
            }
        }
        Ok(())
    }

    async fn finish_segment(&mut self) -> Result<Segment> {
        let flushed = self.flush_audio().await;
        let mut audio = self.audio.take();
        let result = async {
            flushed?;
            let mut segment = self.recorder.stop().await?;
            if let Some(audio) = audio.as_mut() {
                let video = self.directory.join(format!("{}.mp4", segment.id));
                match audio.mux(&video).await {
                    Ok(muxed) => segment.audio = Some(muxed),
                    Err(RecError::Value(e)) => return Err(RecError::Value(e)),
                    Err(_) => {
                        segment.audio = Some(false);
                        segment.audio_error = true;
                    }
                }
            }
            Ok(segment)
        }
        .await;
        if let Some(mut audio) = audio {
            audio.close().await;
            let _ = files::remove_missing_ok(&audio.path);
        }
        result
    }

    fn manifest_text(&self, status: &str) -> String {
        let segments: Vec<String> = self.segments.iter().map(Segment::py_json).collect();
        format!(
            "{{\"id\": {}, \"status\": {}, \"segments\": [{}]}}",
            files::py_json_str(self.session_id.as_deref().unwrap_or_default()),
            files::py_json_str(status),
            segments.join(", ")
        )
    }

    async fn persist(&self, status: &str) -> Result<()> {
        let id = self.session_id.clone().unwrap_or_default();
        let target = self.directory.join(format!("{id}.session.json"));
        let temporary = self.directory.join(format!("{id}.session.tmp"));
        let text = self.manifest_text(status);
        tokio::task::spawn_blocking(move || {
            files::write_atomic(&target, &temporary, text.as_bytes())
        })
        .await
        .map_err(|_| io::Error::other("persist task failed"))??;
        Ok(())
    }

    fn space(&self) -> Result<bool> {
        let free = (self.config.free_space)(&self.directory)?;
        Ok(free >= self.config.reserve_bytes + SPACE_MARGIN)
    }

    pub async fn start(&mut self, fps: u32) -> Result<String> {
        if self.session_id.is_some() {
            return Err(RecError::Runtime("Session active"));
        }
        files::mkdir_p(&self.directory, 0o777)?;
        if !self.space()? {
            return Err(RecError::Runtime("Insufficient storage"));
        }
        self.fps = fps;
        self.total_frames = 0;
        self.recorder.start(fps)?;
        let id = uuid::Uuid::new_v4().to_string();
        self.session_id = Some(id.clone());
        self.segments.clear();
        self.started = (self.config.clock)();
        self.segment_started = self.started;
        self.open_audio().await?;
        self.persist("recording").await?;
        Ok(id)
    }

    /// Appends one (already validated) frame; `Some` when the session ended
    /// because of the duration limit or low disk space.
    pub async fn append(&mut self, jpeg: Bytes) -> Result<Option<Stopped>> {
        if self.session_id.is_none() {
            return Err(RecError::Runtime("No session"));
        }
        let now = (self.config.clock)();
        if let Some(limit) = self.duration_seconds {
            let elapsed = if self.capture_timed {
                self.total_frames as f64 / f64::from(self.fps)
            } else {
                now - self.started
            };
            if elapsed >= f64::from(limit) {
                return self.stop(false).await.map(Some);
            }
        }
        if !self.space()? {
            return self.stop(false).await.map(Some);
        }
        let per_segment =
            MAX_SEGMENT_FRAMES.min(u64::from(self.fps) * u64::from(self.segment_seconds));
        if self.recorder.frames > 0
            && ((!self.capture_timed
                && now - self.segment_started >= f64::from(self.segment_seconds))
                || self.recorder.frames >= per_segment)
        {
            let segment = self.finish_segment().await?;
            self.segments.push(segment);
            self.persist("recording").await?;
            self.recorder.start(self.fps)?;
            self.open_audio().await?;
            self.segment_started = now;
        }
        self.recorder.append(jpeg).await?;
        self.total_frames += 1;
        self.flush_audio().await?;
        Ok(None)
    }

    pub async fn stop(&mut self, interrupted: bool) -> Result<Stopped> {
        let Some(id) = self.session_id.clone() else {
            return Err(RecError::Runtime("No session"));
        };
        let result = self.stop_inner(&id, interrupted).await;
        self.session_id = None;
        result
    }

    async fn stop_inner(&mut self, id: &str, interrupted: bool) -> Result<Stopped> {
        if self.recorder.is_running() {
            match self.finish_segment().await {
                Ok(segment) => self.segments.push(segment),
                Err(RecError::Value(e)) => return Err(RecError::Value(e)),
                Err(_) => {
                    self.persist("partial").await?;
                    return Ok(Stopped {
                        id: id.to_owned(),
                        segments: self.segments.clone(),
                        partial: true,
                    });
                }
            }
        }
        self.persist(if interrupted {
            "interrupted"
        } else {
            "completed"
        })
        .await?;
        Ok(Stopped {
            id: id.to_owned(),
            segments: self.segments.clone(),
            partial: false,
        })
    }
}

#[cfg(test)]
pub mod tests {
    use super::*;
    use std::sync::Mutex;

    pub fn have_ffmpeg() -> bool {
        std::process::Command::new("ffmpeg")
            .arg("-version")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false)
    }

    pub fn temp_dir(label: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("vc-{label}-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    pub fn frame() -> Bytes {
        Bytes::from(crate::photo::validated_frame(&crate::vision::tests::jpeg(64, 48)).unwrap())
    }

    fn config(clock: Arc<Mutex<f64>>) -> RecorderConfig {
        RecorderConfig {
            reserve_bytes: 0,
            clock: Arc::new(move || *clock.lock().unwrap()),
            free_space: Arc::new(|_| Ok(u64::MAX)),
        }
    }

    fn manifest(dir: &Path, id: &str) -> serde_json::Value {
        serde_json::from_slice(&std::fs::read(dir.join(format!("{id}.session.json"))).unwrap())
            .unwrap()
    }

    #[test]
    fn manifest_text_matches_python_json_dumps() {
        let mut r = ContinuousRecorder::new(
            PathBuf::from("/nonexistent"),
            RecorderConfig::default(),
            Options::default(),
        );
        r.session_id = Some("s".into());
        assert_eq!(
            r.manifest_text("recording"),
            r#"{"id": "s", "status": "recording", "segments": []}"#
        );
        r.segments = vec![
            Segment {
                id: "a".into(),
                frames: 10,
                audio: None,
                audio_error: false,
            },
            Segment {
                id: "b".into(),
                frames: 2,
                audio: Some(false),
                audio_error: true,
            },
        ];
        assert_eq!(
            r.manifest_text("completed"),
            r#"{"id": "s", "status": "completed", "segments": [{"id": "a", "frames": 10}, {"id": "b", "frames": 2, "audio": false, "audio_error": true}]}"#
        );
    }

    #[tokio::test]
    async fn segment_audio_offsets() {
        let dir = temp_dir("audio");
        let mut a = SegmentAudio::create(dir.join("audio.pcm")).await.unwrap();
        a.append(&b"\x01\x00".repeat(10), 5).await.unwrap();
        assert!(matches!(
            a.append(b"\x00\x00", 0).await,
            Err(RecError::Value("Overlapping audio"))
        ));
        assert!(matches!(
            a.append(b"", 100).await,
            Err(RecError::Value("Invalid PCM chunk"))
        ));
        assert!(matches!(
            a.append(b"\x00", 100).await,
            Err(RecError::Value("Invalid PCM chunk"))
        ));
        assert!(matches!(
            a.append(&[0; 2], 600 * 24000).await,
            Err(RecError::Value("Audio segment limit"))
        ));
        a.close().await;
        let mut expected = vec![0u8; 10];
        expected.extend(b"\x01\x00".repeat(10));
        assert_eq!(std::fs::read(dir.join("audio.pcm")).unwrap(), expected);
        // Exclusive create, like Python's "xb".
        assert!(SegmentAudio::create(dir.join("audio.pcm")).await.is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn recorder_rejects_invalid_frames_and_double_start() {
        if !have_ffmpeg() {
            return;
        }
        let dir = temp_dir("rec");
        let mut r = Recorder::new(dir.clone());
        assert!(matches!(r.start(0), Err(RecError::Value(_))));
        assert!(matches!(
            r.append(frame()).await,
            Err(RecError::Runtime("No running recorder"))
        ));
        let id = r.start(10).unwrap();
        assert!(matches!(r.start(10), Err(RecError::Runtime(_))));
        assert!(matches!(
            r.append(Bytes::from_static(b"\xff\xd8")).await,
            Err(RecError::Value("Invalid frame size"))
        ));
        assert!(matches!(
            r.append(Bytes::from_static(b"abcdef")).await,
            Err(RecError::Value("Invalid JPEG markers"))
        ));
        for _ in 0..10 {
            r.append(frame()).await.unwrap();
        }
        let segment = r.stop().await.unwrap();
        assert_eq!((segment.id.as_str(), segment.frames), (id.as_str(), 10));
        assert!(
            std::fs::metadata(dir.join(format!("{id}.mp4")))
                .unwrap()
                .len()
                > 0
        );
        assert!(!dir.join(format!("{id}.partial.mp4")).exists());
        assert!(matches!(r.stop().await, Err(RecError::Runtime(_))));
        // A segment without frames fails and leaves no partial file behind.
        let id = r.start(10).unwrap();
        assert!(matches!(
            r.stop().await,
            Err(RecError::Runtime("Recording failed"))
        ));
        assert!(!dir.join(format!("{id}.partial.mp4")).exists());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn rotation_duration_and_manifest() {
        if !have_ffmpeg() {
            return;
        }
        // Mirrors media/test_continuous_recorder.py.
        let dir = temp_dir("cont");
        let now = Arc::new(Mutex::new(0.0));
        let mut r = ContinuousRecorder::new(
            dir.clone(),
            config(now.clone()),
            Options {
                segment_seconds: 1,
                duration_seconds: Some(3),
                ..Options::default()
            },
        );
        let id = r.start(10).await.unwrap();
        assert!(matches!(
            r.start(10).await,
            Err(RecError::Runtime("Session active"))
        ));
        assert_eq!(manifest(&dir, &id)["status"], "recording");
        assert!(r.append(frame()).await.unwrap().is_none());
        *now.lock().unwrap() = 1.0;
        assert!(r.append(frame()).await.unwrap().is_none());
        assert_eq!(manifest(&dir, &id)["segments"].as_array().unwrap().len(), 1);
        *now.lock().unwrap() = 3.0;
        let stopped = r.append(frame()).await.unwrap().unwrap();
        assert!(!stopped.partial);
        assert_eq!(stopped.segments.len(), 2);
        assert!(r.session_id.is_none());
        let saved = manifest(&dir, &id);
        assert_eq!(saved["status"], "completed");
        assert_eq!(
            saved["segments"],
            serde_json::Value::Array(stopped.segments.iter().map(Segment::to_json).collect())
        );
        assert!(!dir.join(format!("{id}.session.tmp")).exists());
        assert!(matches!(
            r.append(frame()).await,
            Err(RecError::Runtime("No session"))
        ));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn capture_timed_rotation_and_interrupt() {
        if !have_ffmpeg() {
            return;
        }
        // Mirrors media/test_capture_rotation.py: rotation by frame count only.
        let dir = temp_dir("timed");
        let now = Arc::new(Mutex::new(0.0));
        let mut r = ContinuousRecorder::new(
            dir.clone(),
            config(now.clone()),
            Options {
                segment_seconds: 1,
                capture_timed: true,
                ..Options::default()
            },
        );
        let id = r.start(2).await.unwrap();
        for _ in 0..3 {
            *now.lock().unwrap() += 5.0;
            assert!(r.append(frame()).await.unwrap().is_none());
        }
        let stopped = r.stop(true).await.unwrap();
        assert_eq!(
            stopped
                .segments
                .iter()
                .map(|s| s.frames)
                .collect::<Vec<_>>(),
            vec![2, 1]
        );
        assert_eq!(manifest(&dir, &id)["status"], "interrupted");
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn timestamped_audio_is_muxed_per_segment() {
        if !have_ffmpeg() {
            return;
        }
        let dir = temp_dir("taudio");
        let now = Arc::new(Mutex::new(0.0));
        let mut r = ContinuousRecorder::new(
            dir.clone(),
            config(now),
            Options {
                segment_seconds: 1,
                audio: true,
                capture_timed: true,
                ..Options::default()
            },
        );
        r.start(10).await.unwrap();
        for i in 0..20u64 {
            r.append_timestamped_audio(i * 100_000, &[0; 4800])
                .await
                .unwrap();
            assert!(r.append(frame()).await.unwrap().is_none());
        }
        let stopped = r.stop(false).await.unwrap();
        assert_eq!(
            stopped
                .segments
                .iter()
                .map(|s| (s.frames, s.audio))
                .collect::<Vec<_>>(),
            vec![(10, Some(true)), (10, Some(true))]
        );
        // Sidecars are removed after muxing.
        assert!(files::glob_suffix(&dir, ".pcm").is_empty());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn partial_on_encoder_failure_and_storage_checks() {
        if !have_ffmpeg() {
            return;
        }
        let dir = temp_dir("partial");
        let now = Arc::new(Mutex::new(0.0));
        let mut r = ContinuousRecorder::new(dir.clone(), config(now.clone()), Options::default());
        let id = r.start(10).await.unwrap();
        // No frames: the encoder fails, the session is saved as partial.
        let stopped = r.stop(false).await.unwrap();
        assert!(stopped.partial && stopped.segments.is_empty());
        assert_eq!(manifest(&dir, &id)["status"], "partial");

        let full = RecorderConfig {
            free_space: Arc::new(|_| Ok(DEFAULT_RESERVE + SPACE_MARGIN - 1)),
            reserve_bytes: DEFAULT_RESERVE,
            ..config(now.clone())
        };
        let mut r = ContinuousRecorder::new(dir.clone(), full, Options::default());
        assert!(matches!(
            r.start(10).await,
            Err(RecError::Runtime("Insufficient storage"))
        ));

        // Space running out mid-session stops the recording as completed.
        let free = Arc::new(Mutex::new(u64::MAX));
        let probe = free.clone();
        let mut r = ContinuousRecorder::new(
            dir.clone(),
            RecorderConfig {
                free_space: Arc::new(move |_| Ok(*probe.lock().unwrap())),
                ..config(now)
            },
            Options::default(),
        );
        let id = r.start(10).await.unwrap();
        r.append(frame()).await.unwrap();
        *free.lock().unwrap() = 0;
        let stopped = r.append(frame()).await.unwrap().unwrap();
        assert_eq!(
            (
                stopped.partial,
                stopped.segments.len(),
                stopped.segments[0].frames
            ),
            (false, 1, 1)
        );
        assert_eq!(manifest(&dir, &id)["status"], "completed");
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[tokio::test]
    async fn v1_audio_requires_enabled_session() {
        let mut r = ContinuousRecorder::new(
            PathBuf::from("/nonexistent"),
            RecorderConfig::default(),
            Options::default(),
        );
        assert!(matches!(
            r.append_audio(&[0, 0], 0).await,
            Err(RecError::Value("Audio not enabled"))
        ));
        assert!(matches!(
            r.append_timestamped_audio(0, &[0, 0]).await,
            Err(RecError::Value(_))
        ));
        assert!(matches!(
            r.stop(false).await,
            Err(RecError::Runtime("No session"))
        ));
    }
}
