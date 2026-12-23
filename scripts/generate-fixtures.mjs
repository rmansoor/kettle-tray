// Generates the canonical mock fixtures in api/fixtures from a fixed seed and a fixed "now",
// so the output is identical on every run. The Helix Console mock (dev:mock) and the
// contract tests both read these files.
//
//   node scripts/generate-fixtures.mjs
import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const OUT = join(dirname(fileURLToPath(import.meta.url)), '..', 'api', 'fixtures');
const NOW = Date.parse('2026-12-08T10:05:00Z');
const HEARTBEAT_S = 15;
const LEASE_S = 60;
const RUN_RETENTION_DAYS = 10;
const GiB = 1024 ** 3;

// Small deterministic PRNG (mulberry32).
let seed = 0x7a11;
const rnd = () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = seed;
  t = Math.imul(t ^ (t >>> 15), t | 1);
  t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};
const pick = (xs) => xs[Math.floor(rnd() * xs.length)];
const int = (lo, hi) => lo + Math.floor(rnd() * (hi - lo + 1));
const iso = (ms) => new Date(ms).toISOString().replace(/\.\d{3}Z$/, 'Z');
const hex = (n) => Array.from({ length: n }, () => Math.floor(rnd() * 16).toString(16)).join('');

// One worker per state, plus a legacy 9.x worker registered through <masters>.
const specs = [
  { id: 'carte-worker-7f9c', name: 'worker-01', state: 'ONLINE', cores: 8, heap: 8, slots: 4, labels: { region: 'eu-west', tier: 'heavy' }, beatAgo: 6, inUse: 3 },
  { id: 'carte-worker-21ab', name: 'worker-02', state: 'DRAINING', cores: 8, heap: 8, slots: 4, labels: { region: 'eu-west', tier: 'heavy' }, beatAgo: 9, inUse: 1 },
  { id: 'carte-worker-5d03', name: 'worker-03', state: 'STALE', cores: 4, heap: 4, slots: 2, labels: { region: 'us-east', tier: 'light' }, beatAgo: 52, inUse: 2 },
  { id: 'carte-worker-90e1', name: 'worker-04', state: 'OFFLINE', cores: 4, heap: 4, slots: 2, labels: { region: 'us-east', tier: 'light' }, beatAgo: 3 * 3600, inUse: 0 },
  { id: 'carte-worker-c4d7', name: 'worker-05', state: 'PENDING', cores: 16, heap: 16, slots: 8, labels: { region: 'eu-west', tier: 'gpu' }, beatAgo: null, inUse: 0 },
  { id: 'carte-worker-0b6e', name: 'worker-06', state: 'DEREGISTERED', cores: 8, heap: 8, slots: 4, labels: { region: 'us-east', tier: 'heavy' }, beatAgo: 26 * 3600, inUse: 0 },
  { id: 'legacy-etl-box', name: 'etl-box (9.4)', state: 'ONLINE', cores: 4, heap: 6, slots: 2, labels: {}, beatAgo: null, inUse: 0, legacy: true },
];

const JOBS = ['load_dw', 'nightly_customer_sync', 'refresh_marts', 'archive_logs', 'billing_close'];
const TRANS = ['stg_orders', 'dim_customer', 'fact_sales', 'clean_addresses', 'import_ledger', 'score_leads'];
const ERRORS = [
  'Unexpected error during transformation metadata load',
  'Couldn\'t open database connection [dw_postgres]: Connection refused',
  'Table input - ERROR: relation "staging.orders_raw" does not exist',
  'Out of memory: Java heap space',
];

