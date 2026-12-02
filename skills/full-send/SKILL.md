---
name: full-send
description: Trigger this if the user says 'full send'.
---

# Full Send

Complete the work end-to-end autonomously through a merged PR. Updates go unread until long after you stop.

Permission includes: merge when the gate passes; `--force-with-lease` on this PR's branch after rebase; run the tests this repo needs without asking first.

## Steps

1. Finish the smallest change that works. Branch off default if needed.
2. Prove it: `cargo fmt`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`.
3. File the PR with `skills/file-pr`.
4. Babysit with `skills/babysit-pr` (`watch_pull_request` in T3 Code).
5. Merge when green.
6. Report: PR link, merge commit, proof, decisions made for the operator.

Stay active until merge. Do not end the turn while checks are pending.
