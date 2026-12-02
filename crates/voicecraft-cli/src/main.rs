use std::path::PathBuf;

use clap::{Parser, Subcommand};
use voicecraft_core::{
    apply_commands, pack_cleanup_prompt, CleanupBundle, CleanupModelHint, CommandsConfig,
    Dictionary,
};

#[derive(Parser)]
#[command(name = "voicecraft", version, about = "VoiceCraft CLI")]
struct Cli {
    #[command(subcommand)]
    cmd: Cmd,
}

#[derive(Subcommand)]
enum Cmd {
    /// Apply spoken commands + dictionary to a transcript (no network).
    Clean {
        text: String,
        #[arg(long, default_value = "config/commands.yaml")]
        commands: PathBuf,
        #[arg(long, default_value = "config/dictionary.json")]
        dictionary: PathBuf,
    },
    /// Print the Codex cleanup prompt that would be sent.
    Prompt {
        text: String,
        #[arg(long, default_value = "config/commands.yaml")]
        commands: PathBuf,
        #[arg(long, default_value = "config/dictionary.json")]
        dictionary: PathBuf,
    },
}

fn main() -> anyhow::Result<()> {
    let cli = Cli::parse();
    match cli.cmd {
        Cmd::Clean {
            text,
            commands,
            dictionary,
        } => {
            let commands = load_commands(&commands)?;
            let dictionary = load_dictionary(&dictionary)?;
            let out = dictionary.apply(&apply_commands(&text, &commands)?);
            println!("{out}");
        }
        Cmd::Prompt {
            text,
            commands,
            dictionary,
        } => {
            let commands = load_commands(&commands)?;
            let dictionary = load_dictionary(&dictionary)?;
            let (system, user) = pack_cleanup_prompt(&CleanupBundle {
                raw_transcript: &text,
                commands: &commands,
                dictionary: &dictionary,
                model: CleanupModelHint::luna(),
            });
            println!("=== system ===\n{system}\n=== user ===\n{user}");
        }
    }
    Ok(())
}

fn load_commands(path: &PathBuf) -> anyhow::Result<CommandsConfig> {
    if path.exists() {
        Ok(serde_yaml::from_str(&std::fs::read_to_string(path)?)?)
    } else {
        Ok(CommandsConfig::default_pl_en())
    }
}

fn load_dictionary(path: &PathBuf) -> anyhow::Result<Dictionary> {
    if path.exists() {
        Ok(serde_json::from_str(&std::fs::read_to_string(path)?)?)
    } else {
        Ok(Dictionary::default())
    }
}