const workers = specs.map((s) => {
  const startedAt = NOW - int(2, 40) * 3600_000;
  const lastBeat = s.beatAgo == null ? null : NOW - s.beatAgo * 1000;
  const live = ['ONLINE', 'DRAINING', 'STALE'].includes(s.state) && !s.legacy;
  const heapMax = s.heap * GiB;
  return {
    workerId: s.id,
    name: s.name,
    advertisedUrl: s.legacy ? 'http://etl-box.corp.local:8081' : `https://${s.name}.internal:8081`,
    state: s.state,
    legacy: !!s.legacy,
    pdiVersion: s.legacy ? '9.4.0.0-343' : '10.1.0.2-301',
    ...(s.legacy ? {} : { javaVersion: '21.0.5', os: 'Linux 6.6 amd64' }),
    cpuCores: s.cores,
    maxHeapBytes: heapMax,
    slots: s.slots,
    labels: s.labels,
    // worker-04 runs a Tray plugin older than CWDI-217 and worker-03 one older than CWDI-230; legacy workers have none.
    capabilities: s.legacy || s.id === 'carte-worker-90e1' ? []
      : s.id === 'carte-worker-5d03' ? ['signed-dispatch'] : ['signed-dispatch', 'run-log', 'run-details', 'run-control'],
    startedAt: iso(startedAt),
    registeredAt: iso(startedAt + 4000),
    lastHeartbeatAt: lastBeat == null ? null : iso(lastBeat),
    leaseExpiresAt: lastBeat == null || ['OFFLINE', 'DEREGISTERED'].includes(s.state) ? null : iso(lastBeat + LEASE_S * 1000),
    heartbeatSeconds: HEARTBEAT_S,
    snapshot: live
      ? {
          at: iso(lastBeat),
          metrics: {
            heapUsedBytes: Math.round(heapMax * (0.25 + rnd() * 0.5)),
            heapMaxBytes: heapMax,
            cpuProcessMillis: int(1_000_000, 9_000_000),
            loadAverage: +(s.inUse * 0.7 + rnd()).toFixed(2),
            threadCount: int(90, 220),
            uptimeMs: lastBeat - startedAt,
            slotsInUse: s.inUse,
          },
          runningCount: s.inUse,
        }
      : null,
  };
});

// 200 runs over the retention window, newest first. Running runs line up with slotsInUse.
const runs = [];
for (const w of workers) {
  for (let i = 0; i < (w.snapshot?.runningCount ?? 0); i++) {
    const kind = rnd() < 0.5 ? 'job' : 'trans';
    const startedAt = NOW - int(30, 1800) * 1000;
    runs.push({
      workerId: w.workerId, workerName: w.name, carteId: `${hex(8)}-${hex(4)}-${hex(4)}`,
      trayJobId: rnd() < 0.7 ? `q-${int(88000, 88999)}` : null,
      kind, name: pick(kind === 'job' ? JOBS : TRANS), state: 'running', status: 'Running',
      error: null, startedAt: iso(startedAt), endedAt: null, durationMs: null,
    });
  }
}
const historical = workers.filter((w) => w.state !== 'PENDING');
while (runs.length < 200) {
  const w = pick(historical);
  const kind = rnd() < 0.4 ? 'job' : 'trans';
  const startedAt = NOW - int(5 * 60, RUN_RETENTION_DAYS * 86400 - 3600) * 1000;
  const durationMs = int(4, 3600) * 1000;
  const roll = rnd();
  const [state, status] =
    roll < 0.8 ? ['finished', 'Finished'] : roll < 0.93 ? ['failed', 'Finished (with errors)'] : ['stopped', 'Stopped'];
  runs.push({
    workerId: w.workerId, workerName: w.name, carteId: `${hex(8)}-${hex(4)}-${hex(4)}`,
    trayJobId: w.legacy || rnd() < 0.25 ? null : `q-${int(80000, 88999)}`,
    kind, name: pick(kind === 'job' ? JOBS : TRANS), state, status,
    error: state === 'failed' ? pick(ERRORS) : null,
    startedAt: iso(startedAt), endedAt: iso(startedAt + durationMs), durationMs,
  });
}
runs.sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt));

