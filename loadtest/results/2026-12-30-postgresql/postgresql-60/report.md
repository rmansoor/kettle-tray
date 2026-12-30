# Tray dispatch load test (CWDI-192)

**Result: PASS** · 2026-12-30 19:00 UTC · 60 jobs on 4 workers (15 slots) in 128 s

| Check | Result | Detail |
| --- | --- | --- |
| No worker idle while work it could take is queued | pass | longest free-slot gap while jobs were queued: 6.0 s (grace 7 s: one dispatch interval plus one heartbeat); 0 gap(s) over the grace |
| No worker over its slots | pass | Tray held more jobs than slots in 0 sample(s); Carte reported more running than slots in 0 sample(s) |
| Placement decisions are explained | pass | 60 dispatched job(s): 0 without a placement note, 0 without a 'dispatched to' line in the Tray log |
| Every job finished | pass | 60 of 60 finished; others: none |

## Load

- 30 jobs submitted at once, then one every 2 s; short jobs 3-10 s, long 30-60 s (25% long); about 10% at priority 9, the rest 5. Seed 192.
- Wait from submit to dispatch: median 5.7 s, max 24.2 s; priority-9 jobs median 2.2 s.
- 128 samples, one a second (0 failed).

## Where the jobs ran

| Worker | Slots | Jobs | of them long | Slot-seconds | Utilisation | Mean load average |
| --- | --- | --- | --- | --- | --- | --- |
| loadtest-w1 | 2 | 8 | 2 | 136 | 58% | 14.76 |
| loadtest-w2 | 3 | 13 | 2 | 161 | 46% | 14.74 |
| loadtest-w3 | 4 | 13 | 3 | 217 | 46% | 14.72 |
| loadtest-w4 | 6 | 26 | 3 | 282 | 40% | 14.73 |

Utilisation is slot-seconds over slots × the 117 s from the first dispatch to the last end.

![Jobs held per worker against its slots (dashed), and the queue](timeline.svg)

## Free-slot gaps while jobs were queued

Free by Tray's count: a finished run frees its slot when the worker's next heartbeat reports it, and Tray
fills it on its next dispatch pass, so short gaps are expected.

| Worker | Gaps | Longest |
| --- | --- | --- |
| loadtest-w1 | 3 | 5.0 s |
| loadtest-w2 | 7 | 6.0 s |
| loadtest-w3 | 10 | 6.0 s |
| loadtest-w4 | 13 | 6.0 s |

Files: `jobs.csv` (every job: worker, times, placement note), `samples.csv` (every worker every second),
`timeline.svg`.
