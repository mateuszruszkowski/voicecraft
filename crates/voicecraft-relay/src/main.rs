//! VoiceCraft relay — HTTP front for ChatGPT/Codex dictation.
//!
//! Live path: multipart audio → local `codex app-server` credentials →
//! `chatgpt.com/backend-api/transcribe` → deterministic command/dictionary
//! cleanup (LLM cleanup is milestone M1b). Use `--dry-run` for offline tests.

mod chatgpt;
mod codex;

use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use axum::extract::{Multipart, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::IntoResponse;
use axum::routing::{get, post};
use axum::{Json, Router};
use clap::Parser;
use serde::Serialize;
use serde_json::json;
use tower_http::trace::TraceLayer;
use tracing::{info, warn};
use voicecraft_core::{
    apply_commands, pack_cleanup_prompt, CleanupBundle, CleanupModelHint, CommandsConfig,
    Dictionary, MIN_AUDIO_BYTES,
};

use chatgpt::{guess_mime, ChatGptTranscriber, SharedTranscriber, TranscribeError};
use codex::resolve_codex_bin;

#[derive(Parser, Debug)]
#[command(
    name = "voicecraft-relay",
    version,
    about = "VoiceCraft dictation relay"
)]
struct Args {
    /// Bind address (Tailscale IP recommended).
    #[arg(long, env = "VOICECRAFT_BIND", default_value = "127.0.0.1:8893")]
    bind: SocketAddr,

    /// Shared bearer token clients must send.
    #[arg(long, env = "VOICECRAFT_RELAY_TOKEN")]
    token: Option<String>,

    /// Path to the `codex` binary.
    #[arg(long, env = "VOICECRAFT_CODEX", default_value = "codex")]
    codex: PathBuf,

    /// YAML spoken-commands file.
    #[arg(
        long,
        env = "VOICECRAFT_COMMANDS",
        default_value = "config/commands.yaml"
    )]
    commands: PathBuf,

    /// JSON dictionary (alias → spelling).
    #[arg(
        long,
        env = "VOICECRAFT_DICTIONARY",
        default_value = "config/dictionary.json"
    )]
    dictionary: PathBuf,

    /// Skip ChatGPT; return deterministic command/dictionary cleanup of empty/raw text field.
    #[arg(long, env = "VOICECRAFT_DRY_RUN")]
    dry_run: bool,
}

#[derive(Clone)]
struct AppState {
    token: Option<String>,
    commands: CommandsConfig,
    dictionary: Dictionary,
    dry_run: bool,
    transcriber: Option<SharedTranscriber>,
}

#[derive(Serialize)]
struct Health {
    ok: bool,
    version: &'static str,
    dry_run: bool,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "voicecraft_relay=info,tower_http=info".into()),
        )
        .init();

    let args = Args::parse();
    if args.token.as_ref().map(|t| t.is_empty()).unwrap_or(true) && !args.dry_run {
        warn!("VOICECRAFT_RELAY_TOKEN unset; clients will get 503 until it is set");
    }

    let commands = load_commands(&args.commands)?;
    let dictionary = load_dictionary(&args.dictionary)?;
    let codex_bin = resolve_codex_bin(Some(args.codex));
    let transcriber = if args.dry_run {
        None
    } else {
        Some(Arc::new(ChatGptTranscriber::new(codex_bin)))
    };

    let state = Arc::new(AppState {
        token: args.token.filter(|t| !t.is_empty()),
        commands,
        dictionary,
        dry_run: args.dry_run,
        transcriber,
    });

    let app = Router::new()
        .route("/health", get(health))
        .route("/v1/audio/transcriptions", post(transcribe))
        .route("/v1/cleanup/preview", post(cleanup_preview))
        .layer(TraceLayer::new_for_http())
        .with_state(state);

    info!(
        "voicecraft-relay {} on http://{}",
        env!("CARGO_PKG_VERSION"),
        args.bind
    );
    let listener = tokio::net::TcpListener::bind(args.bind).await?;
    axum::serve(listener, app).await?;
    Ok(())
}

fn load_commands(path: &PathBuf) -> anyhow::Result<CommandsConfig> {
    if path.exists() {
        let raw = std::fs::read_to_string(path)?;
        Ok(serde_yaml::from_str(&raw)?)
    } else {
        Ok(CommandsConfig::default_pl_en())
    }
}

fn load_dictionary(path: &PathBuf) -> anyhow::Result<Dictionary> {
    if path.exists() {
        let raw = std::fs::read_to_string(path)?;
        Ok(serde_json::from_str(&raw)?)
    } else {
        Ok(Dictionary::default())
    }
}

