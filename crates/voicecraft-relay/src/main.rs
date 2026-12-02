//! VoiceCraft relay — HTTP front for ChatGPT/Codex dictation.
//!
//! v0.1 ships a working HTTP surface + deterministic cleanup. Live Codex
//! transcribe wiring lands next (see ROADMAP). Use `--dry-run` to exercise
//! multipart → commands/dictionary without network.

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
    Dictionary,
};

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
        warn!("VOICECRAFT_RELAY_TOKEN unset; only /health without auth in dry-run is useful");
    }

    let commands = load_commands(&args.commands)?;
    let dictionary = load_dictionary(&args.dictionary)?;

    let state = Arc::new(AppState {
        token: args.token.filter(|t| !t.is_empty()),
        commands,
        dictionary,
        dry_run: args.dry_run,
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
    let mut raw_override: Option<String> = None;
    while let Ok(Some(field)) = multipart.next_field().await {
        let name = field.name().unwrap_or("").to_string();
        if name == "file" {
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
        let text = state
            .dictionary
            .apply(&apply_commands(&raw, &state.commands).unwrap_or(raw.clone()));
        return Json(json!({ "text": text, "dry_run": true })).into_response();
    }

    // Live Codex/ChatGPT path — tracked in ROADMAP milestone M1.
    Json(json!({
        "error": "live ChatGPT/Codex transcribe not wired yet; run with --dry-run or wait for M1",
    }))
    .into_response()
}
