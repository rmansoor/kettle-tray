# Tray dispatch load test (CWDI-192)

**Result: FAIL** · 2026-12-30 19:51 UTC · 500 jobs on 4 workers (15 slots) in 957 s

| Check | Result | Detail |
| --- | --- | --- |
| No worker idle while work it could take is queued | **FAIL** | longest free-slot gap while jobs were queued: 9.0 s (grace 7 s: one dispatch interval plus one heartbeat); 16 gap(s) over the grace |
| No worker over its slots | pass | Tray held more jobs than slots in 0 sample(s); Carte reported more running than slots in 0 sample(s) |
| Placement decisions are explained | pass | 500 dispatched job(s): 0 without a placement note, 0 without a 'dispatched to' line in the Tray log |
| Every job finished | pass | 500 of 500 finished; others: none |

## Load

- 60 jobs submitted at once, then one every 2 s; short jobs 3-10 s, long 30-60 s (25% long); about 10% at priority 9, the rest 5. Seed 192.
- Wait from submit to dispatch: median 1.2 s, max 60.7 s; priority-9 jobs median 1.0 s.
- 954 samples, one a second (0 failed).

## Where the jobs ran

| Worker | Slots | Jobs | of them long | Slot-seconds | Utilisation | Mean load average |
| --- | --- | --- | --- | --- | --- | --- |
| loadtest-w1 | 2 | 85 | 17 | 1156 | 61% | 9.39 |
| loadtest-w2 | 3 | 115 | 20 | 1509 | 53% | 9.40 |
| loadtest-w3 | 4 | 116 | 34 | 2082 | 55% | 9.37 |
| loadtest-w4 | 6 | 184 | 44 | 2869 | 50% | 9.40 |

Utilisation is slot-seconds over slots × the 948 s from the first dispatch to the last end.

![Jobs held per worker against its slots (dashed), and the queue](timeline.svg)

## Free-slot gaps while jobs were queued

Free by Tray's count: a finished run frees its slot when the worker's next heartbeat reports it, and Tray
fills it on its next dispatch pass, so short gaps are expected.

| Worker | Gaps | Longest |
| --- | --- | --- |
| loadtest-w1 | 111 | 8.0 s |
| loadtest-w2 | 198 | 9.0 s |
| loadtest-w3 | 195 | 9.0 s |
| loadtest-w4 | 204 | 9.0 s |

Files: `jobs.csv` (every job: worker, times, placement note), `samples.csv` (every worker every second),
`timeline.svg`.
