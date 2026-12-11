# Tray dispatch load test (CWDI-192)

Run with `loadtest/run.sh` on one Mac: Tray main at 362eca5, Carte 10.1 with the Tray plugin from
crosswalk-data/pentaho-kettle#158, four workers with 2, 3, 4 and 6 slots, 5-second heartbeats, 2-second dispatch passes.

**Result: PASS** · 2026-12-11 15:24 UTC · 60 jobs on 4 workers (15 slots) in 123 s

| Check | Result | Detail |
| --- | --- | --- |
| No worker idle while work it could take is queued | pass | longest free-slot gap while jobs were queued: 2.0 s (grace 7 s: one dispatch interval plus one heartbeat); 0 gap(s) over the grace |
| No worker over its slots | pass | Tray held more jobs than slots in 0 sample(s); Carte reported more running than slots in 0 sample(s) |
| Placement decisions are explained | pass | 60 dispatched job(s): 0 without a placement note, 0 without a 'dispatched to' line in the Tray log |
| Every job finished | pass | 60 of 60 finished; others: none |

## Load

- 30 jobs submitted at once, then one every 2 s; short jobs 3-10 s, long 30-60 s (25% long); about 10% at priority 9, the rest 5. Seed 192.
- Wait from submit to dispatch: median 1.7 s, max 21.1 s; priority-9 jobs median 1.0 s.
- 123 samples, one a second (0 failed).

## Where the jobs ran

| Worker | Slots | Jobs | of them long | Slot-seconds | Utilisation | Mean load average |
| --- | --- | --- | --- | --- | --- | --- |
| loadtest-w1 | 2 | 10 | 1 | 95 | 40% | 22.71 |
| loadtest-w2 | 3 | 11 | 2 | 155 | 44% | 22.71 |
| loadtest-w3 | 4 | 18 | 3 | 243 | 52% | 22.71 |
| loadtest-w4 | 6 | 21 | 4 | 303 | 43% | 22.71 |

Utilisation is slot-seconds over slots × the 117 s from the first dispatch to the last end.

Every worker reported the same load average: they share one machine, so the load weight couldn't
separate them in this run and placement came down to free slots and heap. Run workers on separate
machines to exercise the load term.

![Jobs held per worker against its slots (dashed), and the queue](timeline.svg)

## Free-slot gaps while jobs were queued

Free by Tray's count: a finished run frees its slot when the worker's next heartbeat reports it, and Tray
fills it on its next dispatch pass, so short gaps are expected.

| Worker | Gaps | Longest |
| --- | --- | --- |
| loadtest-w1 | 6 | 2.0 s |
| loadtest-w2 | 13 | 2.0 s |
| loadtest-w3 | 16 | 2.0 s |
| loadtest-w4 | 19 | 2.0 s |

Files: `jobs.csv` (every job: worker, times, placement note), `samples.csv` (every worker every second),
`timeline.svg`.
