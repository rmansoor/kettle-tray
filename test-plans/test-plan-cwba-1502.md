# Test plan: CWBA-1502 Neutral Tray API texts

PR: rmansoor/kettle-tray #86. Head 5e778abd. Squash merge.

| # | Check | Expected | Result |
|---|-------|----------|--------|
| 1 | `NeutralTextsTest`: every string literal in `server/src/main/java` outside log and audit lines | names no "Pentaho" or "Helix" (the key-hash label, the plugin manifest name and the `/pentaho` URL hint are allowed) | pass; failed with 18 hits before the change |
| 2 | `NeutralTextsTest`: all `api/fixtures/*.json` | name no product | pass |
| 3 | `ServerRunJobTest`: waiting reason, busy placement, OTHER_JOBS placement | say "the server" | pass |
| 4 | Full server suite `mvnw test` | 614 run, 0 failures, 2 skipped | pass |
| 5 | `npm run check` (redocly lint, 31 fixtures match the spec) and `npm run fixtures` gives no diff | green | pass |
| 6 | PR checks: version check, bump-label (bump:patch), contract gate, test h2, test postgres | green | pass |

Unchanged on purpose: audit and log lines, javadoc and comments, README, admin guide, "Kettle line", "Carte", API field names and paths. No API shape change.
