# VoiceCraft roadmap

**Stage: pre-alpha**

## Now / next

| ID | Milestone | Notes |
|----|-----------|--------|
| M0 | Rust workspace green | `core` + `relay` dry-run + `cli` — **done on main** |
| M1 | Live Codex transcribe | Relay → local `codex app-server` → `chatgpt.com/backend-api/transcribe`; then deterministic commands/dictionary — **done on main** |
| M1b | Codex cleanup call | After ASR, one short prompt (Luna by default); fallback to deterministic commands on failure |
| M2 | Android APK v0 | Floating bubble, mic, overlay, Accessibility insert; codec picker (Opus/WebM default, WAV fallback); relay URL + token overrides — **sources on main** |
| M2b | Eval loop | Session logs raw→cleaned; dictionary candidates; `evals/golden` CI |
| M3 | Packaging | Separate GitHub Release assets: `relay-*` and `apk-*` |

## Later (features list — not started)

- **On-device offline ASR** (optional path when Studio unreachable): Whisper tiny/base via sherpa-ONNX / FUTO-class models; multilingual including PL; quality ≠ ChatGPT
- Parakeet / Moonshine experiments (PL coverage varies — document before shipping)
- Project vs personal dictionaries (T3 Voice pattern, ~100 hints/request)
- Correction-cue tuning UI
- macOS/Linux thin clients sharing the same relay protocol (desktop already has GPT Voice / Omarchy clients)

## Explicitly out of v1

- Realtime / partial word streaming UI
- Strip waveform preview
- Rewriting the relay in a second language for speed alone
