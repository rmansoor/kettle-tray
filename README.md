# Tray

Tray is a worker registry and dispatcher for Kettle (Pentaho Data Integration) Carte workers.

- **Carte 10.1+ registers itself.** It registers on start, sends a heartbeat every 15 s with metrics and run changes, and one at once when a run ends, and deregisters on shutdown.
- **Tray is the source of truth.** It knows which workers exist, their state, their capacity, and which jobs and transformations ran where.
- **Admins see it in Helix Console.** Pentaho Server proxies `/api/tray/*` to Tray for the Console's **Tray** tab. Only users with Administer Security can use it.

Older Carte versions (9.x, 10.0) can still register through the legacy `<masters>` call and show up as legacy workers.

**Running Tray or adding Carte workers?** Start with the [administrator guide](docs/admin-guide.md): installing Tray and the Carte plugin, registration and approval, labels and plugins, fair sharing, allowed folders, every `tray.*` setting with its default, and troubleshooting.

## Status

Phase 1 is in progress.

- **Contract** (CWDI-169, done): [`api/openapi.yaml`](api/openapi.yaml), the OpenAPI 3.1 contract for every endpoint in phases 1–3, plus mock data in [`api/fixtures/`](api/fixtures).
- **Registry service** (CWDI-172): [`server/`](server) is a Java 21, Spring Boot 4 service. It handles registration, heartbeats, deregistration, admin removal, the worker list and detail, environment totals, and the reaper that marks silent workers STALE and then OFFLINE.

- **Metrics** (CWDI-176): each heartbeat adds to a 1-minute and a 1-hour bucket. `GET /api/v1/workers/{id}/metrics?from=&to=&step=1m|5m|1h` serves averages and peaks of load, heap, slots in use and threads. The step is coarsened for long ranges: `1m` up to 24 h, `5m` up to 7 days, and `1h` for anything reaching past the 7 days of minute data. Expired buckets are dropped every `tray.metrics.prune-interval` (1 h).

- **Drain / resume** (CWDI-177): `POST /api/v1/workers/{id}/drain` stops new jobs going to a worker (it finishes what it runs; a STALE worker comes back DRAINING); `.../resume` undoes it. Both survive re-registration.
  - **A worker can drain itself** (CWDI-181) before it shuts down, with its own secret, to finish its runs without getting new ones. That drain ends when it registers again; an admin's drain stays, and so does a missing approval. An admin can't resume a worker that is shutting down; the API marks it with `shuttingDown: true`.

- **Approval** (CWDI-179): with `tray.approval-required=true`, new workers wait in `PENDING` (no jobs, no slots counted) until an admin calls `POST /api/v1/workers/{id}/approve`; approval survives re-registration. An admin rejects a pending worker with `DELETE /api/v1/workers/{id}?force=true`.

- **Run logs** (CWDI-230): `GET /api/v1/runs/{workerId}/{carteId}/log` fetches part of a run's log from its worker, for admins. See [Run logs](#run-logs-cwdi-230).
- **Run details** (CWDI-247): `GET /api/v1/runs/{workerId}/{carteId}/details` fetches a run's steps or entries with their figures, and where they are drawn, for admins. See [Run details](#run-details-cwdi-247).

- **Legacy intake** (CWDI-180): PDI 9.x and 10.0 Cartes whose `<masters>` entry points at Tray register through `POST /kettle/registerSlave/` with that entry's user name and password. They show as legacy workers (no slots, no live figures) and never get jobs. Off until `tray.legacy.username` and `tray.legacy.password` are set.

- **Legacy status polling** (CWDI-180): with `tray.legacy.poll-interval` set (e.g. `30s`), Tray asks each legacy worker's Carte for `/kettle/status/?xml=Y` with the `tray.carte.*` account. An answer counts as a heartbeat and fills in its figures; a worker that stops answering goes STALE, then OFFLINE.
  - **Worker ranges are required.** Legacy registration needs only the `tray.legacy.*` login, which every old Carte keeps in plain text, so anyone who reads one could register a host of their own and be sent the `tray.carte.*` login. Polling therefore stays off, with an error in the log, until `tray.workers.allowed-cidrs` is set. Keep the ranges narrow: without approval mode, any host inside them can still register and be polled.
  - **Approved workers only.** With `tray.approval-required=true`, a legacy worker that still waits for approval is listed as registered (`PENDING`, without figures) but isn't polled, so it never gets the login. Polling starts on the next pass after an admin approves it.
  - **https only by default.** The login isn't sent to `http://` workers, so they aren't polled, unless `tray.legacy.poll-allow-http=true`. Old Cartes without SSL need that setting; the login then travels unencrypted, so use it only on a network you trust.
  - Redirects are never followed.

| Path | Contents |
| --- | --- |
| [`api/openapi.yaml`](api/openapi.yaml) | OpenAPI 3.1 contract |
| [`api/fixtures/`](api/fixtures) | Canonical mock data: 7 workers (every state plus a legacy worker), 200 runs, 24 h of metrics, and example request and response bodies |
| [`server/`](server) | The Tray service |
| [`scripts/`](scripts) | Fixture generator and validator |

## Run Tray

```sh
cd server
./mvnw spring-boot:run -Dspring-boot.run.profiles=dev
```

The `dev` profile uses an in-memory database, the tokens `dev-registration-token` and `dev-admin-token-0000`, and allows loopback worker addresses. It runs in evaluation mode on 127.0.0.1 (CWDI-462). Tray listens on port 8070.

```sh
curl -X POST localhost:8070/api/v1/workers -H 'Authorization: Bearer dev-registration-token' \
  -H 'Content-Type: application/json' -d @../api/fixtures/registration.json
curl localhost:8070/api/v1/environment -H 'Authorization: Bearer dev-admin-token-0000'
```

