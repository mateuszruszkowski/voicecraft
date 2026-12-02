# VoiceCraft

VoiceCraft is system-wide voice dictation: an Android floating bubble client and a
Rust relay that uses your local **Codex / ChatGPT** session (same idea as GPT Voice
on Mac and the Omarchy client). Audio goes to ChatGPT for transcription; a short
**cleanup** pass (commands like `cofnij` / `nowa linia`, dictionary aliases, spelling)
runs through Codex text models (e.g. Luna). No separate OpenAI API key for the
default path.

This repository is meant to be driven from **T3 Code** (and works the same from
Claude Code, Codex CLI, Cursor). Agent skills live under `skills/` (tstack-style).

You can think of VoiceCraft as: *dictate anywhere on the phone → Tailscale → Studio
relay → cleaned text back into the focused field*.

## What we will not compromise on

1. **Open at the core** — MIT, public roadmap, no analytics SDK in the client.
2. **Codex-session dictation first** — ChatGPT `backend-api/transcribe` via local Codex;
   access/limits are account-dependent and undocumented by OpenAI.
3. **Thin phone client** — mic + overlay + Accessibility; secrets and Codex stay on the relay host.
4. **Cleanup without live streaming** — batch ASR, then one short cleanup prompt (T3 Voice pattern).
5. **Rust for relay and shared logic** — `cargo test` / `cargo build` must stay green on `main`.

## Terminology

- **you** = the agent reading this file. **operator** = person driving the agent in T3 Code.
- **relay** = `voicecraft-relay` HTTP service (usually on Studio over Tailscale).
- **client** = Android APK (bubble); planned under `apps/android`.
- **cleanup** = post-ASR text pass (commands + dictionary + spelling) via Codex.
- **dictionary** = alias → canonical spelling (`config/dictionary.json`).

## The three ways to hurt yourself

1. **Committing secrets** — never commit `VOICECRAFT_RELAY_TOKEN`, Codex auth, or live `.env`.
2. **Calling the private ChatGPT endpoint from CI** — unit tests stay offline; use `--dry-run` / golden fixtures.
3. **Scope creep into realtime STT** — offline on-device models and live partials are **roadmap only** unless the operator asks.

## Hit every surface

Before calling work done, say which applied:

- **Relay API** — `/health`, `/v1/audio/transcriptions`, `/v1/cleanup/preview`
- **CLI** — `voicecraft clean`, `voicecraft prompt`
- **Config** — `config/commands.yaml`, `config/dictionary.json`
- **Android** — when that tree exists: overlay, Accessibility insert, codec setting
- **Docs** — README / ROADMAP stay accurate; no secret values
- **Evals** — `evals/golden` when changing cleanup behaviour

## Layout

| Path | Role |
|------|------|
| `crates/voicecraft-core` | Commands, dictionary, cleanup prompt packing |
| `crates/voicecraft-relay` | HTTP relay binary |
| `crates/voicecraft-cli` | `voicecraft` CLI |
| `config/` | Default commands + dictionary |
| `apps/android/` | Android bubble client (`dev.voicecraft.app`) |
| `docs/plan/` | Architecture notes for agents |
| `skills/` | T3 / Codex / Claude / Cursor skills (tstack-shaped) |
| `evals/golden/` | raw → expected cleanup fixtures |

## Checks

For crates you changed:

```bash
cargo fmt
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo build --workspace
```

Dry-run relay (no ChatGPT):

```bash
VOICECRAFT_DRY_RUN=1 VOICECRAFT_RELAY_TOKEN=dev \
  cargo run -p voicecraft-relay -- --bind 127.0.0.1:8893 --dry-run
```

Live relay (host must have `codex login`; token never leaves the machine):

```bash
VOICECRAFT_RELAY_TOKEN=dev \
  cargo run -p voicecraft-relay -- --bind 127.0.0.1:8893
```

## Pull requests

- Conventional commits: `feat(relay): …`, `fix(core): …`
- One concern per PR
- Never open a PR unless the operator asks
- End the body with the model + harness (e.g. T3 Code)

## Documentation

- `ROADMAP.md` — milestones (offline ASR is listed there, not implemented in v0)
- `docs/plan/` — durable architecture; rewrite when wrong, do not append diaries
- Do not commit agent scratch under `plan/` (gitignored)

## Taste

- Smallest model that makes behaviour obvious
- Deterministic command application must match what the cleanup prompt describes
- Prefer tests that fail without the fix
- Platform-specific Android Accessibility code may be Kotlin; shared protocol and cleanup stay Rust

## Skills

Use repo skills when the operator names them (same spirit as [t3dotgg/tstack](https://github.com/t3dotgg/tstack)):

| Skill | When |
|-------|------|
| `skills/full-send` | Operator says full send — finish through merge |
| `skills/file-pr` | Open a PR |
| `skills/babysit-pr` | Watch CI/reviews (`watch_pull_request` in T3 Code) |
| `skills/modernize` | Rebase / revive a PR |
| `skills/leaving-pr-comments` | Comment on a PR as the operator |

## This repository overrides

- Default IDE / harness: **T3 Code** (not Diffy).
- Relay bind in production: Studio Tailscale IP (see `.env.example`).
- Cleanup model hint default: Luna (overridable later in config).
