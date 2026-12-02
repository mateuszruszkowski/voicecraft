# Architecture (agent-facing)

## Goal

Same product shape as desktop GPT Voice: hold/tap to record, transcribe with the
operator's ChatGPT account through Codex, insert text into the focused field.
Phone adds a floating bubble and talks to a **Rust relay** on Studio over Tailscale.

## Pipeline

1. Client records (default **Opus in WebM**; WAV selectable).
2. `POST /v1/audio/transcriptions` with `Authorization: Bearer <relay token>`.
3. Relay obtains ChatGPT token from local `codex app-server` (never returned to phone).
4. Relay uploads audio to `https://chatgpt.com/backend-api/transcribe`.
5. Cleanup: pack prompt (`voicecraft_core::pack_cleanup_prompt`) → Codex text model
   (hint: Luna) with commands + dictionary; on failure, deterministic `apply_commands` + dictionary.
6. JSON `{ "text": "..." }` → client Accessibility insert (`ACTION_SET_TEXT` / paste).

## Why Rust here

- One binary for the relay on macOS/Linux hosts.
- Shared command/dictionary logic tested without Android.
- Android UI still needs platform Accessibility APIs (Kotlin shell in M2).

## Subscription / limits

Private endpoint; Plus/Pro does not guarantee access. Expect HTTP 429 under load.
Cleanup consumes separate Codex/chat allowance. Document honestly in user docs.

## Evals

Store `(raw, expected)` under `evals/golden/`. CLI `voicecraft clean` must match
deterministic expectations; LLM cleanup checked manually or with recorded fixtures later.
