//! Shared dictation cleanup helpers for VoiceCraft.
//!
//! Pipeline (online): ASR → optional Codex cleanup prompt → insert.
//! Spoken commands and dictionary aliases are applied either by the LLM
//! (single short prompt) or deterministically for tests and offline paths.

mod commands;
mod dictionary;
mod prompt;

pub use commands::{apply_commands, CommandAction, CommandSpec, CommandsConfig};
pub use dictionary::Dictionary;
pub use prompt::{pack_cleanup_prompt, CleanupBundle, CleanupModelHint};

/// One dictation turn after ASR, before insert.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TranscriptTurn {
    pub raw: String,
    pub cleaned: String,
}

impl TranscriptTurn {
    pub fn new(raw: impl Into<String>, cleaned: impl Into<String>) -> Self {
        Self {
            raw: raw.into(),
            cleaned: cleaned.into(),
        }
    }
}