fn authorize(state: &AppState, headers: &HeaderMap) -> Result<(), StatusCode> {
    let Some(expected) = state.token.as_ref() else {
        if state.dry_run {
            return Ok(());
        }
        return Err(StatusCode::SERVICE_UNAVAILABLE);
    };
    let got = headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if got == format!("Bearer {expected}") {
        Ok(())
    } else {
        Err(StatusCode::UNAUTHORIZED)
    }
}

async fn health(State(state): State<Arc<AppState>>, headers: HeaderMap) -> impl IntoResponse {
    if let Err(code) = authorize(&state, &headers) {
        return code.into_response();
    }
    Json(Health {
        ok: true,
        version: env!("CARGO_PKG_VERSION"),
        dry_run: state.dry_run,
    })
    .into_response()
}

async fn cleanup_preview(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    Json(body): Json<serde_json::Value>,
) -> impl IntoResponse {
    if let Err(code) = authorize(&state, &headers) {
        return code.into_response();
    }
    let raw = body
        .get("text")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();
    let (system, user) = pack_cleanup_prompt(&CleanupBundle {
        raw_transcript: &raw,
        commands: &state.commands,
        dictionary: &state.dictionary,
        model: CleanupModelHint::luna(),
    });
    let deterministic = state
        .dictionary
        .apply(&apply_commands(&raw, &state.commands).unwrap_or_default());
    Json(json!({
        "system": system,
        "user": user,
        "deterministic": deterministic,
    }))
    .into_response()
}

async fn transcribe(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    mut multipart: Multipart,
) -> impl IntoResponse {
    if let Err(code) = authorize(&state, &headers) {
        return code.into_response();
    }

    let mut audio: Option<bytes::Bytes> = None;
    let mut filename = String::from("audio.wav");
    let mut content_type: Option<String> = None;
    let mut raw_override: Option<String> = None;
    while let Ok(Some(field)) = multipart.next_field().await {
        let name = field.name().unwrap_or("").to_string();
        if name == "file" {
            if let Some(n) = field.file_name() {
                filename = n.to_string();
            }
            content_type = field.content_type().map(|m| m.to_string());
            if let Ok(data) = field.bytes().await {
                audio = Some(data);
            }
        } else if name == "text" {
            if let Ok(t) = field.text().await {
                raw_override = Some(t);
            }
        }
    }

    if state.dry_run {
        let raw = raw_override.unwrap_or_else(|| {
            format!(
                "(dry-run) received {} audio bytes",
                audio.as_ref().map(|b| b.len()).unwrap_or(0)
            )
        });
        let text = cleanup_text(&raw, &state);
        return Json(json!({ "text": text, "dry_run": true })).into_response();
    }

    let Some(audio) = audio else {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "missing multipart field file" })),
        )
            .into_response();
    };
    if audio.len() < MIN_AUDIO_BYTES {
        return (
            StatusCode::BAD_REQUEST,
            Json(json!({ "error": "recording too short" })),
        )
            .into_response();
    }

    let Some(transcriber) = state.transcriber.as_ref() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({ "error": "transcriber unavailable" })),
        )
            .into_response();
    };

    let (mime, upload_name) = guess_mime(&filename, content_type.as_deref());
    match transcriber
        .transcribe(audio, &upload_name, &mime)
        .await
    {
        Ok(raw) => {
            let text = cleanup_text(&raw, &state);
            Json(json!({ "text": text, "raw": raw })).into_response()
        }
        Err(err) => map_transcribe_error(err).into_response(),
    }
}

fn cleanup_text(raw: &str, state: &AppState) -> String {
    state
        .dictionary
        .apply(&apply_commands(raw, &state.commands).unwrap_or_else(|_| raw.to_string()))
}

fn map_transcribe_error(err: TranscribeError) -> (StatusCode, Json<serde_json::Value>) {
    let (code, msg) = match &err {
        TranscribeError::TooLarge => (StatusCode::BAD_REQUEST, err.to_string()),
        TranscribeError::AuthRejected => (StatusCode::SERVICE_UNAVAILABLE, err.to_string()),
        TranscribeError::Codex(c) => (StatusCode::SERVICE_UNAVAILABLE, c.to_string()),
        TranscribeError::Network(_) => (StatusCode::BAD_GATEWAY, err.to_string()),
        TranscribeError::Http(_) | TranscribeError::BadBody => {
            (StatusCode::BAD_GATEWAY, err.to_string())
        }
    };
    (code, Json(json!({ "error": msg })))
}