// Environment totals derived from the workers and runs above.
const count = (st) => workers.filter((w) => w.state === st).length;
const serving = workers.filter((w) => ['ONLINE', 'DRAINING'].includes(w.state));
const beatAges = workers
  .filter((w) => ['ONLINE', 'DRAINING', 'STALE'].includes(w.state) && w.lastHeartbeatAt)
  .map((w) => Math.round((NOW - Date.parse(w.lastHeartbeatAt)) / 1000));
const last24h = runs.filter((r) => Date.parse(r.startedAt) >= NOW - 86400_000);
const environment = {
  at: iso(NOW),
  workers: Object.fromEntries(['PENDING', 'ONLINE', 'DRAINING', 'STALE', 'OFFLINE', 'DEREGISTERED'].map((s) => [s, count(s)])),
  slots: {
    inUse: serving.reduce((n, w) => n + (w.snapshot?.metrics.slotsInUse ?? 0), 0),
    total: serving.reduce((n, w) => n + w.slots, 0),
  },
  queueDepth: 7,
  runs24h: { total: last24h.length, failed: last24h.filter((r) => r.state === 'failed').length },
  oldestHeartbeatAgeSeconds: beatAges.length ? Math.max(...beatAges) : null,
  approvalRequired: true,
};

// State history per worker, newest first.
const eventsFor = (w) => {
  const reg = Date.parse(w.registeredAt);
  const ev = [{ at: w.registeredAt, fromState: null, toState: environment.approvalRequired && w.state === 'PENDING' ? 'PENDING' : 'ONLINE', reason: 'registered', actor: 'worker' }];
  const beat = w.lastHeartbeatAt ? Date.parse(w.lastHeartbeatAt) : reg;
  if (w.state === 'DRAINING') ev.push({ at: iso(NOW - 600_000), fromState: 'ONLINE', toState: 'DRAINING', reason: 'drained by admin', actor: 'admin' });
  if (w.state === 'STALE' || w.state === 'OFFLINE') ev.push({ at: iso(beat + 3 * HEARTBEAT_S * 1000), fromState: 'ONLINE', toState: 'STALE', reason: 'missed 3 heartbeats', actor: 'reaper' });
  if (w.state === 'OFFLINE') ev.push({ at: iso(beat + LEASE_S * 1000), fromState: 'STALE', toState: 'OFFLINE', reason: 'lease expired', actor: 'reaper' });
  if (w.state === 'DEREGISTERED') ev.push({ at: iso(beat + 2000), fromState: 'ONLINE', toState: 'DEREGISTERED', reason: 'clean shutdown', actor: 'worker' });
  return ev.reverse();
};

// 24 h of 1-minute metric buckets for the main ONLINE worker.
// Server runs (CWDI-325): the main worker is approved, a second one waits for an administrator.
for (const w of workers) {
  if (w.legacy) continue;
  w.serverRuns = { state: 'not_offered', reason: 'The worker offers no keys for runs of the Pentaho Server.' };
}
workers[0].capabilities = [...workers[0].capabilities, 'server-runs-only'];
workers[0].serverRuns = { state: 'approved', fingerprint: '43dc 98f0 7d96 aed3 dd38 6a32 efc8 7ccb', approvedBy: 'admin', approvedAt: workers[0].registeredAt };
const main = workers[0];
const points = [];
let load = 1.5, heap = 0.4, slotsUsed = 2;
for (let t = NOW - 86400_000; t < NOW; t += 60_000) {
  load = Math.max(0.05, Math.min(main.cpuCores, load + (rnd() - 0.5) * 0.6));
  heap = Math.max(0.15, Math.min(0.95, heap + (rnd() - 0.5) * 0.04));
  if (rnd() < 0.08) slotsUsed = int(0, main.slots);
  points.push({
    at: iso(t),
    cpuLoadAvg: +load.toFixed(2), cpuLoadMax: +(load + rnd() * 0.8).toFixed(2),
    heapUsedAvg: Math.round(main.maxHeapBytes * heap), heapUsedMax: Math.round(main.maxHeapBytes * Math.min(1, heap + 0.05)),
    slotsInUseAvg: slotsUsed, slotsInUseMax: slotsUsed,
    threadsAvg: 120 + slotsUsed * 18, threadsMax: 130 + slotsUsed * 20,
  });
}