### Modes (CWDI-462)

Tray runs in one of two modes, set with `tray.mode` (`TRAY_MODE`). It says at start which one, and why.

- **production** (the default): Tray on its own, for workers on other machines. Tray refuses to start, listing every problem, unless:
  - every token is strong: at least 32 characters, at least 10 different ones, and no placeholder such as `changeme` or `test-`. Make each with `openssl rand -base64 32`;
  - Tray serves https (`server.ssl.*`), or answers on loopback only (`server.address=127.0.0.1`) behind a TLS proxy on the same machine, or `tray.http.allowed=true` is set for a TLS proxy on another machine (a WARN at every start);
  - `tray.dev-mode` is off;
  - the database is PostgreSQL (CWDI-463). H2 is for evaluation only.

  Approval of new workers is on unless `tray.approval-required=false` (a WARN at every start).
- **evaluation**: a try-out on one machine, and the Tray bundled with a Helix server. Tray must answer on loopback only (`server.address=127.0.0.1`), or it refuses to start. Approval is off unless set, and tokens need 16 characters.

**Upgrading from an earlier Tray:** a Tray run on its own now starts in production mode. Before you upgrade, either give it https and strong tokens, or set `tray.mode=evaluation` with `server.address=127.0.0.1` if it only serves this machine. Approval of new workers is now on by default in production, so already registered workers stay approved but new ones wait.

Outside dev, Tray won't start without both tokens:

