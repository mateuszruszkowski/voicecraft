---
name: file-pr
description: Open a pull request for the current branch. Use when asked to file or open a PR.
---

# File PR

1. Rebase onto latest `main`.
2. Push with `-u` if needed.
3. `gh pr create` with conventional title and body: problem → fix → checks run → model/harness (T3 Code).
4. Return the PR URL.
