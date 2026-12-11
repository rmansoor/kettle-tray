#!/usr/bin/env python3
"""
Tray dispatch load test (CWDI-192): drives a running Tray and its Carte workers, samples them, and writes a report.

Submits a mix of short and long sleep jobs (sleep.kjb on every worker), samples GET /workers and the active jobs every
second until the queue drains, then checks the placement rule:

  1. No worker sits idle while another has queued work it could take: no worker has a free slot for longer than
     the grace period (one dispatch interval plus one heartbeat) while jobs are queued.
  2. No worker goes over its slots: Tray never holds more jobs on a worker than its slots, and Carte never reports
     more running than its slots.
  3. Placement decisions are explained: every dispatched job carries Tray's placement note, and the Tray log has a
     "dispatched to" line for every dispatch.

Standard library only. run.sh starts Tray and the workers and calls this; see loadtest/README.md.
"""

import argparse
import csv
import json
import random
import re
import statistics
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ACTIVE = ("QUEUED", "DISPATCHED", "RUNNING")
ENDED = ("FINISHED", "FAILED", "CANCELLED", "LOST")


def call(base, token, method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(base + "/api/v1" + path, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token)
    req.add_header("Accept", "application/json")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.loads(r.read() or b"null")


def iso(t):
    return datetime.fromtimestamp(t, timezone.utc).strftime("%H:%M:%S")


def parse_ts(s):
    return datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp() if s else None


class Sampler(threading.Thread):
    """Every `interval` seconds: workers (state, slots, Carte's own figures) and the jobs Tray holds."""

    def __init__(self, base, admin, interval):
        super().__init__(daemon=True)
        self.base, self.admin, self.interval = base, admin, interval
        self.samples = []
        self.stop = threading.Event()
        self.errors = 0

    def run(self):
        while not self.stop.is_set():
            t = time.time()
            try:
                workers = call(self.base, self.admin, "GET", "/workers")["workers"]
                jobs = call(self.base, self.admin, "GET",
                            "/jobs?state=QUEUED&state=DISPATCHED&state=RUNNING&limit=500")["jobs"]
                self.samples.append({"t": t, "workers": workers, "jobs": jobs})
            except (urllib.error.URLError, OSError, ValueError):
                self.errors += 1
            self.stop.wait(max(0.0, self.interval - (time.time() - t)))


def plan(n, seed, short, long_, long_share):
    """n jobs: (name, seconds, priority). Mostly short, some long; a few urgent ones jump the queue."""
    rnd = random.Random(seed)
    out = []
    for i in range(n):
        is_long = rnd.random() < long_share
        secs = rnd.randint(*long_) if is_long else rnd.randint(*short)
        prio = 9 if rnd.random() < 0.1 else 5
        out.append((f"{'long' if is_long else 'short'}-{i:03d}", secs, prio))
    return out


def submit(base, token, job_path, name, secs, prio):
    body = {"kind": "job", "source": {"type": "file", "path": job_path}, "name": name,
            "parameters": {"SLEEP_SECONDS": str(secs)}, "priority": prio, "timeoutSeconds": 600, "maxAttempts": 1}
    return call(base, token, "POST", "/jobs", body)["jobId"]


def analyse(samples, jobs, slots, grace, tray_log):
    """The three pass rules, plus per-worker figures. Returns (checks, per_worker, gaps)."""
    checks = []

    # 2. Over slots, from Tray's side (jobs it holds per worker) and Carte's (its own running count).
    over_tray, over_carte = [], []
    for s in samples:
        held = {}
        for j in s["jobs"]:
            if j["state"] in ("DISPATCHED", "RUNNING") and j["workerId"]:
                held[j["workerId"]] = held.get(j["workerId"], 0) + 1
        for w in s["workers"]:
            wid = w["workerId"]
            if held.get(wid, 0) > w["slots"]:
                over_tray.append((s["t"], wid, held[wid], w["slots"]))
            m = (w.get("snapshot") or {}).get("metrics") or {}
            if m.get("slotsInUse", 0) > w["slots"]:
                over_carte.append((s["t"], wid, m["slotsInUse"], w["slots"]))

    # 1. Idle while queued: a worker with a free slot (by Tray's count) while jobs wait, for longer than the grace.
    gaps = []  # (worker, start, seconds)
    open_since = {}
    for s in samples:
        queued = sum(1 for j in s["jobs"] if j["state"] == "QUEUED")
        held = {}
        for j in s["jobs"]:
            if j["state"] in ("DISPATCHED", "RUNNING") and j["workerId"]:
                held[j["workerId"]] = held.get(j["workerId"], 0) + 1
        for w in s["workers"]:
            wid = w["workerId"]
            idle = queued > 0 and w["state"] == "ONLINE" and held.get(wid, 0) < w["slots"]
            if idle and wid not in open_since:
                open_since[wid] = s["t"]
            elif not idle and wid in open_since:
                gaps.append((wid, open_since[wid], s["t"] - open_since.pop(wid)))
    end = samples[-1]["t"] if samples else 0
    for wid, start in open_since.items():
        gaps.append((wid, start, end - start))
    long_gaps = [g for g in gaps if g[2] > grace]

    checks.append(("No worker idle while work it could take is queued",
                   not long_gaps,
                   f"longest free-slot gap while jobs were queued: {max((g[2] for g in gaps), default=0):.1f} s "
                   f"(grace {grace:.0f} s: one dispatch interval plus one heartbeat); "
                   f"{len(long_gaps)} gap(s) over the grace"))
    checks.append(("No worker over its slots",
                   not over_tray and not over_carte,
                   f"Tray held more jobs than slots in {len(over_tray)} sample(s); "
                   f"Carte reported more running than slots in {len(over_carte)} sample(s)"))

    # 3. Explained: a placement note on every dispatched job, and a log line per dispatch.
    dispatched = [j for j in jobs.values() if j.get("dispatchedAt") or j.get("workerId")]
    unexplained = [j["name"] for j in dispatched if not j.get("placement")]
    log_lines = {}
    if tray_log and Path(tray_log).exists():
        for line in Path(tray_log).read_text(errors="replace").splitlines():
            m = re.search(r"job ([0-9a-f-]{36}) dispatched to (\S+) \((.*)\)$", line)
            if m:
                log_lines[m.group(1)] = (m.group(2), m.group(3))
    missing_log = [j["name"] for j in dispatched if j["jobId"] not in log_lines] if tray_log else []
    checks.append(("Placement decisions are explained",
                   not unexplained and not missing_log,
                   f"{len(dispatched)} dispatched job(s): {len(unexplained)} without a placement note, "
                   f"{len(missing_log)} without a 'dispatched to' line in the Tray log"
                   + ("" if tray_log else " (no Tray log given)")))

    ended_ok = sum(1 for j in jobs.values() if j["state"] == "FINISHED")
    checks.append(("Every job finished", ended_ok == len(jobs),
                   f"{ended_ok} of {len(jobs)} finished; others: "
                   + (", ".join(f"{j['name']} {j['state']}" for j in jobs.values() if j["state"] != "FINISHED") or "none")))

    # Per worker: jobs, slot-seconds used, utilisation over the busy window.
    first = min((parse_ts(j["dispatchedAt"]) for j in jobs.values() if j.get("dispatchedAt")), default=0)
    last = max((parse_ts(j["endedAt"]) for j in jobs.values() if j.get("endedAt")), default=0)
    window = max(1.0, last - first)
    per_worker = {}
    for wid, n in slots.items():
        mine = [j for j in jobs.values() if j.get("workerId") == wid]
        used = sum((parse_ts(j["endedAt"]) or last) - (parse_ts(j["startedAt"]) or parse_ts(j["dispatchedAt"]) or last)
                   for j in mine)
        loads = [((w.get("snapshot") or {}).get("metrics") or {}).get("loadAverage")
                 for s in samples for w in s["workers"] if w["workerId"] == wid]
        loads = [x for x in loads if isinstance(x, (int, float)) and x >= 0]
        per_worker[wid] = {"slots": n, "jobs": len(mine), "slot_seconds": used,
                           "utilisation": used / (n * window), "load_avg": statistics.mean(loads) if loads else None,
                           "long": sum(1 for j in mine if j["name"].startswith("long"))}
    return checks, per_worker, gaps, window


def svg_timeline(samples, slots, path):
    """Small multiples: jobs Tray holds on each worker against its slots, and the queue depth, over time."""
    if not samples:
        return
    t0, t1 = samples[0]["t"], samples[-1]["t"]
    span = max(1.0, t1 - t0)
    rows = list(slots) + ["queue"]
    w, h, left, top, gap = 760, 70, 150, 20, 18
    height = top + len(rows) * (h + gap) + 20
    peak_queue = max(1, max(sum(1 for j in s["jobs"] if j["state"] == "QUEUED") for s in samples))
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{left + w + 20}" height="{height}" '
           'font-family="system-ui, sans-serif" font-size="12">',
           '<rect width="100%" height="100%" fill="#fff"/>']
    for i, row in enumerate(rows):
        y0 = top + i * (h + gap)
        cap = slots.get(row, peak_queue)
        pts = []
        for s in samples:
            if row == "queue":
                v = sum(1 for j in s["jobs"] if j["state"] == "QUEUED")
            else:
                v = sum(1 for j in s["jobs"] if j["workerId"] == row and j["state"] in ("DISPATCHED", "RUNNING"))
            x = left + (s["t"] - t0) / span * w
            y = y0 + h - min(v, cap * 1.2) / (cap * 1.2) * h
            pts.append(f"{x:.1f},{y:.1f}")
        label = f"queued (peak {peak_queue})" if row == "queue" else f"{row} ({cap} slots)"
        out.append(f'<text x="{left - 8}" y="{y0 + h / 2 + 4}" text-anchor="end" fill="#333">{label}</text>')
        out.append(f'<rect x="{left}" y="{y0}" width="{w}" height="{h}" fill="#f6f7f9"/>')
        if row != "queue":
            ycap = y0 + h - cap / (cap * 1.2) * h
            out.append(f'<line x1="{left}" x2="{left + w}" y1="{ycap:.1f}" y2="{ycap:.1f}" stroke="#c0392b" '
                       'stroke-dasharray="4 3"/>')
        colour = "#8a6d00" if row == "queue" else "#2563eb"
        out.append(f'<polyline fill="none" stroke="{colour}" stroke-width="1.6" points="{" ".join(pts)}"/>')
    out.append(f'<text x="{left}" y="{height - 4}" fill="#666">0 s</text>')
    out.append(f'<text x="{left + w}" y="{height - 4}" text-anchor="end" fill="#666">{span:.0f} s</text>')
    out.append("</svg>")
    Path(path).write_text("\n".join(out))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--tray", default="http://127.0.0.1:8570")
    ap.add_argument("--admin-token", required=True)
    ap.add_argument("--submit-token", required=True)
    ap.add_argument("--job", required=True, help="absolute path of sleep.kjb as the workers see it")
    ap.add_argument("--jobs", type=int, default=60)
    ap.add_argument("--burst", type=int, default=30, help="jobs submitted at once at the start")
    ap.add_argument("--trickle", type=float, default=2.0, help="seconds between the remaining submissions")
    ap.add_argument("--short", default="3-10", help="short job seconds, min-max")
    ap.add_argument("--long", default="30-60", help="long job seconds, min-max")
    ap.add_argument("--long-share", type=float, default=0.25)
    ap.add_argument("--seed", type=int, default=192)
    ap.add_argument("--workers", type=int, required=True, help="how many workers must be ONLINE before starting")
    ap.add_argument("--grace", type=float, default=7.0, help="seconds a slot may stay free while jobs are queued")
    ap.add_argument("--tray-log")
    ap.add_argument("--timeout", type=float, default=900)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)

    deadline = time.time() + 120
    while True:
        workers = call(a.tray, a.admin_token, "GET", "/workers")["workers"]
        online = [w for w in workers if w["state"] == "ONLINE" and w.get("snapshot")]
        if len(online) >= a.workers:
            break
        if time.time() > deadline:
            sys.exit(f"only {len(online)} of {a.workers} workers ONLINE with a heartbeat after 120 s")
        time.sleep(1)
    slots = {w["workerId"]: w["slots"] for w in sorted(online, key=lambda w: w["workerId"])}
    print(f"{len(slots)} workers ONLINE: " + ", ".join(f"{k} ({v} slots)" for k, v in slots.items()), flush=True)

    sampler = Sampler(a.tray, a.admin_token, 1.0)
    sampler.start()
    started = time.time()
    rng = lambda s: tuple(int(x) for x in s.split("-"))
    todo = plan(a.jobs, a.seed, rng(a.short), rng(a.long), a.long_share)
    ids = {}
    for i, (name, secs, prio) in enumerate(todo):
        if i >= a.burst:
            time.sleep(a.trickle)
        ids[submit(a.tray, a.submit_token, a.job, name, secs, prio)] = (name, secs, prio)
    print(f"submitted {len(ids)} jobs in {time.time() - started:.0f} s "
          f"({sum(1 for n, _, _ in ids.values() if n.startswith('long'))} long)", flush=True)

    while time.time() - started < a.timeout:
        states = [call(a.tray, a.admin_token, "GET", f"/jobs/{i}")["state"] for i in ids]
        if all(s in ENDED for s in states):
            break
        time.sleep(2)
    time.sleep(2)
    sampler.stop.set()
    sampler.join()
    took = time.time() - started

    jobs = {i: call(a.tray, a.admin_token, "GET", f"/jobs/{i}") for i in ids}
    checks, per_worker, gaps, window = analyse(sampler.samples, jobs, slots, a.grace, a.tray_log)
    svg_timeline(sampler.samples, slots, out / "timeline.svg")

    with open(out / "jobs.csv", "w", newline="") as f:
        wr = csv.writer(f)
        wr.writerow(["name", "seconds", "priority", "state", "worker", "submitted", "dispatched", "started", "ended",
                     "wait_s", "placement"])
        for i, (name, secs, prio) in ids.items():
            j = jobs[i]
            wait = (parse_ts(j["dispatchedAt"]) - parse_ts(j["submittedAt"])) if j.get("dispatchedAt") else ""
            wr.writerow([name, secs, prio, j["state"], j.get("workerId") or "", j["submittedAt"],
                         j.get("dispatchedAt") or "", j.get("startedAt") or "", j.get("endedAt") or "",
                         f"{wait:.1f}" if wait != "" else "", j.get("placement") or ""])
    with open(out / "samples.csv", "w", newline="") as f:
        wr = csv.writer(f)
        wr.writerow(["time", "worker", "state", "slots", "tray_held", "carte_slots_in_use", "load_average",
                     "heap_used_mb", "queued"])
        for s in sampler.samples:
            queued = sum(1 for j in s["jobs"] if j["state"] == "QUEUED")
            for w in s["workers"]:
                m = (w.get("snapshot") or {}).get("metrics") or {}
                held = sum(1 for j in s["jobs"] if j["workerId"] == w["workerId"] and j["state"] != "QUEUED")
                wr.writerow([iso(s["t"]), w["workerId"], w["state"], w["slots"], held, m.get("slotsInUse", ""),
                             m.get("loadAverage", ""), round(m["heapUsedBytes"] / 2**20) if "heapUsedBytes" in m else "",
                             queued])

    waits = [parse_ts(j["dispatchedAt"]) - parse_ts(j["submittedAt"]) for j in jobs.values() if j.get("dispatchedAt")]
    urgent = [parse_ts(jobs[i]["dispatchedAt"]) - parse_ts(jobs[i]["submittedAt"])
              for i, (_, _, p) in ids.items() if p == 9 and jobs[i].get("dispatchedAt")]
    passed = all(ok for _, ok, _ in checks)
    lines = [
        "# Tray dispatch load test (CWDI-192)",
        "",
        f"**Result: {'PASS' if passed else 'FAIL'}** · {datetime.now(timezone.utc):%Y-%m-%d %H:%M} UTC · "
        f"{len(jobs)} jobs on {len(slots)} workers ({sum(slots.values())} slots) in {took:.0f} s",
        "",
        "| Check | Result | Detail |",
        "| --- | --- | --- |",
        *[f"| {name} | {'pass' if ok else '**FAIL**'} | {detail} |" for name, ok, detail in checks],
        "",
        "## Load",
        "",
        f"- {a.burst} jobs submitted at once, then one every {a.trickle:g} s; short jobs {a.short} s, long {a.long} s "
        f"({a.long_share:.0%} long); about 10% at priority 9, the rest 5. Seed {a.seed}.",
        f"- Wait from submit to dispatch: median {statistics.median(waits):.1f} s, max {max(waits):.1f} s"
        + (f"; priority-9 jobs median {statistics.median(urgent):.1f} s." if urgent else "."),
        f"- {len(sampler.samples)} samples, one a second ({sampler.errors} failed).",
        "",
        "## Where the jobs ran",
        "",
        "| Worker | Slots | Jobs | of them long | Slot-seconds | Utilisation | Mean load average |",
        "| --- | --- | --- | --- | --- | --- | --- |",
        *[f"| {wid} | {p['slots']} | {p['jobs']} | {p['long']} | {p['slot_seconds']:.0f} | {p['utilisation']:.0%} | "
          + (f"{p['load_avg']:.2f}" if p["load_avg"] is not None else "—") + " |" for wid, p in per_worker.items()],
        "",
        f"Utilisation is slot-seconds over slots × the {window:.0f} s from the first dispatch to the last end.",
        *([] if len({round(p["load_avg"], 2) for p in per_worker.values() if p["load_avg"] is not None}) > 1 else [
            "",
            "Every worker reported the same load average: they share one machine, so the load weight couldn't",
            "separate them in this run and placement came down to free slots and heap. Run workers on separate",
            "machines to exercise the load term."]),
        "",
        "![Jobs held per worker against its slots (dashed), and the queue](timeline.svg)",
        "",
        "## Free-slot gaps while jobs were queued",
        "",
        "Free by Tray's count: a finished run frees its slot when the worker's next heartbeat reports it, and Tray",
        "fills it on its next dispatch pass, so short gaps are expected.",
        "",
        "| Worker | Gaps | Longest |",
        "| --- | --- | --- |",
        *[f"| {wid} | {sum(1 for g in gaps if g[0] == wid)} | "
          f"{max((g[2] for g in gaps if g[0] == wid), default=0):.1f} s |" for wid in slots],
        "",
        "Files: `jobs.csv` (every job: worker, times, placement note), `samples.csv` (every worker every second),",
        "`timeline.svg`.",
    ]
    (out / "report.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines[:4 + 2 + len(checks) + 1]))
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
