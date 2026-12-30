# Dispatch load test (CWDI-192)

Checks Tray's placement rule against real Carte workers. `run.sh` starts Tray and several Carte workers on this
machine, each with a different number of slots. It then runs `loadtest.py`, which:

1. submits a burst of sleep jobs (`sleep.kjb`, one slot each for `SLEEP_SECONDS`) followed by a trickle, mostly short
   ones with some long ones, and a few at a higher priority;
2. samples every worker and the jobs Tray holds once a second until the queue drains;
3. writes `report/report.md`, `jobs.csv`, `samples.csv` and `timeline.svg`, and exits 1 if a check fails.

The checks:

| Check | Passes when |
| --- | --- |
| No worker idle while work it could take is queued | No worker keeps a free slot for longer than the grace period (7 s by default: one dispatch interval plus one heartbeat) while jobs are queued. A finished run frees its slot when the worker's next heartbeat reports it, so short gaps are normal. |
| No worker over its slots | Tray never holds more jobs on a worker than its slots, and Carte never reports more running than its slots. |
| Placement decisions are explained | Every dispatched job has Tray's placement note, and the Tray log has a `dispatched to` line for it. |
| Every job finished | Nothing failed, was lost or was left behind. |

## Running it

You need a pentaho-kettle 10.1 checkout with the Tray plugin from CWDI-189 or later, built: `engine` and `core`
`target/classes`, plus `plugins/tray/assemblies/plugin/target/pentaho-tray-plugin-*.zip`. You also need Java 21,
Maven and Python 3. No Python packages are needed.

```sh
KETTLE_DIR=~/src/pentaho-kettle loadtest/run.sh /tmp/tray-loadtest
WORKER_SLOTS="2 2 8" KETTLE_DIR=... loadtest/run.sh /tmp/tray-loadtest --jobs 100 --burst 40 --long-share 0.4
```

- Tray runs on :8570 (`TRAY_PORT`) with an in-memory database and 5-second heartbeats.
- On PostgreSQL (CWDI-463): set `TRAY_DB_URL=jdbc:postgresql://host:port/db`, `TRAY_DB_USER` and `TRAY_DB_PASSWORD`.
  Give Tray an empty database: the run leaves its jobs there.
- The workers run on :8681 and up.
- The script stops everything it started when it exits, including on Ctrl-C.
- Run `python3 loadtest/loadtest.py --help` for the load options: job count, burst size, short and long lengths, seed
  and grace period.

## Results

- [2026-12-11](results/2026-12-11/report.md): PASS. 60 jobs on 4 workers (2, 3, 4 and 6 slots), all on one machine.
