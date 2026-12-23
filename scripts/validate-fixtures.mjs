// Validates every fixture in api/fixtures against its schema in api/openapi.yaml,
// and fails if a fixture file has no schema mapping (so new fixtures can't go unchecked).
//
//   node scripts/validate-fixtures.mjs
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import { parse } from 'yaml';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const spec = parse(readFileSync(join(ROOT, 'api', 'openapi.yaml'), 'utf8'));

const ajv = new Ajv2020({ strict: false, allErrors: true });
addFormats(ajv);
ajv.addSchema({ $id: 'tray', components: spec.components });

const ref = (name) => ({ $ref: `tray#/components/schemas/${name}` });

// Response wrappers are written inline in the spec; read them from there so they can't drift.
// Their local refs (#/components/...) are rewritten to point at the registered spec.
const responseSchema = (path, method, status = '200') =>
  JSON.parse(
    JSON.stringify(spec.paths[path][method].responses[status].content['application/json'].schema)
      .replaceAll('"#/components/', '"tray#/components/'),
  );

const map = {
  'environment.json': ref('Environment'),
  'workers.json': responseSchema('/workers', 'get'),
  'worker-detail.json': ref('WorkerDetail'),
  'worker-server-runs-ended.json': responseSchema('/workers/{id}/server-runs', 'delete'),
  'worker-details.json': { type: 'object', additionalProperties: ref('WorkerDetail') },
  'runs.json': responseSchema('/runs', 'get'),
  'metrics.json': responseSchema('/workers/{id}/metrics', 'get'),
  'registration.json': ref('Registration'),
  'registration-server-runs.json': ref('Registration'),
  'lease.json': ref('Lease'),
  'lease-pending.json': ref('Lease'),
  'lease-reregistered.json': ref('Lease'),
  'error-worker-secret.json': ref('Error'),
  'heartbeat.json': ref('Heartbeat'),
  'heartbeat-ack.json': ref('HeartbeatAck'),
  'heartbeat-ack-drain.json': ref('HeartbeatAck'),
  'error-unknown-worker.json': ref('Error'),
  'run-log.json': ref('RunLog'),
  'kept-log.json': ref('KeptLog'),
  'kept-log-off.json': ref('KeptLog'),
  'run-control.json': ref('RunControl'),
  'run-details-job.json': ref('RunDetails'),
  'run-details-job-stopped.json': ref('RunDetails'),
  'run-details-trans.json': ref('RunDetails'),
  'error-run-log-unsupported.json': ref('Error'),
  'jobs.json': responseSchema('/jobs', 'get'),
  'job.json': ref('Job'),
  'job-submission.json': ref('JobSubmission'),
  'job-placement.json': ref('PlacementPreview'),
  'event-batch.json': ref('EventBatch'),
  'run-events.json': responseSchema('/runs/{runId}/events', 'get'),
};

let failed = 0;
const files = readdirSync(join(ROOT, 'api', 'fixtures')).filter((f) => f.endsWith('.json')).sort();
for (const file of files) {
  const schema = map[file];
  if (!schema) {
    console.error(`✗ ${file}: no schema mapping in scripts/validate-fixtures.mjs`);
    failed++;
    continue;
  }
  const data = JSON.parse(readFileSync(join(ROOT, 'api', 'fixtures', file), 'utf8'));
  const validate = ajv.compile(schema);
  if (validate(data)) {
    console.log(`✓ ${file}`);
  } else {
    failed++;
    console.error(`✗ ${file}`);
    for (const e of validate.errors.slice(0, 10)) console.error(`    ${e.instancePath || '/'} ${e.message}`);
  }
}
for (const file of Object.keys(map)) {
  if (!files.includes(file)) {
    console.error(`✗ ${file}: mapped but missing; run npm run fixtures`);
    failed++;
  }
}

// Fixture coverage the Console relies on.
const workers = JSON.parse(readFileSync(join(ROOT, 'api', 'fixtures', 'workers.json'), 'utf8')).workers;
const states = new Set(workers.map((w) => w.state));
for (const s of spec.components.schemas.WorkerState.enum) {
  if (!states.has(s)) { console.error(`✗ workers.json has no ${s} worker`); failed++; }
}
if (!workers.some((w) => w.legacy)) { console.error('✗ workers.json has no legacy worker'); failed++; }
const runs = JSON.parse(readFileSync(join(ROOT, 'api', 'fixtures', 'runs.json'), 'utf8')).runs;
if (runs.length < 200) { console.error(`✗ runs.json has ${runs.length} runs, expected 200`); failed++; }

if (failed) {
  console.error(`\n${failed} problem(s)`);
  process.exit(1);
}
console.log(`\nall ${files.length} fixtures match the spec`);