// Example request and response bodies for the worker endpoints.
// Public keys only; made for these examples.
const RUN_KEYS = [{"kty": "EC", "crv": "P-256", "x": "vaa4HzNfD6W_vz4V8_0l-F6D3FhvtqTPsoR2QoZc0r8", "y": "EvhnIqb2SilZ_sWpCyIPhFEYY62_15uEULCD75cs00M", "kid": "IdzYzlS8M__xs4dKRTPcbOuZjsbCx50hSS2kDxaBl_o", "use": "enc"}, {"kty": "EC", "crv": "P-256", "x": "G5o4ZjKO0pOcf0FkysUvS4iXthS9Ok43XlwGZpt0BRw", "y": "Ly7KzUEfzU85jM7tDWgG6TKGOhK2QFxqdoGxAvcBpUM", "kid": "aJteVWabpuYQIuJfb8jyeX1ru82PIIkB3IGJ0c7ME6o", "use": "sig"}];
const registration = {
  workerId: main.workerId, name: main.name, advertisedUrl: main.advertisedUrl, pdiVersion: main.pdiVersion,
  javaVersion: main.javaVersion, os: main.os, cpuCores: main.cpuCores, maxHeapBytes: main.maxHeapBytes,
  slots: main.slots, labels: main.labels, startedAt: main.startedAt, capabilities: ['signed-dispatch', 'run-log', 'run-details', 'run-control'],
  // CWDI-364: what the worker has installed, sent at registration only
  plugins: [{ id: 'cdc-plugin', version: '1.2.0', source: 'plugin-manager', folder: 'plugins/cdc-plugin', steps: ['CdcInput', 'CdcOutput'], jobEntries: [] }],
};
const heartbeat = {
  seq: 412, at: main.lastHeartbeatAt, metrics: main.snapshot.metrics,
  runs: runs.filter((r) => r.workerId === main.workerId).slice(0, 3).map((r) => ({
    carteId: r.carteId, kind: r.kind, name: r.name, status: r.status,
    ...(r.error ? { error: r.error } : {}),
    ...(r.startedAt ? { startedAt: r.startedAt } : {}),
    ...(r.endedAt ? { endedAt: r.endedAt } : {}),
    ...(r.trayJobId ? { trayJobId: r.trayJobId } : {}),
  })),
};

