---
name: babysit-pr
description: Monitor a pull request through review and CI. Use when the user asks to monitor, watch, or babysit a PR.
---

# Babysit PR

In **T3 Code**, call `watch_pull_request` and end your turn. Do not poll or sleep.
Only the thread that owns the PR watches it. `unwatch_pull_request` before handoff.

Elsewhere, use `scripts/pr-wait` from this skill directory.

Fix real CI/review findings with proof (`cargo test` for the touched crates). Dismiss false positives with a written reason.
