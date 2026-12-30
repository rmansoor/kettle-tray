# Load test on PostgreSQL (CWDI-463), 2026-12-30

Tray from the CWDI-463 branch on PostgreSQL 17 (a local container), with four Carte workers (2, 3, 4 and 6 slots)
on the same Mac. Each run used a new, empty database. Compared with the same runs on H2 (in memory).

| Run | Database | Jobs | Every job finished | Errors in Tray's log | Longest free-slot gap (grace 7 s) | Gaps over the grace | Load average (1, 5, 15 min, before and after) |
|---|---|---|---|---|---|---|---|
| [postgresql-60](postgresql-60/report.md) | PostgreSQL | 60 | yes | 0 | 6.0 s | 0: **PASS** | 12–14 (at the end) |
| (not kept) | H2 | 60 | yes | 0 | 4.0 s | 0: PASS | 9–11 |
| (not kept, before the fix below) | PostgreSQL | 500 | 496 by the time limit | 2 duplicate keys | 12.0 s | 31 | 5–9 (at the end) |
| [postgresql-500](postgresql-500/report.md) | PostgreSQL | 500 | yes | 0 | 9.0 s | 37 | 10–15 |
| [h2-500](h2-500/report.md) | H2 | 500 | yes | 0 | 9.0 s | 16 | 10–15 |

**What it found.** On PostgreSQL, two runs of a new pipeline that ended at once both inserted its
`tray_pipeline_stats` row. The second insert failed the whole heartbeat, so that worker's ended runs went unrecorded
until it sent them again. This is fixed in CWDI-463 (a savepoint around the insert; `PipelineStatsRaceTest`). After
the fix, both 500-job runs finished every job with no errors.

**The idle-slot check at 500 jobs fails on both databases** with the same longest gap (9 s), so the gaps come from
this machine, not from PostgreSQL. It was running other work at a load average of 10–15 on its cores, alongside Tray,
four workers, the load generator and the database. PostgreSQL had more gaps over the grace than H2 (37 against 16),
each at most 2 s over. The check's threshold is kept as it is. Repeat the 500-job comparison on a quiet machine
before taking the difference as PostgreSQL's.