// Jobs (CWDI-187): fixed, no PRNG, so earlier fixtures don't shift. The 7 QUEUED ones match environment.queueDepth.
const jobId = (n) => `6f1c2d7e-${String(n).padStart(4, '0')}-4a1b-8c2d-${String(n).padStart(12, '0')}`;
const job = (n, state, extra = {}) => ({
  jobId: jobId(n),
  state,
  kind: n % 3 === 0 ? 'trans' : 'job',
  name: ['load_dw', 'refresh_marts', 'export_claims', 'nightly_close', 'sync_crm', 'score_risk', 'archive_logs', 'rebuild_cube', 'push_feeds', 'audit_extract', 'billing_run'][n % 11],
  source: n % 4 === 0 ? { type: 'repository', path: `/public/etl/job_${n}`, repository: 'prod' } : { type: 'file', path: `/etl/job_${n}.${n % 3 === 0 ? 'ktr' : 'kjb'}` },
  parameterNames: n % 2 ? ['RUN_DATE'] : ['DB_PASSWORD', 'RUN_DATE'],
  variableNames: [],
  requiredLabels: n % 5 === 0 ? { tier: 'heavy' } : {},
  priority: [9, 9, 7, 5, 5, 5, 3, 5, 5, 5, 5][n % 11],
  timeoutSeconds: n % 2 ? 3600 : null,
  maxAttempts: 1,
  attempts: ['QUEUED', 'CANCELLED'].includes(state) ? 0 : 1,
  submittedAt: iso(NOW - (20 - n) * 60_000),
  submittedBy: n % 4 === 0 ? 'admin' : 'submitter',
  workerId: null,
  carteId: null,
  dispatchedAt: null,
  startedAt: null,
  endedAt: null,
  placement: null,
  error: null,
  ...extra,
});
const placed = (n, minutesAgo) => ({
  workerId: workers[0].workerId,
  carteId: `b2c1-${n}`,
  dispatchedAt: iso(NOW - minutesAgo * 60_000),
  placement: `${workers[0].workerId}: 1 of 4 slots free, load 0.29/core, 5.2 GiB heap free (3 eligible)`,
});
const jobs = [
  ...[1, 2, 3, 4, 5, 6, 7].map((n) => job(n, 'QUEUED')),
  job(8, 'RUNNING', { ...placed(8, 6), startedAt: iso(NOW - 6 * 60_000 + 2000) }),
  job(9, 'DISPATCHED', placed(9, 0)),
  job(10, 'FINISHED', { ...placed(10, 14), startedAt: iso(NOW - 14 * 60_000 + 2000), endedAt: iso(NOW - 9 * 60_000) }),
  job(11, 'CANCELLED', { endedAt: iso(NOW - 12 * 60_000), error: 'cancelled by admin' }),
];
const submission = {
  kind: 'job',
  source: { type: 'file', path: '/etl/load_dw.kjb' },
  name: 'load_dw',
  parameters: { RUN_DATE: '2026-12-08', DB_PASSWORD: 'never-returned' },
  requiredLabels: { region: 'eu-west' },
  priority: 7,
  timeoutSeconds: 3600,
  maxAttempts: 1,
};

