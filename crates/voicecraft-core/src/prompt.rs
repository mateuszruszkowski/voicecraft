use crate::commands::CommandsConfig;
use crate::dictionary::Dictionary;
use serde::{Deserialize, Serialize};

/// Preferred cleanup model on the Codex / ChatGPT side (e.g. Luna).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CleanupModelHint {
    pub id: String,
}

impl CleanupModelHint {
    pub fn luna() -> Self {
        Self {
            id: "gpt-5.4-luna".into(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct CleanupBundle<'a> {
    pub raw_transcript: &'a str,
    pub commands: &'a CommandsConfig,
    pub dictionary: &'a Dictionary,
    pub model: CleanupModelHint,
}

/// Pack a short system+user cleanup prompt (T3-style: text only, no audio).
pub fn pack_cleanup_prompt(bundle: &CleanupBundle<'_>) -> (String, String) {
    let mut phrases = Vec::new();
    for cmd in &bundle.commands.commands {
        let action = match &cmd.action {
            crate::CommandAction::DeletePreviousWord => {
                "delete the previous word and remove this phrase"
            }
            crate::CommandAction::Newline => "insert a newline and remove this phrase",
            crate::CommandAction::ReplaceWith { value } => {
                phrases.push(format!(
                    "- phrases {:?}: replace the phrase with {:?}",
                    cmd.phrases, value
                ));
                continue;
            }
        };
        phrases.push(format!("- phrases {:?}: {}", cmd.phrases, action));
    }

    let mut dict_lines: Vec<String> = bundle
        .dictionary
        .entries
        .iter()
        .map(|(k, v)| format!("- {k} → {v}"))
        .collect();
    if dict_lines.is_empty() {
        dict_lines.push("- (none)".into());
    }

    let system = format!(
        "You clean voice-dictation transcripts. Preferred model hint: {}.\n\
         Fix spelling and punctuation. Remove filler. Do not add new content.\n\
         Apply spoken commands, then dictionary aliases. Return ONLY the final text.\n\
         Commands:\n{}\nDictionary:\n{}",
        bundle.model.id,
        phrases.join("\n"),
        dict_lines.join("\n")
    );

    let user = format!("Transcript:\n{}", bundle.raw_transcript.trim());
    (system, user)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::CommandsConfig;

    #[test]
    fn packs_nonempty_prompt() {
        let commands = CommandsConfig::default_pl_en();
        let dictionary = Dictionary::from_pairs([("rogue", "rogo")]);
        let raw = "wyślij jutro cofnij raport na rogue";
        let (system, user) = pack_cleanup_prompt(&CleanupBundle {
            raw_transcript: raw,
            commands: &commands,
            dictionary: &dictionary,
            model: CleanupModelHint::luna(),
        });
        assert!(system.contains("cofnij"));
        assert!(system.contains("rogue → rogo"));
        assert!(user.contains(raw));
    }
}
