# Tray dispatch load test (CWDI-192)

**Result: FAIL** · 2026-12-30 19:34 UTC · 500 jobs on 4 workers (15 slots) in 965 s

| Check | Result | Detail |
| --- | --- | --- |
| No worker idle while work it could take is queued | **FAIL** | longest free-slot gap while jobs were queued: 9.0 s (grace 7 s: one dispatch interval plus one heartbeat); 37 gap(s) over the grace |
| No worker over its slots | pass | Tray held more jobs than slots in 0 sample(s); Carte reported more running than slots in 0 sample(s) |
| Placement decisions are explained | pass | 500 dispatched job(s): 0 without a placement note, 0 without a 'dispatched to' line in the Tray log |
| Every job finished | pass | 500 of 500 finished; others: none |

## Load

- 60 jobs submitted at once, then one every 2 s; short jobs 3-10 s, long 30-60 s (25% long); about 10% at priority 9, the rest 5. Seed 192.
- Wait from submit to dispatch: median 1.2 s, max 85.7 s; priority-9 jobs median 0.8 s.
- 962 samples, one a second (0 failed).

## Where the jobs ran

| Worker | Slots | Jobs | of them long | Slot-seconds | Utilisation | Mean load average |
| --- | --- | --- | --- | --- | --- | --- |
| loadtest-w1 | 2 | 73 | 17 | 1149 | 60% | 9.61 |
| loadtest-w2 | 3 | 107 | 26 | 1673 | 58% | 9.61 |
| loadtest-w3 | 4 | 125 | 33 | 2104 | 55% | 9.62 |
| loadtest-w4 | 6 | 195 | 39 | 2681 | 47% | 9.64 |

Utilisation is slot-seconds over slots × the 956 s from the first dispatch to the last end.

![Jobs held per worker against its slots (dashed), and the queue](timeline.svg)

## Free-slot gaps while jobs were queued

Free by Tray's count: a finished run frees its slot when the worker's next heartbeat reports it, and Tray
fills it on its next dispatch pass, so short gaps are expected.

| Worker | Gaps | Longest |
| --- | --- | --- |
| loadtest-w1 | 104 | 9.0 s |
| loadtest-w2 | 164 | 9.0 s |
| loadtest-w3 | 185 | 9.0 s |
| loadtest-w4 | 188 | 9.0 s |

Files: `jobs.csv` (every job: worker, times, placement note), `samples.csv` (every worker every second),
`timeline.svg`.