const files = {
  'environment.json': environment,
  'jobs.json': { jobs },
  'job.json': jobs[7],
  'job-submission.json': submission,
  'job-placement.json': {
    jobId: jobs[0].jobId,
    workerId: workers[0].workerId,
    reason: `${workers[0].workerId}: 3 of 4 slots free, load 0.29/core, 62% heap free; best of 2 eligible`,
    candidates: [
      { workerId: workers[0].workerId, score: 0.7412, freeSlots: 3, excludedBecause: null },
      { workerId: workers[1].workerId, score: 0.4018, freeSlots: 1, excludedBecause: null },
      ...workers.slice(2).filter((w) => w.state !== 'ONLINE').map((w) => ({ workerId: w.workerId, score: null, freeSlots: 0, excludedBecause: w.state.toLowerCase() })),
    ],
  },
  'workers.json': { workers: [...workers].sort((a, b) => a.name.localeCompare(b.name)) },
  'worker-detail.json': { ...main, events: eventsFor(main) },
  // CWDI-384: the answer to ending the approval, with the server runs still going
  'worker-server-runs-ended.json': {
    ...main,
    serverRuns: {
      state: 'needs_approval',
      reason: 'An administrator approves runs of the Pentaho Server on this worker after comparing the fingerprint of its keys with the worker\'s log.',
      fingerprint: main.serverRuns.fingerprint,
      stillGoing: [
        { jobId: '5d1e0c2a-6a3b-4c8e-9f10-2b3c4d5e6f70', runId: '8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f', name: 'load_dw', ownerName: 'suzy', state: 'running', since: main.registeredAt },
        { jobId: '7a2b3c4d-1e2f-4a5b-8c9d-0e1f2a3b4c5d', runId: '1b2c3d4e-5f60-4718-92a3-b4c5d6e7f809', name: 'refresh_sales', ownerName: 'pat', state: 'dispatched', since: main.registeredAt },
      ],
    },
  },
  'worker-details.json': Object.fromEntries(workers.map((w) => [w.workerId, { ...w, events: eventsFor(w) }])),
  'runs.json': { runs, nextCursor: null },
  'metrics.json': { workerId: main.workerId, step: '1m', points },
  'registration.json': registration,
  'registration-server-runs.json': { ...registration, capabilities: [...registration.capabilities, 'server-runs-only'], runKeys: RUN_KEYS },
  'lease.json': { workerId: main.workerId, workerState: 'ONLINE', leaseSeconds: LEASE_S, heartbeatSeconds: HEARTBEAT_S, workerSecret: 'q9Zp1x3TfV0b-sample-secret-4kLm8RwYc2Nd7Ue5Hj' },
  'lease-reregistered.json': { workerId: main.workerId, workerState: 'ONLINE', leaseSeconds: LEASE_S, heartbeatSeconds: HEARTBEAT_S },
  'error-worker-secret.json': { error: 'worker_secret_mismatch', message: 'Worker carte-worker-7f9c is registered with a different secret. An admin can reset it (POST /api/v1/workers/carte-worker-7f9c/reset-secret).' },
  'lease-pending.json': { workerId: workers[4].workerId, workerState: 'PENDING', leaseSeconds: LEASE_S, heartbeatSeconds: HEARTBEAT_S },
  'heartbeat.json': heartbeat,
  'heartbeat-ack.json': { workerState: 'ONLINE', desiredState: 'ONLINE', leaseSeconds: LEASE_S, heartbeatSeconds: HEARTBEAT_S, acceptedSeq: 412 },
  'heartbeat-ack-drain.json': { workerState: 'DRAINING', desiredState: 'DRAINING', leaseSeconds: LEASE_S, heartbeatSeconds: HEARTBEAT_S, acceptedSeq: 97 },
  'run-log.json': {
    text: [
      '2026/12/08 10:03:12 - load_dw - Start of job execution',
      '2026/12/08 10:03:12 - load_dw - Starting entry [stg_orders]',
      '2026/12/08 10:03:40 - Table input.0 - Finished processing (I=48210, O=0, R=0, W=48210, U=0, E=0)',
      '2026/12/08 10:03:41 - load_dw - Starting entry [fact_sales]',
    ].map((l) => l + '\n').join(''),
    nextLine: 1842, truncated: false, more: false, running: true,
  },
  'error-run-log-unsupported.json': { error: 'run_log_unsupported', message: "This worker doesn't offer run logs to Tray: its Tray plugin is older than CWDI-230, or its address is http:// and log_allow_http isn't on there." },
  'run-details-job.json': {
    kind: 'job', state: 'running', layoutId: 'kq3VtE0m9bN2xYwA',
    layout: {
      nodes: [
        { name: 'Start', copy: 0, type: 'SPECIAL', category: 'General', missing: false, x: 64, y: 96 },
        { name: 'stg_orders', copy: 0, type: 'TRANS', category: 'General', missing: false, x: 208, y: 96 },
        { name: 'fact_sales', copy: 0, type: 'TRANS', category: 'General', missing: false, x: 352, y: 96 },
        { name: 'Mail on error', copy: 0, type: 'MAIL', category: 'Mail', missing: false, x: 352, y: 224 },
      ],
      hops: [
        { from: 'Start', fromCopy: 0, to: 'stg_orders', toCopy: 0, kind: 'unconditional', enabled: true },
        { from: 'stg_orders', fromCopy: 0, to: 'fact_sales', toCopy: 0, kind: 'success', enabled: true },
        { from: 'stg_orders', fromCopy: 0, to: 'Mail on error', toCopy: 0, kind: 'failure', enabled: true },
      ],
      notes: [{ text: 'Every night at two, for ${REGION}', x: 64, y: 16, width: 240, height: 32 }],
      truncated: false,
    },
    entries: [
      { name: 'Start', copy: 0, execution: 1, state: 'finished', started: '2026-12-08T10:03:12Z', ended: '2026-12-08T10:03:12Z', ms: 2, result: true, errors: 0, opens: false },
      { name: 'stg_orders', copy: 0, execution: 1, state: 'finished', started: '2026-12-08T10:03:12Z', ended: '2026-12-08T10:03:40Z', ms: 28114, result: true, errors: 0, opens: true },
      { name: 'fact_sales', copy: 0, execution: 1, state: 'running', started: '2026-12-08T10:03:41Z', opens: true },
    ],
  },
  // The first case of the shared example, stopped-job.json in pentaho-kettle (plugins/tray) and pentaho-platform.
  'run-details-job-stopped.json': {
    kind: 'job', state: 'stopped', layoutId: 'kq3VtE0m9bN2xYwA',
    entries: [['Start', true], ['Left', true], ['Right'], ['After left']].map(([name, result]) => ({
      name, copy: 0, execution: 1, state: result ? 'finished' : 'stopped', started: '2026-12-08T10:03:12Z', ended: '2026-12-08T10:03:40Z', ms: 28000, ...(result && { result }), errors: 0, opens: false,
    })),
  },
  'run-details-trans.json': {
    kind: 'trans', state: 'running', execution: { number: 1, started: '2026-12-08T10:03:41Z' }, layoutId: 'Zb81uQnLr5TgPe0c',
    layout: {
      nodes: [
        { name: 'Read orders', copy: 0, type: 'TableInput', category: 'Input', missing: false, x: 64, y: 96, copies: 1 },
        { name: 'Check customer', copy: 0, type: 'DBLookup', category: 'Lookup', missing: false, x: 240, y: 96, copies: 2 },
        { name: 'Write fact_sales', copy: 0, type: 'TableOutput', category: 'Output', missing: false, x: 416, y: 96, copies: 1 },
        { name: 'Rejected rows', copy: 0, type: 'TextFileOutput', category: 'Output', missing: false, x: 240, y: 224, copies: 1 },
      ],
      hops: [
        { from: 'Read orders', fromCopy: 0, to: 'Check customer', toCopy: 0, kind: 'normal', enabled: true },
        { from: 'Check customer', fromCopy: 0, to: 'Write fact_sales', toCopy: 0, kind: 'normal', enabled: true },
        { from: 'Check customer', fromCopy: 0, to: 'Rejected rows', toCopy: 0, kind: 'error', enabled: true },
      ],
      notes: [],
      truncated: false,
    },
    steps: [
      { name: 'Read orders', state: 'finished', read: 0, written: 48210, input: 48210, output: 0, updated: 0, rejected: 0, errors: 0, ms: 9120, rowsPerSecond: 5286 },
      { name: 'Check customer', state: 'running', read: 41200, written: 41188, input: 41200, output: 0, updated: 0, rejected: 12, errors: 0, ms: 79100, rowsPerSecond: 521 },
      { name: 'Write fact_sales', state: 'running', read: 41000, written: 41000, input: 0, output: 41000, updated: 0, rejected: 0, errors: 0, ms: 79000, rowsPerSecond: 519 },
      { name: 'Rejected rows', state: 'running', read: 12, written: 12, input: 0, output: 13, updated: 0, rejected: 0, errors: 0, ms: 79000, rowsPerSecond: 0 },
    ],
  },
  'kept-log.json': { state: 'kept', keptAt: '2026-12-08T10:03:45Z', expiresAt: '2026-12-22T10:03:41Z', shortened: false, truncated: false, details: true, retentionDays: 14 },
  'kept-log-off.json': { state: 'off', reason: 'no_key', shortened: false, truncated: false, details: false, retentionDays: 14 },
  'run-control.json': { applied: true, state: 'stopping', jobCancelled: false },
  'error-unknown-worker.json': { error: 'unknown_worker', message: 'No worker carte-worker-7f9c; register again.' },
};

mkdirSync(OUT, { recursive: true });
for (const [name, body] of Object.entries(files)) {
  writeFileSync(join(OUT, name), JSON.stringify(body, null, 2) + '\n');
}
console.log(`wrote ${Object.keys(files).length} fixtures to ${OUT}`);
