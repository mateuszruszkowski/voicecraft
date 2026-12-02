use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum CommandError {
    #[error("empty transcript")]
    Empty,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum CommandAction {
    /// Delete the spoken phrase and the word immediately before it.
    DeletePreviousWord,
    Newline,
    ReplaceWith {
        value: String,
    },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CommandSpec {
    pub phrases: Vec<String>,
    pub action: CommandAction,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct CommandsConfig {
    pub commands: Vec<CommandSpec>,
}

impl CommandsConfig {
    pub fn default_pl_en() -> Self {
        Self {
            commands: vec![
                CommandSpec {
                    phrases: vec![
                        "cofnij".into(),
                        "cofnij słowo".into(),
                        "scratch that".into(),
                        "delete last".into(),
                    ],
                    action: CommandAction::DeletePreviousWord,
                },
                CommandSpec {
                    phrases: vec!["nowa linia".into(), "new line".into(), "newline".into()],
                    action: CommandAction::Newline,
                },
                CommandSpec {
                    phrases: vec!["kropka".into(), "period".into(), "full stop".into()],
                    action: CommandAction::ReplaceWith { value: ".".into() },
                },
                CommandSpec {
                    phrases: vec!["przecinek".into(), "comma".into()],
                    action: CommandAction::ReplaceWith { value: ",".into() },
                },
            ],
        }
    }
}

/// Apply spoken-command phrases left-to-right (longest phrase first per site).
pub fn apply_commands(input: &str, config: &CommandsConfig) -> Result<String, CommandError> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err(CommandError::Empty);
    }

    let tokens = tokenize(trimmed);
    let mut phrases: Vec<(&CommandSpec, Vec<String>)> = config
        .commands
        .iter()
        .flat_map(|spec| {
            spec.phrases.iter().map(move |p| {
                let parts = tokenize(p);
                (spec, parts)
            })
        })
        .collect();
    phrases.sort_by_key(|a| std::cmp::Reverse(a.1.len()));

    let mut i = 0;
    let mut out: Vec<String> = Vec::new();
    while i < tokens.len() {
        let mut matched = false;
        for (spec, parts) in &phrases {
            if parts.is_empty() {
                continue;
            }
            if tokens[i..].starts_with(parts) {
                match &spec.action {
                    CommandAction::DeletePreviousWord => {
                        out.pop();
                    }
                    CommandAction::Newline => out.push("\n".into()),
                    CommandAction::ReplaceWith { value } => out.push(value.clone()),
                }
                i += parts.len();
                matched = true;
                break;
            }
        }
        if !matched {
            out.push(tokens[i].clone());
            i += 1;
        }
    }

    Ok(join_tokens(&out))
}

fn tokenize(s: &str) -> Vec<String> {
    s.split_whitespace().map(|t| t.to_lowercase()).collect()
}

fn join_tokens(tokens: &[String]) -> String {
    let mut s = String::new();
    for (idx, tok) in tokens.iter().enumerate() {
        if tok == "\n" {
            s.push('\n');
            continue;
        }
        if tok == "." || tok == "," {
            s.push_str(tok);
            continue;
        }
        if idx > 0 {
            let prev = &tokens[idx - 1];
            if prev != "\n" {
                s.push(' ');
            }
        }
        s.push_str(tok);
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cofnij_removes_previous_word_and_phrase() {
        let cfg = CommandsConfig::default_pl_en();
        let out = apply_commands("wyślij jutro cofnij raport", &cfg).unwrap();
        assert_eq!(out, "wyślij raport");
    }

    #[test]
    fn new_line_and_period() {
        let cfg = CommandsConfig::default_pl_en();
        let out = apply_commands("cześć nowa linia świat kropka", &cfg).unwrap();
        assert_eq!(out, "cześć\nświat.");
    }
}
