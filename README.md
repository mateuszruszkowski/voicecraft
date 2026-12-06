# VoiceCraft

<p align="center">
  <b>Dictate into any Android text field. Transcribe with your ChatGPT / Codex session. Clean up with a short Codex pass.</b>
</p>

<p align="center">
  <img alt="Rust" src="https://img.shields.io/badge/relay-Rust-b7410e?style=flat-square&logo=rust">
  <img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square">
  <img alt="Status: pre-alpha" src="https://img.shields.io/badge/status-pre-alpha-orange?style=flat-square">
</p>

VoiceCraft is the phone-side companion to [GPT Voice](https://github.com/entropyconquers/gpt-voice)-style desktop dictation used in the 8b49 mesh: floating bubble → record → **Studio relay** (Tailscale) → ChatGPT transcribe → **Codex cleanup** (commands + dictionary, e.g. Luna) → insert into the focused field.

Built to be driven from **T3 Code**. See [AGENTS.md](AGENTS.md).

## Status (pre-alpha)

| Piece | State |
|-------|--------|
| Rust workspace (`core`, `relay`, `cli`) | Compiles + unit tests |
| Spoken commands + dictionary | Working offline / dry-run |
| Cleanup prompt packer (Codex / Luna) | Working |
| Live ChatGPT/Codex transcribe in relay | Working (needs `codex login` on host) |
| Codex LLM cleanup (Luna) | Milestone M1b (deterministic cleanup already on) |
| Android floating-bubble APK | Sources under `apps/android` (build with Gradle) |
| On-device offline ASR | Roadmap only |

## Quick start

```bash
cargo test --workspace
cargo build --release --workspace

# deterministic cleanup without network
cargo run -p voicecraft-cli -- clean "wyślij jutro cofnij raport na rogue"

# dry-run relay (no ChatGPT)
VOICECRAFT_DRY_RUN=1 VOICECRAFT_RELAY_TOKEN=dev \
  cargo run -p voicecraft-relay -- --bind 127.0.0.1:8893 --dry-run

# live relay (Codex session on this host; when bound to a Tailscale IP,
# Tailscale `whois` authenticates peers in your tailnet without a token)
cargo run -p voicecraft-relay -- --bind 100.110.110.100:8893

# or with explicit bearer token (required for non-Tailscale binds)
VOICECRAFT_RELAY_TOKEN=dev \
  cargo run -p voicecraft-relay -- --bind 127.0.0.1:8893 --tailscale-auth off
```

```bash
curl -s -H "Authorization: Bearer dev" http://127.0.0.1:8893/health
curl -s -H "Authorization: Bearer dev" \
  -F "file=@clip.wav;type=audio/wav" \
  http://127.0.0.1:8893/v1/audio/transcriptions
```

## Architecture

```
Android bubble          Tailscale              Studio
┌──────────────┐        ┌──────┐        ┌─────────────────────┐
│ record Opus  │ ─────► │ mesh │ ─────► │ voicecraft-relay    │
│ Accessibility│ ◄───── │      │ ◄───── │ → Codex transcribe  │
│ insert text  │  text  │      │  text  │ → Codex cleanup     │
└──────────────┘        └──────┘        └─────────────────────┘
```

Separate release artifacts (planned): **APK** and **relay** binaries, independent versions.

## Config

- [`config/commands.yaml`](config/commands.yaml) — `cofnij`, `nowa linia`, `kropka`, …
- [`config/dictionary.json`](config/dictionary.json) — alias → spelling
- [`.env.example`](.env.example) — bind address + relay token

## Agent / T3 Code

- [AGENTS.md](AGENTS.md) — rules for Claude, Codex, Cursor, T3 Code
- [`skills/`](skills/) — tstack-shaped workflows (`full-send`, `file-pr`, `babysit-pr`, …)
- [ROADMAP.md](ROADMAP.md) — milestones including offline models
- [docs/plan/](docs/plan/) — architecture for agents

## License

MIT. Third-party notes: [THIRD_PARTY.md](THIRD_PARTY.md).
