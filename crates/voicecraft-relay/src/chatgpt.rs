//! ChatGPT `backend-api/transcribe` via Codex session credentials.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use bytes::Bytes;
use reqwest::header::{HeaderMap, HeaderValue, AUTHORIZATION, CONTENT_TYPE, USER_AGENT};
use reqwest::Client;
use thiserror::Error;
use tokio::sync::Mutex;
use uuid::Uuid;
use voicecraft_core::MAX_UPLOAD_BYTES;

use crate::codex::{codex_credentials, CodexError};

const HOST: &str = "https://chatgpt.com";
const PATH: &str = "/backend-api/transcribe";

#[derive(Debug, Error)]
pub enum TranscribeError {
    #[error("recording too large (limit 20 MB)")]
    TooLarge,
    #[error("cannot reach ChatGPT")]
    Network(#[source] reqwest::Error),
    #[error("ChatGPT rejected login (run `codex login`)")]
    AuthRejected,
    #[error("transcription failed (HTTP {0})")]
    Http(u16),
    #[error("unreadable ChatGPT response")]
    BadBody,
    #[error(transparent)]
    Codex(#[from] CodexError),
}

pub struct ChatGptTranscriber {
    client: Client,
    codex_bin: PathBuf,
    /// Serialize credential refresh + upload (same as Python relay lock).
    lock: Mutex<()>,
}

impl ChatGptTranscriber {
    pub fn new(codex_bin: impl Into<PathBuf>) -> Self {
        Self {
            client: Client::builder()
                .timeout(std::time::Duration::from_secs(60))
                .build()
                .expect("reqwest client"),
            codex_bin: codex_bin.into(),
            lock: Mutex::new(()),
        }
    }

    pub async fn transcribe(
        &self,
        audio: Bytes,
        filename: &str,
        mime: &str,
    ) -> Result<String, TranscribeError> {
        if audio.len() + 1024 > MAX_UPLOAD_BYTES {
            return Err(TranscribeError::TooLarge);
        }
        let body = build_multipart_body(&audio, filename, mime);
        let content_type = body.content_type.clone();
        let bytes = body.bytes;

        let _guard = self.lock.lock().await;
        let creds = codex_credentials(&self.codex_bin, false).await?;
        let (status, data) = self
            .post(
                &creds.token,
                &creds.account_id,
                &content_type,
                bytes.clone(),
            )
            .await?;
        let (status, data) = if status == 401 {
            drop(creds);
            let creds = codex_credentials(&self.codex_bin, true).await?;
            self.post(&creds.token, &creds.account_id, &content_type, bytes)
                .await?
        } else {
            (status, data)
        };

        if status == 401 || status == 403 {
            return Err(TranscribeError::AuthRejected);
        }
        if status != 200 {
            return Err(TranscribeError::Http(status));
        }
        let parsed: serde_json::Value =
            serde_json::from_slice(&data).map_err(|_| TranscribeError::BadBody)?;
        let text = parsed
            .get("text")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        Ok(text)
    }

    async fn post(
        &self,
        token: &str,
        account: &str,
        content_type: &str,
        body: Bytes,
    ) -> Result<(u16, Bytes), TranscribeError> {
        let mut headers = HeaderMap::new();
        headers.insert(
            AUTHORIZATION,
            HeaderValue::from_str(&format!("Bearer {token}"))
                .map_err(|_| TranscribeError::AuthRejected)?,
        );
        headers.insert(
            "ChatGPT-Account-Id",
            HeaderValue::from_str(account).map_err(|_| TranscribeError::AuthRejected)?,
        );
        headers.insert("originator", HeaderValue::from_static("codex_dictation"));
        headers.insert(USER_AGENT, HeaderValue::from_static("VoiceCraftRelay"));
        headers.insert(
            reqwest::header::ACCEPT,
            HeaderValue::from_static("application/json"),
        );
        headers.insert(
            CONTENT_TYPE,
            HeaderValue::from_str(content_type).map_err(|_| TranscribeError::BadBody)?,
        );

        let resp = self
            .client
            .post(format!("{HOST}{PATH}"))
            .headers(headers)
            .body(body)
            .send()
            .await
            .map_err(TranscribeError::Network)?;
        let status = resp.status().as_u16();
        let data = resp.bytes().await.map_err(TranscribeError::Network)?;
        let data = if data.len() > 1_000_000 {
            data.slice(..1_000_000)
        } else {
            data
        };
        Ok((status, data))
    }
}

struct MultipartBody {
    content_type: String,
    bytes: Bytes,
}

fn build_multipart_body(audio: &Bytes, filename: &str, mime: &str) -> MultipartBody {
    let boundary = format!("----VoiceCraft{}", Uuid::new_v4().simple());
    let safe_name = sanitize_filename(filename);
    let mut out = Vec::with_capacity(audio.len() + 256);
    out.extend_from_slice(
        format!(
            "--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{safe_name}\"\r\nContent-Type: {mime}\r\n\r\n"
        )
        .as_bytes(),
    );
    out.extend_from_slice(audio);
    out.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    MultipartBody {
        content_type: format!("multipart/form-data; boundary={boundary}"),
        bytes: Bytes::from(out),
    }
}

fn sanitize_filename(name: &str) -> String {
    let base = Path::new(name)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("audio.wav");
    if base
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
        && base.len() <= 128
    {
        base.to_string()
    } else {
        "audio.wav".into()
    }
}

/// Pick MIME + upload filename from client hints (defaults to WAV).
pub fn guess_mime(filename: &str, content_type: Option<&str>) -> (String, String) {
    if let Some(ct) = content_type {
        let ct = ct.split(';').next().unwrap_or(ct).trim();
        if !ct.is_empty() && ct != "application/octet-stream" {
            let ext = extension_for_mime(ct).unwrap_or_else(|| {
                Path::new(filename)
                    .extension()
                    .and_then(|e| e.to_str())
                    .map(|e| format!(".{}", e.to_ascii_lowercase()))
                    .unwrap_or_else(|| ".wav".into())
            });
            return (ct.to_string(), format!("audio{ext}"));
        }
    }
    let ext = Path::new(filename)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_default();
    let (mime, ext) = match ext.as_str() {
        "wav" => ("audio/wav", ".wav"),
        "mp3" => ("audio/mpeg", ".mp3"),
        "m4a" => ("audio/mp4", ".m4a"),
        "ogg" => ("audio/ogg", ".ogg"),
        "webm" => ("audio/webm", ".webm"),
        "flac" => ("audio/flac", ".flac"),
        _ => ("audio/wav", ".wav"),
    };
    (mime.to_string(), format!("audio{ext}"))
}

fn extension_for_mime(mime: &str) -> Option<String> {
    Some(
        match mime {
            "audio/wav" | "audio/x-wav" | "audio/wave" => ".wav",
            "audio/mpeg" | "audio/mp3" => ".mp3",
            "audio/mp4" | "audio/m4a" | "audio/x-m4a" => ".m4a",
            "audio/ogg" => ".ogg",
            "audio/webm" => ".webm",
            "audio/flac" => ".flac",
            _ => return None,
        }
        .into(),
    )
}

pub type SharedTranscriber = Arc<ChatGptTranscriber>;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn multipart_contains_boundary_and_payload() {
        let audio = Bytes::from_static(b"RIFF....WAVE");
        let body = build_multipart_body(&audio, "clip.webm", "audio/webm");
        assert!(body.content_type.contains("boundary="));
        assert!(body.bytes.windows(audio.len()).any(|w| w == audio.as_ref()));
        let s = String::from_utf8_lossy(&body.bytes);
        assert!(s.contains("audio/webm"));
    }

    #[test]
    fn guess_webm() {
        let (mime, name) = guess_mime("rec.webm", None);
        assert_eq!(mime, "audio/webm");
        assert_eq!(name, "audio.webm");
    }

    #[test]
    fn sanitize_drops_path() {
        assert_eq!(sanitize_filename("/tmp/../x.wav"), "x.wav");
    }
}