| Setting | Env var | Default |
| --- | --- | --- |
| `tray.mode` | `TRAY_MODE` | `production`; or `evaluation` (see Modes) |
| `tray.http.allowed` | `TRAY_HTTP_ALLOWED` | false. Production only: serve plain http on more than loopback, behind a TLS proxy on another machine. Logs a WARN at every start |
| `tray.registration-token` | `TRAY_REGISTRATION_TOKEN` | none (required; at least 32 characters in production, 16 in evaluation) |
| `tray.admin-token` | `TRAY_ADMIN_TOKEN` | none (required; at least 32 characters in production, 16 in evaluation) |
| `tray.submit-token` | `TRAY_SUBMIT_TOKEN` | empty: only the admin token can submit jobs. At least 16 characters, different from the other two. It can submit jobs and read and cancel its own, nothing else |
| `tray.submitters.<name>` | `TRAY_SUBMITTERS_<NAME>`, for a name without dashes (an underscore there becomes a dot, which Tray refuses at startup) | none. A named submit token (CWDI-209), e.g. `tray.submitters.studio-pipelines=<token>`: it can do what the submit token can, and Tray records `<name>` as the submitter of the jobs it queues, so only it (and admins) can read their live run events. Names are 1-32 lower-case letters, digits and dashes; each token at least 16 characters and used by nothing else |
| `spring.datasource.url` | `SPRING_DATASOURCE_URL` | `jdbc:h2:file:./data/tray`, for evaluation only. Production mode needs PostgreSQL (`jdbc:postgresql://host:5432/tray`); see `docs/examples/tray-production.properties` and "Database" in the admin guide |
| `tray.heartbeat-seconds` | `TRAY_HEARTBEAT_SECONDS` | 15 |
| `tray.lease-seconds` | `TRAY_LEASE_SECONDS` | 60 |
| `tray.stale-after-missed-heartbeats` | `TRAY_STALE_AFTER_MISSED_HEARTBEATS` | 3 |
| `tray.approval-required` | `TRAY_APPROVAL_REQUIRED` | follows the mode: true in production, false in evaluation. False in production logs a WARN at every start |
| `tray.dev-mode` | `TRAY_DEV_MODE` | false. Evaluation mode only: production refuses to start with it |
| `tray.workers.allowed-cidrs` | `TRAY_WORKERS_ALLOWEDCIDRS` | empty: any address except loopback, link-local, wildcard and multicast. Set it to your worker subnets in production, e.g. `10.20.0.0/16,fd00:20::/64`. Checked at registration and on every connection |
| `tray.workers.connect-timeout` | `TRAY_WORKERS_CONNECTTIMEOUT` | 5s |
| `tray.workers.read-timeout` | `TRAY_WORKERS_READTIMEOUT` | 30s |
| `tray.event-retention` | `TRAY_EVENT_RETENTION` | 90d |
| `tray.carte.username`, `tray.carte.password` | `TRAY_CARTE_USERNAME`, `TRAY_CARTE_PASSWORD` | empty. A shared Carte account, only for workers whose Tray plugin predates CWDI-217. Tray sends it only when `tray.workers.allowed-cidrs` is set, and never to a worker that checks signatures. Leave it empty once every worker signs |
| `tray.carte.allow-http` | `TRAY_CARTE_ALLOW_HTTP` | false: the `tray.carte.*` login is never sent to an `http://` worker, so one with an older plugin gets no jobs. `true` sends it unencrypted, with a warning at start-up. Legacy polling has its own setting |
| `tray.legacy.username`, `tray.legacy.password` | `TRAY_LEGACY_USERNAME`, `TRAY_LEGACY_PASSWORD` | empty: legacy intake off. The user name and password in the old Cartes' `<masters>` entry for Tray (CWDI-180) |
| `tray.legacy.poll-interval` | `TRAY_LEGACY_POLL_INTERVAL` | unset: no polling. How often Tray polls legacy workers' status; needs `tray.carte.username`, and stays off while `tray.workers.allowed-cidrs` is empty |
| `tray.legacy.poll-allow-http` | `TRAY_LEGACY_POLL_ALLOW_HTTP` | false: the `tray.carte.*` login is never sent to an `http://` legacy worker, so such workers aren't polled. `true` sends it unencrypted, with a warning at start-up |
| `tray.dispatch.enabled`, `tray.dispatch.interval` | `TRAY_DISPATCH_ENABLED`, `TRAY_DISPATCH_INTERVAL` | true, 2s |
| `tray.dispatch.ack-timeout` | `TRAY_DISPATCH_ACKTIMEOUT` | 2m: a dispatched job its worker hasn't reported by then is lost |
| `tray.dispatch.values-allow-http` | `TRAY_DISPATCH_VALUESALLOWHTTP` | false: a job with parameter or variable values only goes to a worker with an `https://` address, or on this machine (loopback). Until one is free it waits and says why. `true` sends the values unencrypted to `http://` workers too, with a warning at start-up. Jobs without values go anywhere |
| `tray.dispatch.refused-retry` | `TRAY_DISPATCH_REFUSEDRETRY` | 2m: a worker that refused a job is asked again for it after this long (CWDI-328) |
| `tray.long-runs.hours` | `TRAY_LONGRUNS_HOURS` | 4: with a worker labelled `pool=long`, long runs go only to such workers and other runs never do (CWDI-652). A run is long when it is submitted with `longRun: true`, or when its pipeline's last runs took longer than this at the median. Without such a worker nothing changes. See "Long runs" in the admin guide |
| `tray.dispatch.preview-slots` | `TRAY_DISPATCH_PREVIEWSLOTS` | 1: slots of each worker for runs of the Pentaho Server (`server_runs_only`) kept free for previews of its designer (0 to 64), so a preview doesn't wait behind long loads. Other runs leave them free; previews may use any slot. A worker always keeps one slot for other runs; other workers keep all theirs. Previews also go first in the queue and aren't held back by fair sharing (CWDI-329) |
| `tray.dispatch.preview-max-seconds` | `TRAY_DISPATCH_PREVIEWMAXSECONDS` | 120: the longest a preview may run (1 to 3600). A preview without `timeoutSeconds` gets this; one asking for more is refused with 400. Tray ends it at that time, as any job at its timeout (CWDI-329) |
| `tray.runs.retention-days` | `TRAY_RUNS_RETENTIONDAYS` | 14: runs not updated for this many days are deleted with their kept logs, and so are jobs that ended this long ago |
| `tray.runs.logs.key` | `TRAY_RUNS_LOGS_KEY` | empty: no logs are kept. 32 random bytes in Base64 that encrypt the kept logs. See [Kept run logs](#kept-run-logs-cwdi-250) |
| `tray.runs.logs.key-file` | `TRAY_RUNS_LOGS_KEYFILE` | empty. Instead of the key: a file with the key in its first line and older keys in the next |
| `tray.runs.logs.old-keys` | `TRAY_RUNS_LOGS_OLDKEYS` | empty. Keys used before, separated by commas, so that what they encrypted can still be read |
| `tray.runs.lost-after` | `TRAY_RUNS_LOSTAFTER` | 24h: the unfinished runs of a worker that has been offline this long end as `lost` |
| `tray.runs.logs.retention-days` | `TRAY_RUNS_LOGS_RETENTIONDAYS` | 14: kept logs are deleted this many days after the run ended. If `tray.runs.retention-days` is shorter, that time counts for the logs too |
| `tray.runs.logs.max-size` | `TRAY_RUNS_LOGS_MAXSIZE` | 5MB of text for one log. Of a longer one, Tray keeps the first fifth and the end, and says so |
| `tray.runs.logs.total-size` | `TRAY_RUNS_LOGS_TOTALSIZE` | 2GB for all kept logs, compressed. The oldest are deleted first, and their runs say so |
| `tray.runs.log-allow-http` | `TRAY_RUNS_LOG_ALLOW_HTTP` | false: Tray fetches run logs only from `https://` workers. `true` allows `http://`, where logs travel unencrypted, with a warning at start-up; the worker must allow it too (`log_allow_http`) |
| `tray.runs.log-timeout` | `TRAY_RUNS_LOG_TIMEOUT` | 4s: the most time a worker may take over one log request, up to its last byte. Keep it below `tray.timeoutMs` (5000) in Pentaho Server's `tray.properties`, or its proxy gives up before Tray can say why |
| `tray.placement.slots-weight`, `load-weight`, `heap-weight` | `TRAY_PLACEMENT_SLOTSWEIGHT`, ... | 1, 0.5, 0.25 |
| `tray.placement.rest-after` | `TRAY_PLACEMENT_RESTAFTER` | 3: failures in a row, caused by the worker, after which it rests (CWDI-335) |
| `tray.placement.rest-min`, `rest-max` | `TRAY_PLACEMENT_RESTMIN`, `TRAY_PLACEMENT_RESTMAX` | 5m, 1h: the first rest, and the longest; each rest in a row is twice as long |

### Jobs (CWDI-186)

A scheduler or pipeline queues Kettle jobs and transformations with the submit token:

```bash
curl -X POST https://tray.internal:8443/api/v1/jobs \
  -H "Authorization: Bearer $TRAY_SUBMIT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"kind":"job","source":{"type":"file","path":"/etl/load_dw.kjb"},
       "parameters":{"RUN_DATE":"2026-12-10"},"requiredLabels":{"region":"eu-west"},"priority":7}'
```

The queue is in Tray's database, so it survives a restart. Higher `priority` (0-9, default 5) goes first, then
submission order. Answers list parameter and variable *names* only: their values can hold credentials, and Tray
keeps them only to hand them to Carte: they are removed when the job ends, and the job itself after
`tray.runs.retention-days`. Database backups made before that still hold them. `GET /api/v1/jobs/{id}`, `.../attempts` and
`POST /api/v1/jobs/{id}/cancel` work with the submit token that queued the job, and with the admin token; listing the queue (`GET /api/v1/jobs`) is admin-only.

Tray sends each job to the least-used worker that can take it (CWDI-188). A worker can take it when it is `ONLINE`
(not draining or stale), has every `requiredLabels` entry, and has a free slot; jobs whose run the worker hasn't reported yet count as busy,
so a burst spreads out and a heartbeat taken just before a job arrived can't make its slot look free (CWDI-341). Among those, the highest score wins: a weighted mean
of the share of slots free, 1 - load per core and the share of heap free (`tray.placement.slots-weight`,
`load-weight`, `heap-weight`; defaults 1, 0.5, 0.25). On a tie, the worker that has waited longest since its last
job wins. `GET /api/v1/jobs/{id}/placement` (admin) shows where a queued job would go now and why every other
worker was passed over.

Tray learns from past runs (CWDI-333). It keeps the last 20 ended runs of each pipeline. A pipeline is keyed by
`source.id`, the repository's stable id for the file, when the submitter sends one, so a rename or a move keeps the
history; otherwise by kind, source type, repository and path. After 3 finished runs a job shows `expected`: the median
time and the "usually at most" time (90th percentile, not the longest) of the finished runs, and estimates of the memory (`heapBytes`) and processor time (`cpuMs`)
a run takes. Heartbeats report the whole worker, so those two are the worker's rise during each run divided by the
runs it held, with runs that had the worker to themselves weighing more; they are marked `"basis": "estimate"`.
Placement prefers an eligible worker with room for the expected memory (heap not used and not reserved for jobs just
sent to it) and says so in the reason; when no worker has room, the score decides as before. A job is never refused
over an estimate. Pipelines not run for 90 days are dropped (`tray.history.prune-interval`, 1 h).

A queued job also shows `expectedWait`, how long it will probably wait for a worker (CWDI-336): a range, never a
promise. Tray plays the queue forward once per request over the slots of the `ONLINE` workers. Each slot comes free
now, or when the run it holds is expected to end; the queued jobs, in dispatch order, each take the first slot that
frees on a worker whose labels they match. So it is the work ahead divided over the free slots, not a plain sum. The
low end uses each pipeline's usual time, the high end its "usually at most" time; a run or job ahead without history
leaves the high end open (`maxMs` null, `unknownAhead` counts them). Only the first 500 queued jobs are forecast.

A worker that keeps failing rests for a while (CWDI-335). Only failures the worker causes count: a run lost because
it restarted, went away or never reported the run, and a dispatch it couldn't be reached for or answered with a server
error. A run that fails with a step error is the pipeline's fault and doesn't count, and runs lost together in one
incident (the same cause within 30 seconds) count once. After `tray.placement.rest-after` (3) such failures in a row,
the worker gets no new runs for `rest-min` (5 minutes), twice as long for each rest in a row, up to `rest-max`
(1 hour); a run that finishes well starts the count over. While it rests, placement passes it over whenever another
`ONLINE` worker has the job's labels, even a busy one, and uses it only when it is the only one; the reason says so.
The queue forecast follows the same rule. `GET /api/v1/workers/{id}` shows `resting` (until when, how many failures,
the last one), and an admin ends a rest at once with `POST /api/v1/workers/{id}/clear-rest`.

A job may also name `preferredLabels`, for instance the zone its data is in. They are never required: among the
workers that may run the job, those with more of them win before load and memory room, and the reason names the
matches. The forecast uses `requiredLabels` only.

A job may also declare the `plugins` it needs (CWDI-365): `[{"id":"cdc-plugin","steps":["CdcInput"]}]`, with the
Kettle ids of the steps and job entries it uses from each, as its submitter read them from the pipeline and the
pipelines it calls (Kettle's own steps left out). Tray sends it only to workers whose reported plugins (CWDI-364)
provide every one of them, matched by step and job-entry id, so a plugin packaged under another id still counts; a
plugin declared without steps or job entries is matched by its id. While no worker that could run it has them, it
waits with `missing_plugins`, and `missingPlugins` names the plugins to install (those of the worker that lacks the
fewest); that list is safe to show to whoever may see the job. Unlike the other waits, a job with `timeoutSeconds`
fails once that time has passed since it was submitted, still without such a worker; its `error` names the plugins.

**Upgrading to CWDI-365:** workers whose Tray plugin is older than CWDI-364 report no plugins, and Tray doesn't check
them: it can't know what they have. If one gets a job and lacks a plugin, the run fails as it starts, as before
(CWDI-387). Upgrade the Tray plugin on every worker to have Tray place by plugins everywhere. A worker that reports an
empty list has no plugins and gets no job that declares any. Submitters that send no `plugins` are placed as before.

Every `tray.dispatch.interval` (2 s), and at once after a heartbeat that frees a slot (CWDI-341), Tray sends queued
jobs to their workers with `POST /kettle/trayRun`, which the
Tray Carte plugin adds (CWDI-189). Parameter and variable values go in the request body, never in a URL. Tray
connects only to the address it checked (CWDI-183) and signs the call with the worker's secret
([CWDI-217](#signed-calls-to-workers-cwdi-217)). From then on the worker's heartbeat moves the job: `DISPATCHED → RUNNING → FINISHED` or
`FAILED`. A worker that refuses the job or can't be reached is skipped for that job and the job goes back in the
queue. After `tray.dispatch.refused-retry` (2 min) a worker that refused is asked again, since the cause may be gone
(a setting made, a file deployed). A job never fails for want of a worker (CWDI-328): it waits, and `waitingCode`
says why (`no_worker`, `all_busy`, `no_matching_worker`, `missing_plugins`, `held_fair_share`, `workers_refused`,
`setting_missing`).
The caller decides how long it may wait and cancels it then. `placement` has the details, such as worker ids and the
setting to change, which are for administrators. A worker that answers that it is
shutting down isn't skipped for good: Tray marks it as drained, and it can get the job once it registers again. A job Carte rejects as invalid (400) fails at once.
If Carte doesn't answer in time, the job stays `DISPATCHED` and the next heartbeat says whether it started, so a job
never runs twice.

Tray also watches the jobs workers hold (CWDI-190). If a worker goes `OFFLINE` (its lease ends) or deregisters, or
doesn't report a dispatched run within `tray.dispatch.ack-timeout` (2 min), its job is `LOST`, or goes back in the
queue while it has attempts left (`maxAttempts`, default 1: ETL isn't always safe to run twice). A `STALE` worker
isn't given up on yet: it usually comes back with its runs still going. A worker that registers with a new start time
was restarted, so the runs it hadn't ended are `lost` at once, and their jobs `LOST` or queued again by the same rule. The
runs of a worker that stays away end as `lost` after `tray.runs.lost-after`; if it comes back and reports one, its report
counts. A run past its `timeoutSeconds` is stopped on
Carte (`stopTrans` / `stopJob`) and the job fails. Cancelling a dispatched or running job stops it on Carte too.
`GET /api/v1/jobs/{id}/attempts` lists every dispatch: the worker, the Carte run and how it ended.

Health and readiness are at `/actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness`.

## Checks

```sh
npm ci && npm run check     # lint the spec and validate the fixtures
cd server && ./mvnw verify  # service tests; responses are checked against the spec
```

CI runs both. The service tests run on H2 and on PostgreSQL 17.

## Worker states

`PENDING → ONLINE ⇄ STALE → OFFLINE`, and `ONLINE ⇄ DRAINING`. Any state can move to `DEREGISTERED`. Registering again returns the worker to `ONLINE`, or to `PENDING` when approval is required.

A worker is `STALE` after 3 missed heartbeats and `OFFLINE` when its 60 s lease ends.

## Defaults

| Setting | Default |
| --- | --- |
| Heartbeat interval | 15 s (Tray can change it in each response) |
| Lease | 60 s |
| Mode | Production (`tray.mode`): https, strong tokens and approval required |
| Approval for new workers | On in production, off in evaluation (`tray.approval-required`) |
| Run history and ended jobs | 14 days (configurable) |
| Worker state history | 90 days |
| Metrics | 1-minute buckets for 7 days, 1-hour roll-ups for 90 days |
| Plugin packages (CWDI-366) | At most 200 MB each (`tray.plugins.max-package-mb`), kept in `data/plugin-packages` (`tray.plugins.dir`) |
| Workers updating their plugins at once | 1 per wanted set (`tray.plugins.max-updating-per-label`) |

## Security

| Link | Auth |
| --- | --- |
| Carte → Tray | Bearer registration token (one per environment), plus the worker's own secret in `X-Tray-Worker-Secret`. The first registration of an id issues the secret (or stores one the worker brings); re-registering, heartbeats, draining itself and deregistering need it, so the shared token can't take over another worker. Tray's database has only a value to check it with. An admin resets a lost secret with `POST /api/v1/workers/{id}/reset-secret` |
| Pentaho Server → Tray | Bearer admin service token from `tray.properties` |
| Carte → Tray, plugin packages (CWDI-366) | Bearer registration token, plus the worker's own secret: only a package in that worker's wanted set, while its update needs it |
| Scheduler / pipeline → Tray | Bearer submit token: `tray.submit-token`, or a named one (`tray.submitters.<name>`). Submit jobs, and read, cancel and follow the live events of the jobs it submitted (any job's, for admins). Every holder of `tray.submit-token` is the one submitter `submitter`: give each caller its own named token to keep their runs' events apart |
| Carte → Tray, run events (CWDI-209) | Bearer registration token, plus the worker's signature in `X-Tray-Signature` (the CWDI-217 scheme, signed by the worker this time): Tray checks it with the worker's secret, so the secret doesn't travel and a push can't be replayed or changed. Only the worker a job is dispatched to, for its current Carte run, may push its events |
| Tray → Carte | Cluster service account (Carte basic auth or JAAS) |
| Browser → Pentaho Server | Existing session; `/pentaho/plugin/helix-tray/api/*` requires Administer Security |

Tray rejects an `advertisedUrl` that points to a loopback, link-local, wildcard or multicast address unless it runs
in dev mode (evaluation mode only), and with `tray.workers.allowed-cidrs` set, any address outside those ranges. It checks the address
again on every connection and connects only to the address it checked (CWDI-183).

## License

Apache License 2.0. See [LICENSE](LICENSE).

## Keeping worker plugins in step (CWDI-366)

An admin chooses the plugins each worker label must have, and Tray brings its workers to them, one at a time, without
cutting off a run.

1. **Upload the packages.** `POST /api/v1/plugins/packages?file=<id>-<version>.hpk`, with the raw `.hpk` as the body.
   - Tray reads only `helix-plugin.json`, from the zip's directory, without extracting anything. The entry may be at
     most 64 KB, and the zip may have at most 10000 entries.
   - The id and version must match the file name, and the kind must be `pdi` or `both`.
   - Tray doesn't check signatures. Each worker checks a package against its own `trusted-keys.json` before it stages
     it.
2. **Set the wanted plugins** of `*` (every worker) or of a label written `key=value`:
   `PUT /api/v1/plugins/wanted/region=eu-west` with `{"plugins": {"cdc-plugin": "1.3.0"}, "removeOthers": false}`.
   - Versions are exact, and each must be an uploaded package.
   - A worker's wanted plugins are the union of the sets its labels select. Two sets that want different versions of
     one plugin are a **conflict** on that worker: it is shown, and nothing changes there.
3. **Tray tells each worker that differs.** Its heartbeat ack carries `plugins`: the packages, each with a download
   path. The worker:
   - downloads them with its secret (`GET /api/v1/workers/{id}/plugin-packages/{sha256}`), checks them and stages them;
   - drains itself and waits for its runs to end, with no time limit;
   - exits, so that its launcher or service manager starts it again. Kettle applies the staged changes before it
     loads its plugins (CWDI-361).

   The worker reports each step in `Heartbeat.pluginSync`: `staging`, `waiting_for_runs`, `restarting` or `failed`.
   When it registers again with the wanted plugins, it is in step.
4. **Follow it** with `GET /api/v1/plugins/status`. Each worker a wanted set applies to has its changes and one state:
   `in_step`, `differs`, `queued`, `staging`, `waiting_for_runs`, `restarting`, `failed`, `conflict` or
   `not_supported`. A worker's Tray plugin must advertise `plugin-sync`.

Rules:
- **One worker per wanted set updates at a time** (`tray.plugins.max-updating-per-label`). The others are `queued`,
  the lowest worker id first.
- **A worker that is updating gets no new jobs.** Dispatch leaves it out with the reason "updating its plugins", and a
  job waits for it as for a busy worker.
- **A failed update isn't tried again** until the wanted set changes.
- **Downloads are narrow.** A worker may download only a package in its wanted set, and only while its update needs
  it. Every download is in the audit log, and so is every upload, wanted-set change and step of an update.
- **What isn't covered:** Tray's restart in place (CWDI-459) restarts Carte inside the same JVM and stops runs, so a
  plugin update doesn't use it.

From the command line, with the Tray jar:

```sh
java -jar tray-server.jar plugins upload cdc-plugin-1.3.0.hpk --url https://tray.example --token-file ~/.tray-admin
java -jar tray-server.jar plugins set-wanted region=eu-west wanted.json --url https://tray.example --token-file ~/.tray-admin
java -jar tray-server.jar plugins status --url https://tray.example --token-file ~/.tray-admin
```

The admin token comes from `--token-file` (a file only you can read) or `TRAY_ADMIN_TOKEN`, never from an option value.
`plugins` never starts a server.

## Signed calls to workers (CWDI-217)

Tray signs every call it makes to a worker whose Tray plugin advertises `signed-dispatch`: starting a job
(`/kettle/trayRun/`) and stopping one (`/kettle/trayStop/`). The header is
`X-Tray-Signature: v1 t=<unix seconds>,n=<nonce>,s=<HMAC-SHA256>`. The key comes from the worker's own secret: both
sides derive it. Tray's database doesn't have it, only a value to check a secret with. Tray takes the key from the secret
that a worker sends with every heartbeat, and keeps it in memory. So after Tray restarts, it starts and stops runs on a
worker once that worker has reported, normally within `tray.heartbeat-seconds`; until then jobs wait and say so. Carte leaves these two paths out of
its basic auth, and the plugin refuses any call that isn't signed, is signed for another worker, is more than 60 s
off its clock, or was already used. So no Carte account is shared between workers, and one worker's secret opens
only that worker.

**Upgrading from a Tray that stored the SHA-256 hash:** Tray replaces the stored values when it starts, and workers notice
nothing. Copies of the database from before that still have the old values, so reset the workers' secrets once
(`POST /api/v1/workers/{id}/reset-secret`); each worker gets a new one by itself. An older Tray can't read the new values: to
go back, reset the secrets there too.

## Workers for runs of the Pentaho Server (CWDI-325)

A worker gets runs of the Pentaho Server only when all of this holds:

- **It offers two keys.** At registration it sends `runKeys`: two public P-256 keys, one to receive a run's package
  (`use: enc`) and one to sign its claims (`use: sig`), each with its thumbprint (RFC 7638) as `kid`. The private
  halves never leave the worker. Tray refuses a key with a private part, on another curve, with a wrong `kid`, or one
  key for both uses, and stores nothing.
- **It takes server runs only.** It announces `server-runs-only`: the worker itself refuses jobs from a file or its
  own repository, and Tray doesn't send it any.
- **Its address is https**, or loopback, and it registers with Tray over https, or from the same machine. A proxy that
  ends https must be named in `tray.server-runs.trusted-proxies` (addresses or ranges) and set `X-Forwarded-Proto`
  itself; from anyone else the header is ignored. This matters most for a proxy on Tray's own machine: one that
  adds no header at all looks like a local caller, and then plain http behind it would count as safe. `server.forward-headers-strategy` must stay off.
- **An administrator approved it.** `GET /workers/{id}` shows `serverRuns`: its state and the keys' `fingerprint`.
  The worker writes the same fingerprint in its log. After comparing the two, an administrator approves with
  `PUT /workers/{id}/server-runs` and `{"fingerprint": "…"}`; a different fingerprint is refused.
  `DELETE /workers/{id}/server-runs` ends the approval.

The approval belongs to the keys, the address and the labels the worker had when it was given. When the worker
registers with other keys, another address or other labels, or no longer takes server runs only, or an administrator
resets its secret, the approval ends and the worker's events say why. Registering again with the same ones, e.g. after
lost contact, keeps it. Approving, ending and refused approvals are audit lines.

### The worker installed with the Pentaho Server (CWDI-330)

A Pentaho Server package can bring Tray and one worker on the same machine. Its first start makes the worker's keys
and writes the worker id and the keys' fingerprint into Tray's settings:

```properties
tray.bundled-worker.worker-id=<the bundled worker's id>
tray.bundled-worker.fingerprint=<fingerprint of its keys>
tray.workers.allowed-cidrs=127.0.0.1/32
```

With the launcher's second worker for long runs turned on (CWDI-652), it is approved the same way, with keys of its
own: `tray.bundled-worker.others.<its worker id>=<fingerprint of its keys>`.

Tray then approves runs of the Pentaho Server on that worker by itself, with `approvedBy: bundled setup` in the
approval and an audit line, when all of this holds:

- it is that worker id, and its keys have exactly that fingerprint;
- its address is a literal loopback address (`127.0.0.1`, `[::1]`), not a name such as `localhost`;
- it registered from this machine, with none of the headers a proxy adds;
- everything above for server runs holds too (two keys, server runs only).

It happens **once for each fingerprint**. When the approval ends later (an administrator ends it, the keys, address or
labels change, the secret is reset), Tray doesn't approve those keys by itself again; an administrator does, as for
any worker. A worker that doesn't qualify gets an event saying why, and waits for an administrator.

### Passwords in a worker's output (CWDI-386)

While a run of the Pentaho Server is going, the worker hides that run's passwords and its token, shown as `***`, in
everything it writes through Kettle's log, Java's logging (java.util.logging), log4j and the console. They stay hidden
there for 60 seconds after the run ends, for lines that come late. A line that can't be checked is written as
`[line withheld]` instead.

Some output never passes through the worker, so it can't be checked:

- trace or debug files that a JDBC driver writes by itself (for example a driver's own trace file setting);
- output of native code, such as a native database client library;
- a password written in pieces by different threads.

So on workers that take runs of the Pentaho Server, keep driver trace and debug logging off, and don't add
connection options that turn them on.

## Runs of the Pentaho Server

The server submits a job with `source.type: server`, its own `runId`, `source.kettle` (its Kettle line, e.g. `11.1`)
and `requestedBy`, over https and with a submit token of its own:

```properties
tray.submitters.studio-pipelines=<token>
tray.server-runs.servers.studio-pipelines=https://pentaho.internal:8443/pentaho
```

- **No values.** Such a job has no parameters or variables in Tray; the worker gets them from the server. The server's
  address is always the one set here, never one from a job.
- **Once per run id.** The same submit again answers 200 with the first job; other contents answer 409 `run_id_used`.
- **Who has it.** `GET /jobs/by-run/{runId}` shows the submitter the worker, the dispatch number and the worker's public
  keys (`assignment`) while a worker has the run. Every dispatch has a higher number, refusals included.
- **Codes only.** Tray stores an `errorCode` for such a run, never Kettle's text. The text is in the run's log.
- **When a worker can't reach the server**, it is asked again after a pause of 30 seconds, then longer. After
  `tray.server-runs.give-up-after` (15 minutes) the job fails with `server_unreachable`.

### Scan runs of the Pentaho Server (CWDI-513)

A data service scan (`POST /api/v1/rows` with `scan`, CWDI-492) can also be a run of the Pentaho Server, for workers
that take only those, such as the worker installed with the server. The server sends `source.type: server` with
`source.kettle`, its own `runId` and `requestedBy`, and no parameters or variables:

- Only a submitter named in `tray.server-runs.servers` may (403 `server_runs_not_allowed`), and a run id is used once
  (409 `run_id_used`).
- Tray places it only on a worker approved for runs of the server with that Kettle line, as for a job. Other scans
  never go to a worker that takes only runs of the server.
- The worker gets no path: it claims the pipeline from the server, sealed for it, as for any run of the server.
  While the rows flow, `GET /jobs/by-run/{runId}` answers the server with the worker, attempt 1 and its approved keys
  (`origin: scan`). Afterwards the run is gone: a scan is never queued or kept.
- It takes a slot and counts for its owner and project in fair sharing, like every scan.

## Run logs (CWDI-230)

`GET /api/v1/runs/{workerId}/{carteId}/log` returns the end of a run's log. Send the answer's `nextLine` as `fromLine`
to continue. Tray asks the worker each time with a signed call to `/kettle/trayLog/`; it never sends the shared
`tray.carte.*` login there.

Logs can hold SQL, host names and passwords, so:

- **Only the admin token** can read them here, as with the run history. A submit token reads only the logs of
  its own runs of the Pentaho Server, over https, with `GET /api/v1/jobs/{jobId}/log`. Every reading is audited.
- **https only**, unless both Tray (`tray.runs.log-allow-http`) and the worker (`log_allow_http`) allow http.
- **Nothing of these answers is kept.** They are `no-store`, and the text is never written to Tray's log. (Logs of ended
  runs are kept only as described below.) The audit log
  records each read: worker, run and position.
- **Limits:** 256 KiB of text and `tray.runs.log-timeout` per request.

A 404 means the run is gone; Carte keeps finished runs and their logs only for a while. A 409 means this worker can't
give the log now, and its `error` says why. The worker needs both the Tray plugin and a Carte engine from CWDI-230 or
later: with a newer plugin on an older engine, Carte asks for its own login and the answer is `run_log_unavailable`.

## Kept run logs (CWDI-250)

With an encryption key set, Tray keeps the log, the final figures and the diagram of every run that ended, for 14 days.
They can be read after the worker has dropped the run or is gone. Without a key, none are kept and the Tray page says so;
the run history works either way. Tray never makes a key itself:

```bash
openssl rand -base64 32 > /etc/tray/run-log-key && chmod 600 /etc/tray/run-log-key
export TRAY_RUNS_LOGS_KEYFILE=/etc/tray/run-log-key   # then restart Tray
```

- **Back the key up, apart from the database.** Without it, the logs kept so far can't be read by anybody. New logs are
  kept with the new key.
- **To change the key,** put the new one first and leave the old one in the next line (or in `tray.runs.logs.old-keys`)
  for as long as logs are kept. Tray's log names keys by an id that says nothing about them.
- **In the database** everything is compressed and then encrypted with AES-256-GCM, each record for its own worker and
  run. Names, times and errors in the run history aren't encrypted.
- **Deleted means deleted:** at start-up and every hour, and an expired log isn't shown even before that. Backups of the
  database keep what they hold until you delete them; encrypted logs in them need the key.
- **Fetching:** when a heartbeat says that a run ended, Tray asks the worker, two logs at a time and by the same rules as
  above: signed calls, allowed addresses, https unless http is allowed. If that fails, it tries again after 15 seconds,
  then after ever longer pauses of up to an hour, for 24 hours. After that the log is "not available", with the reason. A
  log is lost when the worker restarts or drops the run before Tray got it.
- **From the live stream (CWDI-651):** with a key set, Tray asks workers to stream the lines of each run's log as they
  are written (`logline` events; a worker with an older Tray plugin doesn't, and its logs are fetched as above). Tray
  holds them in memory, at most 5 MB per run and 256 MB in all, and keeps the log from them when the run ends, without
  asking the worker for the log. The worker sends the stream's end once it has written the run's log file, a few seconds
  after the run; Tray waits up to 30 seconds for it. Only workers that say they stream (capability `log-stream`) are
  asked to, and only for them does Tray wait. When the stream missed lines (a push failed, the worker's queue was full) Tray fetches
  only the rest, from the stream's last line on. A run over the memory caps, or streamed while Tray restarted, is
  fetched whole, as before. A line over 16 KiB is cut there and ends with `[line truncated]`; the worker's own file
  keeps it whole. Upgrade Tray before the workers: an older Tray refuses a push with `logline` events, and it never
  asks workers for them.
- **Reading** needs the admin token. Every reading is in the audit log, and the line is written before the log is sent:
  with that logger turned off (`logging.level.io.github.rmansoor.tray.audit`), Tray shows no kept log. Tray can't notice
  when the line is lost later, e.g. on a full disk.

`GET /api/v1/runs/{workerId}/{carteId}/kept` says whether a log is kept; `.../kept/log` and `.../kept/details` return it.

## Run details (CWDI-247)

`GET /api/v1/runs/{workerId}/{carteId}/details` returns one row per step of a transformation, or per entry of a job, as
they are now, with the layout to draw them. `path=0:Load` opens what the entry *Load* (copy 0) of a job ran; repeat it
to go deeper. Tray asks the worker each time with a signed call to `/kettle/trayDetails/`.

The rules are those of the log: only the admin token, https only unless `tray.runs.log-allow-http` and the worker's
`log_allow_http` allow http, `no-store`, nothing kept, and `tray.runs.log-timeout` per request. The answer never holds
settings, SQL, connections or variables. A page asks every few seconds, so the audit log has one line for each caller
and run, and another if they are still reading after ten minutes.

The worker needs the Tray plugin and a Carte engine from CWDI-247 or later. It keeps the last figures of a job's ended
sub-runs until Carte drops the job, within a limit for all jobs together.

## Stopping, pausing and resuming a run (CWDI-247)

`POST /api/v1/runs/{workerId}/{carteId}/stop`, `/pause` and `/resume` work for any run, whoever started it; only a
transformation can be paused. They need the admin token, and the audit log records every attempt with its outcome. The
call to `/kettle/trayControl/` is signed, like those that start and stop Tray's own jobs.

The answer is what the worker says. A run that ended a moment before is `finished`, not stopped. Stopping takes a while,
because steps and entries finish what they are in the middle of; until then the state is `stopping`. When Tray started
the run, its job is cancelled too. 409 `worker_unreachable` means that nothing has changed; `run_control_unknown` means
that the worker was asked but didn't answer, so the run's state has to tell.

## Live run events (CWDI-209)

While a worker runs a job Tray dispatched, its Tray plugin pushes the run's events to
`POST /api/v1/runs/{jobId}/events`: status, step metrics, log lines (not those at the Rowlevel log level) and errors,
then one `end` event. It never sends rows. Whoever submitted the job follows them at `GET /api/v1/runs/{jobId}/events`,
as SSE or long-poll, and resumes with `Last-Event-ID`. The shape is Studio Pipelines' `RunEvent`
(`seq, runId, at, kind, source, data`).

Tray keeps the newest 2000 events of each run in memory, and a run's events for 10 minutes after it ends; nothing is
persisted. A reader that asks for dropped events is told how many. Sequence numbers keep increasing across a Tray
restart, so a resumed reader never gets an older event, but events from before a restart are gone. Every stream ends
with an `end` event: the worker's, or one Tray adds when the run ends another way (`lost` when its worker restarted or
went offline and no attempts are left, `cancelled`, or a timeout). A job queued again after its worker was lost gets a `requeued`
status, and its next attempt's events follow on the same stream.

Workers on an older plugin (`capabilities` is empty in `GET /api/v1/workers`) need the shared `tray.carte.*` login
instead. Registering a worker takes only the registration token, which every Carte holds, so Tray sends the login
(CWDI-236):

- never to a worker that checks signatures;
- only when `tray.workers.allowed-cidrs` is set, and so only to addresses in those ranges;
- only over https, unless `tray.carte.allow-http=true`.

When a rule stops it, the worker stays registered but gets no jobs. The reason is in the log when it registers, in the
worker's `dispatchProblem`, and in the error of any job it refused.

**Upgrading Tray to CWDI-236:** a worker with an older plugin gets no jobs until the ranges are set, and over http also
until `tray.carte.allow-http=true`. A worker with a newer plugin on a Carte engine from before CWDI-217 stops working,
because that engine asks for a login Tray no longer sends; upgrade the engine. Upgrading the plugin and engine fixes
every case. Keep the worker clocks in sync (NTP): the signature allows 60 s of drift.


<!-- CWDI-608 probe: docs-only change, do not merge -->
