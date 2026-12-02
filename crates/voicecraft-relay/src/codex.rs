//! Local `codex app-server` JSONL client (ChatGPT credentials stay on-host).

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use serde_json::{json, Value};
use thiserror::Error;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::time::timeout;
use voicecraft_core::chatgpt_account_id;

#[derive(Debug, Error)]
pub enum CodexError {
    #[error("codex binary not found ({0})")]
    NotFound(String),
    #[error("codex exited unexpectedly")]
    Exited,
    #[error("codex did not respond in time")]
    Timeout,
    #[error("codex rejected the request")]
    Rejected,
    #[error("not logged in to Codex (run `codex login`)")]
    NotLoggedIn,
    #[error(transparent)]
    Auth(#[from] voicecraft_core::AuthError),
    #[error(transparent)]
    Io(#[from] std::io::Error),
    #[error(transparent)]
    Json(#[from] serde_json::Error),
}

pub struct CodexCredentials {
    pub token: String,
    pub account_id: String,
}

struct AppServer {
    child: Child,
    stdin: ChildStdin,
    stdout: BufReader<ChildStdout>,
}

impl AppServer {
    async fn spawn(codex_bin: &Path) -> Result<Self, CodexError> {
        let mut child = Command::new(codex_bin)
            .arg("app-server")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()
            .map_err(|e| {
                if e.kind() == std::io::ErrorKind::NotFound {
                    CodexError::NotFound(codex_bin.display().to_string())
                } else {
                    CodexError::Io(e)
                }
            })?;
        let stdin = child.stdin.take().ok_or(CodexError::Exited)?;
        let stdout = child.stdout.take().ok_or(CodexError::Exited)?;
        Ok(Self {
            child,
            stdin,
            stdout: BufReader::new(stdout),
        })
    }

    async fn send(&mut self, obj: &Value) -> Result<(), CodexError> {
        let mut line = serde_json::to_vec(obj)?;
        line.push(b'\n');
        self.stdin.write_all(&line).await?;
        self.stdin.flush().await?;
        Ok(())
    }

    async fn read_line(&mut self, deadline: Duration) -> Result<String, CodexError> {
        let mut buf = String::new();
        match timeout(deadline, self.stdout.read_line(&mut buf)).await {
            Ok(Ok(0)) => Err(CodexError::Exited),
            Ok(Ok(_)) => Ok(buf),
            Ok(Err(e)) => Err(CodexError::Io(e)),
            Err(_) => Err(CodexError::Timeout),
        }
    }

    async fn call(
        &mut self,
        id: u64,
        method: &str,
        params: Value,
        per_call: Duration,
    ) -> Result<Value, CodexError> {
        self.send(&json!({ "id": id, "method": method, "params": params }))
            .await?;
        let started = tokio::time::Instant::now();
        loop {
            let remaining = per_call
                .checked_sub(started.elapsed())
                .unwrap_or(Duration::ZERO);
            if remaining.is_zero() {
                return Err(CodexError::Timeout);
            }
            let line = self.read_line(remaining).await?;
            let msg: Value = match serde_json::from_str(line.trim()) {
                Ok(v) => v,
                Err(_) => continue,
            };
            if msg.get("id") == Some(&json!(id)) && msg.get("method").is_none() {
                if msg.get("error").is_some() {
                    return Err(CodexError::Rejected);
                }
                return Ok(msg.get("result").cloned().unwrap_or_else(|| json!({})));
            }
        }
    }
}

impl Drop for AppServer {
    fn drop(&mut self) {
        let _ = self.child.start_kill();
    }
}

/// Fetch ChatGPT bearer + account id via local Codex (token never returned to clients).
pub async fn codex_credentials(
    codex_bin: &Path,
    refresh: bool,
) -> Result<CodexCredentials, CodexError> {
    let mut server = AppServer::spawn(codex_bin).await?;
    server
        .call(
            1,
            "initialize",
            json!({
                "clientInfo": {
                    "name": "voicecraft-relay",
                    "title": "VoiceCraft Relay",
                    "version": env!("CARGO_PKG_VERSION"),
                }
            }),
            Duration::from_secs(20),
        )
        .await?;
    server.send(&json!({ "method": "initialized" })).await?;
    let status = server
        .call(
            2,
            "getAuthStatus",
            json!({ "includeToken": true, "refreshToken": refresh }),
            Duration::from_secs(20),
        )
        .await?;
    let token = status
        .get("authToken")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .ok_or(CodexError::NotLoggedIn)?
        .to_string();
    let account_id = chatgpt_account_id(&token)?;
    Ok(CodexCredentials { token, account_id })
}

pub fn resolve_codex_bin(explicit: Option<PathBuf>) -> PathBuf {
    explicit.unwrap_or_else(|| PathBuf::from("codex"))
}
