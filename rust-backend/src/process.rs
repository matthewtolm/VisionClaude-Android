//! FFmpeg/ffprobe invocation: `subprocess.run(..., timeout=...)` semantics on
//! `tokio::process`. Arguments are passed as a vector (no shell), the child is
//! killed and reaped on timeout, and `kill_on_drop` covers cancellation.

use std::ffi::OsString;
use std::io;
use std::process::Stdio;
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio::process::Command;

#[derive(Debug)]
pub enum RunError {
    /// Could not start the program (Python `OSError`).
    Spawn(io::Error),
    /// Deadline passed; the child was killed (`TimeoutExpired`).
    Timeout,
    /// Nonzero exit (`CalledProcessError`).
    Status,
    /// Reading output or waiting failed.
    Io(io::Error),
}

pub struct Run {
    program: &'static str,
    args: Vec<OsString>,
    timeout: Duration,
    capture_stdout: bool,
    inherit_stderr: bool,
}

impl Run {
    pub fn new(program: &'static str, timeout: Duration) -> Self {
        Self {
            program,
            args: Vec::new(),
            timeout,
            capture_stdout: false,
            inherit_stderr: false,
        }
    }

    pub fn arg(mut self, arg: impl Into<OsString>) -> Self {
        self.args.push(arg.into());
        self
    }

    pub fn args<I: IntoIterator<Item = S>, S: Into<OsString>>(mut self, args: I) -> Self {
        self.args.extend(args.into_iter().map(Into::into));
        self
    }

    /// `check_output`: capture stdout, leave stderr attached to the server's.
    pub fn capture(mut self) -> Self {
        self.capture_stdout = true;
        self.inherit_stderr = true;
        self
    }

    /// Runs to completion; success requires exit status 0.
    pub async fn output(self) -> Result<Vec<u8>, RunError> {
        let mut child = Command::new(self.program)
            .args(&self.args)
            .stdin(Stdio::null())
            .stdout(if self.capture_stdout {
                Stdio::piped()
            } else {
                Stdio::null()
            })
            .stderr(if self.inherit_stderr {
                Stdio::inherit()
            } else {
                Stdio::null()
            })
            .kill_on_drop(true)
            .spawn()
            .map_err(RunError::Spawn)?;
        let mut stdout = child.stdout.take();
        let outcome = tokio::time::timeout(self.timeout, async {
            let mut buffer = Vec::new();
            if let Some(out) = stdout.as_mut() {
                out.read_to_end(&mut buffer).await?;
            }
            let status = child.wait().await?;
            Ok::<_, io::Error>((buffer, status))
        })
        .await;
        match outcome {
            Ok(Ok((buffer, status))) if status.success() => Ok(buffer),
            Ok(Ok(_)) => Err(RunError::Status),
            Ok(Err(e)) => Err(RunError::Io(e)),
            Err(_) => {
                let _ = child.start_kill();
                let _ = child.wait().await;
                Err(RunError::Timeout)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn status_output_and_timeout() {
        let out = Run::new("sh", Duration::from_secs(5))
            .args(["-c", "printf hello"])
            .capture()
            .output()
            .await
            .unwrap();
        assert_eq!(out, b"hello");
        assert!(matches!(
            Run::new("sh", Duration::from_secs(5))
                .args(["-c", "exit 3"])
                .output()
                .await,
            Err(RunError::Status)
        ));
        let started = std::time::Instant::now();
        assert!(matches!(
            Run::new("sleep", Duration::from_millis(200))
                .arg("30")
                .output()
                .await,
            Err(RunError::Timeout)
        ));
        assert!(started.elapsed() < Duration::from_secs(5));
        assert!(matches!(
            Run::new("visionclaude-no-such-program", Duration::from_secs(1))
                .output()
                .await,
            Err(RunError::Spawn(_))
        ));
    }
}
