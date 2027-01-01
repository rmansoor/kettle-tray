# Tray administrator guide

For administrators who run Tray and its Carte workers.

**Tray** is the service that keeps the list of workers for Helix and sends each pipeline run (a transformation or a job) to one of them. **Workers** are Carte servers with the Tray plugin installed. They register with Tray by themselves, send a heartbeat every 15 seconds, and run what Tray sends them.

A Helix server comes with Tray and one worker on the same machine (see "Install guide: the Tray and worker that come with the server", `docs/bundled-tray.md` in pentaho-platform). This guide is for everything beyond that: Tray on a machine of its own, more workers, and every setting.

For the console's Tray page (workers, queue, runs, logs, approvals), see "The Tray page" (`docs/tray-page-guide.md` in pentaho-platform).

**Contents**

- [How the parts fit](#how-the-parts-fit)
- [Run Tray](#run-tray)
- [Connect a Helix server](#connect-a-helix-server)
- [Add Carte workers](#add-carte-workers)
- [Registration, secrets and approval](#registration-secrets-and-approval)
- [Workers for runs of the Helix server](#workers-for-runs-of-the-helix-server)
  - [One run at a time](#one-run-at-a-time)
- [Labels and plugins](#labels-and-plugins)
- [How Tray places runs](#how-tray-places-runs)
- [Fair sharing](#fair-sharing)
- [Allowed folders](#allowed-folders)
- [Reading rows](#reading-rows)
- [Run history, logs and kept logs](#run-history-logs-and-kept-logs)
- [Metrics and health](#metrics-and-health)
- [https and http](#https-and-http)
- [Older Carte workers](#older-carte-workers)
- [Settings reference](#settings-reference)
- [Troubleshooting and FAQ](#troubleshooting-and-faq)
- [Screenshots to add](#screenshots-to-add)

## How the parts fit

| Part | Talks to | With |
|---|---|---|
| Carte worker | Tray: registers, heartbeats, reports runs | The **registration token** (one per environment) and the worker's own **secret** |
| Tray | Each worker: starts, stops and reads runs | Calls signed with that worker's secret |
| Helix server | Tray: sends runs, shows the Tray page | A **submit token** for runs, the **admin token** for the Tray page |
| Worker | Helix server: fetches each run's pipeline | Keys an administrator approved |
| Browser | Helix server only | The user's session. The Tray page needs Administer Security |

Users never talk to Tray directly. Everything a user sees about Tray comes through the Helix server.

## Run Tray

Tray is a Java 21 application (`tray-server.jar`). It listens on port **8070** by default.

```sh
java -jar tray-server.jar
```

Run on its own, Tray starts in **production mode** and refuses to start until it is set up safely; see
[Production checklist](#production-checklist). For a try-out on one machine, start it in evaluation mode:

```sh
java -jar tray-server.jar --tray.mode=evaluation --server.address=127.0.0.1
```

Set its settings in any of these ways (later ones win):

- an `application.properties` file next to the jar, or in a `config/` folder beside it;
- environment variables: upper case, dots and dashes become underscores (`tray.admin-token` → `TRAY_ADMIN_TOKEN`);
- command-line options: `--tray.admin-token=...`.

### Tokens: required

Tray won't start without two tokens. Make each with a secure random generator, for example `openssl rand -base64 32`, and keep them in a secrets store, not in a file others can read.

| Setting | What it is for |
|---|---|
| `tray.registration-token` | Every worker in this environment presents it to register. At least 32 characters in production (16 in evaluation) |
| `tray.admin-token` | The Helix server presents it for the Tray page. Full control over Tray. At least 32 characters in production (16 in evaluation), different from the registration token |
| `tray.submit-token` | Optional. Can submit runs, and read and cancel its own, nothing else. Empty: only the admin token can submit |
| `tray.submitters.<name>` | Optional named submit tokens. Give each caller its own, such as `tray.submitters.studio-pipelines` for a Helix server. Tray records the name as the submitter of its runs. Names: 1–32 lower-case letters, digits and dashes, not `admin` or `submitter` |

All tokens must differ from each other. In production mode each must also have at least 10 different characters and
mustn't be a placeholder (such as `changeme`, `password`, `test-`). Tray refuses to start otherwise, names each token
by its setting, and never shows its value.

### Database

Tray keeps workers, the queue, run history, metrics and kept logs in a database.

- **Production: PostgreSQL** (tested with 15, 16 and 17). Production mode refuses to start on anything else.
- **Evaluation: H2**, a local file `./data/tray` (relative to where Tray starts), unless you point it at PostgreSQL.

Start from [`examples/tray-production.properties`](examples/tray-production.properties).

**Make Tray's database** (once, as the PostgreSQL superuser). Tray needs an empty database of its own and a user
that owns it:

```sql
CREATE ROLE tray LOGIN PASSWORD '...';
CREATE DATABASE tray OWNER tray;
```

Since PostgreSQL 15 the `public` schema no longer lets every user create tables, so make `tray` the owner as above,
or grant `CREATE ON SCHEMA public` to it.

**Point Tray at it:**

```properties
spring.datasource.url=jdbc:postgresql://db.internal:5432/tray?sslmode=verify-full
spring.datasource.username=tray
```

Give the password as the environment variable `SPRING_DATASOURCE_PASSWORD`, never in a file others can read. Use
`sslmode=verify-full` when the database is on another machine. Tray keeps up to 10 connections open
(`spring.datasource.hikari.maximum-pool-size`), enough for about 50 workers.

Tray creates and upgrades its tables by itself at start-up. Back the database up: it holds the queue, so the queue
survives a restart of Tray.

When Tray can't use its database it says why and how to fix it, without a long error. It never prints the URL's
password:

- **"Tray can't reach its database"**: the host, port, database name, user or password is wrong;
- **"already holds tables that aren't Tray's"**: give Tray an empty database of its own;
- **"may not create tables"**: make Tray's user the owner of its database.

#### Moving from H2 to PostgreSQL

An evaluation install keeps its data in H2. To move it to PostgreSQL:

1. Stop submitting runs: pause the schedules and tell the designers.
2. Wait until nothing is waiting or running:
   ```sh
   java -jar tray-server.jar store status --url https://tray.internal:8443 --token-file ~/.tray-admin
   ```
   Repeat until it says `safe to switch: yes`. It exits 0 then, and 1 while work is left. It shows the database's
   product and version and the job counts, never its URL, password or a token.
3. Stop Tray.
4. Make the PostgreSQL database (above), and set `spring.datasource.url`, `spring.datasource.username` and
   `SPRING_DATASOURCE_PASSWORD`. For production, also follow the [Production checklist](#production-checklist).
5. Start Tray. It creates its tables in the new database.
6. The workers register again by themselves within a heartbeat or two. Each brings its own secret, which Tray keeps,
   so no worker needs a new one. In production mode they wait in **Pending**: approve them on the Tray page.

What moves and what doesn't:

| Moves | Stays behind in H2 |
|---|---|
| Workers (they register again) and their secrets | Run history, metrics and kept run logs |
| Plugin packages (`data/plugin-packages`) and the kept-log key | Approvals, and wanted plugin sets set on the Tray page |
| Settings and tokens | Ended jobs |

Keep the H2 file (`data/tray.mv.db`) if you may need the old history. A Tray started on it again shows it.

**Restarting Tray:** workers keep running their runs while Tray is down and report them when it is back, including runs that ended meanwhile. After a start, Tray judges no worker on the silence of its own outage: a worker goes STALE only after `tray.stale-after-missed-heartbeats` missed beats counted from the start, and OFFLINE only one lease (`tray.lease-seconds`) after it. A job sent just before the outage is likewise waited for `tray.dispatch.ack-timeout` from the start. A worker that doesn't come back is given up on then, and its runs are lost by the usual rules.

### Approval: on in production

```properties
tray.workers.allowed-cidrs=10.20.0.0/16
```

- Approval is on by default in production mode (off in evaluation). Setting `tray.approval-required=false` in production logs a warning at every start.
- With approval on, a new worker waits in **Pending** until an administrator approves it on the Tray page. Approval survives restarts and re-registration.
- `tray.workers.allowed-cidrs` lists the address ranges your workers use. Tray only accepts and connects to workers in those ranges, and checks again on every connection. Empty (the default): any address except loopback, link-local, wildcard and multicast.

### Production checklist

Tray starts in production mode unless `tray.mode=evaluation`. At start it says which mode, and why. In production it
refuses to start, with one message that lists every problem, unless:

1. **Every token is strong:** at least 32 characters, at least 10 different ones, no placeholder. Make each with `openssl rand -base64 32`.
2. **https:** one of:
   - Tray has its own certificate (`server.ssl.*`);
   - a TLS proxy on the same machine is the way in, and Tray answers on loopback only (`server.address=127.0.0.1`);
   - a TLS proxy on another machine is the way in, and `tray.http.allowed=true` (`TRAY_HTTP_ALLOWED`) is set. Tray then logs a warning at every start, because tokens and job values would travel unencrypted if anything else could reach it.
3. **`tray.dev-mode` is off.**
4. **The database is PostgreSQL** (see [Database](#database)). H2 is for evaluation only.

Recommended as well: `tray.workers.allowed-cidrs` set to your worker subnets. The template
[`examples/tray-production.properties`](examples/tray-production.properties) covers all of it.

**Evaluation mode** (`tray.mode=evaluation`) is for a try-out on one machine and for the Tray bundled with a Helix
server. Tray must answer on loopback only (`server.address=127.0.0.1`), and needs no approval of workers.

**Upgrading from a Tray before CWDI-462:** Tray now starts in production mode. Before you upgrade, give it https and
strong tokens, or set `tray.mode=evaluation` with `server.address=127.0.0.1` if it only serves this machine. Approval
is now on by default: workers already approved stay approved; new ones wait for you.

## Connect a Helix server

On Tray, give the server a named submit token and the server's address:

```properties
tray.submitters.studio-pipelines=<a new random token>
tray.server-runs.servers.studio-pipelines=https://helix.internal:8443/pentaho
```

The address must be https, or an address of Tray's own machine. Workers fetch runs only from this address, never from an address in a run.

On the Helix server:

1. **The Tray page:** in `pentaho-solutions/system/helix-tray/tray.properties` set `tray.enabled=true`, `tray.url=https://tray.internal:8443` and `tray.adminToken` (Tray's `tray.admin-token`, stored encrypted). No restart is needed.
2. **Runs:** in `pentaho-solutions/system/studio-pipelines/settings.xml` set `tray-url`, `tray-submit-token` (the named token above) and `server-runs-enabled` to `true`. Restart the server.
3. If the server also had the bundled Tray, set `mode=external` in its `tray/bundled.properties`.

Keep `tray.runs.log-timeout` (4 s) below the server's `tray.timeoutMs` (5000 ms), so the server shows Tray's reason instead of giving up first.

## Add Carte workers

### 1. Install the plugin

1. Use a Carte from the same Helix release as your server, so steps and plugins match. The plugin needs the Carte engine it was built with; a newer plugin on an older engine can't show logs or steps.
2. Unzip `pentaho-tray-plugin-<version>.zip` into the Carte's `plugins` folder (`data-integration/plugins/pentaho-tray-plugin`).
3. Install the other plugins your pipelines need, and the database drivers (in `lib`).

### 2. Configure it

Each setting can be an environment variable or an element of a `<tray>` block in Carte's `carte-config.xml`. The environment variable wins. Registration is off until a Tray URL is set.

```xml
<slave_config>
  <slaveserver>
    <name>worker-01</name>
    <hostname>0.0.0.0</hostname>
    <port>8081</port>
  </slaveserver>
  <tray>
    <url>https://tray.internal:8443</url>
    <token>Encrypted ...</token>
    <advertised_url>https://worker-01.internal:8081</advertised_url>
    <slots>4</slots>
    <labels>region=eu-west,tier=heavy</labels>
  </tray>
</slave_config>
```

`Encrypted ...` above is a placeholder. Encrypt the real token with the `encr` tool that comes with Carte (`encr.sh -kettle <token>`) and paste the result, or set `TRAY_TOKEN` in the environment.

| Element | Environment variable | Default | What it does |
|---|---|---|---|
| `enabled` | `TRAY_ENABLED` | on when `url` is set | `Y` or `N` |
| `url` | `TRAY_URL` | none | Tray's address. Required |
| `token` | `TRAY_TOKEN` | none | The registration token. Plain or `Encrypted ...`. Required |
| `advertised_url` | `TRAY_ADVERTISED_URL` | built from the Carte's host name and port (`https` when Carte uses SSL). A wildcard host (`0.0.0.0`) is replaced by the machine's name | The address Tray uses to reach this worker. Set it when Tray reaches the worker under another name, for instance behind NAT or in a container |
| `worker_id` | `TRAY_WORKER_ID` | made once and kept in `$KETTLE_HOME/.kettle/tray-worker-id` | The worker's id: 1–128 letters, digits, `.`, `_` or `-`. In Kubernetes, set it to the pod name |
| `worker_secret` | `TRAY_WORKER_SECRET` | issued by Tray at the first registration, kept in `$KETTLE_HOME/.kettle/tray-worker-secret` | The worker's own secret, 16–256 characters. Set it only if you manage secrets yourself |
| `slots` | `TRAY_SLOTS` | the number of processor cores | How many runs at once. `1` for pools that run pipelines of different people or with sensitive data: see [One run at a time](#one-run-at-a-time) |
| `labels` | `TRAY_LABELS` | none | `key=value` pairs, separated by commas |
| `heartbeat_seconds` | `TRAY_HEARTBEAT_SECONDS` | `15` | The first heartbeat interval. Tray may change it |
| `fail_on_error` | `TRAY_FAIL_ON_ERROR` | `N` | `Y`: Carte exits when the first registration fails. `N`: Carte keeps running and keeps trying |
| `log_allow_http` | `TRAY_LOG_ALLOW_HTTP` | `N` | `Y` lets this worker send run logs and steps over plain http. Tray must allow it too |
| `shutdown_wait_seconds` | `TRAY_SHUTDOWN_WAIT_SECONDS` | `0` (stop at once) | When Carte is told to stop (SIGTERM), it takes no new runs and lets running ones finish for up to this long |
| `server_runs_only` | `TRAY_SERVER_RUNS_ONLY` | `N` | `Y`: this worker takes only runs of a Helix server, and refuses runs of files or repositories. See [below](#workers-for-runs-of-the-helix-server) |
| `pentaho_servers` | `TRAY_PENTAHO_SERVERS` | none | The Helix servers this worker fetches runs from, comma-separated, each https or on this machine. Required with `server_runs_only` |

Values `Y`, `YES`, `TRUE`, `N`, `NO` and `FALSE` are all accepted. If a setting is wrong, Carte logs "Invalid Tray configuration: …" listing every problem, and runs without registering.

### 3. Start Carte

Start Carte as usual. Its log says:

- "Registering with Tray at {url} as {id} ({address})"
- "Tray issued this worker its secret; saved in …" (first time only)
- "Registered with Tray: state ONLINE, heartbeat every 15 s" (or `PENDING` with approval on)

The worker shows on the Tray page within seconds.

**Out of memory:** start Carte with `-XX:+ExitOnOutOfMemoryError`, for example in `PENTAHO_DI_JAVA_OPTIONS` next to its `-Xmx`, and have something start it again when it ends (systemd `Restart=always`, a container's restart policy, Kubernetes). Without it, a worker that runs out of memory can stay up with its heartbeats stopped. Tray then takes it offline and loses every run on it, its neighbours' too, and the worker never comes back. With it, the worker ends and starts again, registers as a new process, and Tray queues its runs again if they allow more attempts. A run that needs more memory than one worker has fails again each time: give the worker more memory or fewer slots. The bundled worker of a Helix server already starts this way.

**Why a run was lost:** Carte's start scripts (`carte.sh`, `Carte.bat`) also add `-XX:OnOutOfMemoryError`, which leaves an empty marker file, `tray-worker.oom`, in `$KETTLE_HOME/.kettle` (or where `TRAY_OOM_MARKER` says) just before the JVM exits. When the worker registers again it tells Tray, and Tray marks the runs it lost with `worker_out_of_memory` ("The worker ran out of memory and stopped; the run did not finish") instead of `worker_gone`. The marker is removed once Tray has taken it. A worker started another way needs the same flag pointing at that file, or its lost runs keep saying `worker_gone`. Lost runs are not tried again unless their job allows more attempts (`maxAttempts`).

**Memory guard:** one run can't take its neighbours down by filling the worker's memory. All runs on a worker share one Java heap, and Java can't tell how much of it each run holds, so the worker looks at two figures every second (`TRAY_MEMORY_GUARD_PERIOD_MS`, 1000 by default; workers from before CWDI-450 looked every 2 seconds):

- **A run's own limit:** a job may have a memory limit (`memoryLimitMb`, or `tray.runs.memory-limit-mb` on Tray for jobs without one; no limit by default). A run whose estimated memory goes over its limit is stopped.
- **The worker's heap:** when the heap is `TRAY_MEMORY_GUARD_PERCENT` full after garbage collection (85 by default; set it in the worker's environment, 0 turns the guard off), the run most over its limit is stopped. If no run is over a limit, the run holding the most is stopped, to protect the others. Its message says that it wasn't over a limit of its own.

The estimate counts the rows waiting between steps and the rows kept by Sort rows (before it writes to disk), Memory group by, Stream lookup, Database lookup's cache and Join rows (cartesian product). Other memory a step keeps isn't in the estimate, but the heap figure still sees it. Every run over its own limit is stopped as soon as the guard sees it. Stops made to protect the worker come at most one every 10 seconds, so the guard can see what the last one freed. They also wait while runs the guard has stopped are still ending, because their memory isn't free yet (unless the heap stays over 95% for 3 checks in a row). They are never of a run holding under 5% of the memory budget, because stopping it would free nothing (CWDI-452). Runs the guard has stopped count against the budget until they end (a worker with the guard from before CWDI-449 also waited 10 seconds between runs over their limits). A stopped run fails with `memory_guard` (or `memory_share`, below), and its error gives the figures, for example "The run was stopped: it held about 1.3 GB, over its memory limit of 1.0 GB." The job isn't queued again. Each stop is a line in the worker's log, starting with "WARN memory guard:", with the job id, the estimate, the limit and the heap: use these lines to tune the limits and the percentage. Exiting on out of memory (above) stays as the last resort.

**Limit, share and memory budget (CWDI-450).** A worker's **memory budget** is `TRAY_MEMORY_GUARD_PERCENT` of its heap (`-Xmx`), and a run's **share** is that budget divided by the worker's slots. For example, 85% of 768 MB is 652 MB, which is 108 MB each for 6 slots.

- **Limit:** a run's limit is its `memoryLimitMb`, else `tray.runs.memory-limit-mb` on Tray, else `TRAY_MEMORY_DEFAULT_LIMIT_MB` on the worker (unset by default). A run over its limit is always stopped (`memory_guard`).
- **Share:** a run with no limit at all may grow as long as the worker has room. When the heap reaches `TRAY_MEMORY_GUARD_PERCENT`, every such run holding more than its share is stopped in the same check, most over first (`memory_share`). The last run still going is never stopped for its share.
- **Admission:** a worker takes a new run only if its limit (or its share, with no limit) fits in what the runs going leave of the budget. A run going counts at its limit or share, or at what it holds if that is more. A worker with nothing going takes any run. A refused run is answered like a worker whose memory is high (below), and its message gives the figures. It asks Tray to try again in about two guard checks (2 seconds by default, varied by up to 20% so several Tray dispatchers don't come back at once), because budget frees as soon as a run ends (CWDI-456).
- **Starting runs without a limit:** such a run's size isn't known until it grows. While another run without a limit was taken less than `TRAY_MEMORY_RAMP_MS` ago (3000 by default; 0 turns this off), the worker takes them at most one per guard check, so each shows its size before the next. A run it refuses for this is answered like a worker whose memory is high, asking Tray to try again in about a second (CWDI-453). Runs with a limit aren't held back. A worker running big pipelines without limits therefore runs fewer of them at once, but finishes them instead of stopping them.
- **Choosing limits:** keep the limits of a full worker below about 85% of its heap, or give it fewer slots. Six runs limited to 150 MB need 900 MB, more than a 768 MB heap, so a worker like that takes only four of them at a time.

While its heap is at `TRAY_MEMORY_GUARD_PERCENT` after garbage collection and it has runs going, the worker also takes no new runs (CWDI-445). Tray then gives the job to another worker, or keeps it queued with `memory_high`, and asks that worker again after 15 seconds. This isn't counted as a try or as a failure of the worker. A worker with no runs going always takes new runs: its heap figure may be from before its last runs ended.

The guard runs on the worker, so it needs a worker whose Tray plugin has it: built from helix/11.1 or 10.1-spark with CWDI-444 or later. Such a worker's log says at start "The memory guard stops a run over its own memory limit…" (or that it is off). An older worker ignores `memoryLimitMb` and stops nothing, so set limits only once your workers are updated.

**Logging limits (CWDI-642).** Kettle keeps a worker's log lines, each job's copy of its log and its ended runs in memory. Its own defaults keep a job's copy without limit and ended runs for a day, so a long job loop can run a worker out of memory, and the memory guard can't see that memory. A worker with the Tray plugin from CWDI-642 on starts with these limits, each only where you haven't set it yourself in the worker's `kettle.properties` or as a `-D` option:

| Setting | Worker | Kettle's own |
|---|---|---|
| `KETTLE_MAX_LOG_BUFFER_SIZE_MB`: a job's copy of its log (keeps the end) | 4 | unlimited |
| `KETTLE_MAX_LOG_SIZE_IN_LINES`: log lines kept, for all runs together | 50000 | 5000 |
| `KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES`: how long a log line is kept | 240 | 1440 |
| `KETTLE_MAX_JOB_TRACKER_SIZE` / `KETTLE_MAX_JOB_ENTRIES_LOGGED`: a job's history | 500 / 500 | 5000 / 1000 |
| `KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES`: how long an ended run stays on the worker | 60 | 1440 |

The worker's log lists the values in force at start ("Logging limits of this worker…"). `TRAY_LOGGING_DEFAULTS=false` leaves Kettle's own. Run pipelines at the Basic log level; keep Detailed, Debug and Rowlevel for one run you are looking into. For loops, use the Start entry's repeat or a Job or Transformation Executor step rather than a hop back to an earlier entry: a hop back keeps every pass in memory until the loop ends. Don't use "Log to file" on entries inside a loop; Tray keeps run logs.

### Several workers on one machine

Give each its own port and its own `KETTLE_HOME`. The worker id and secret are kept in files there, so two workers sharing one `KETTLE_HOME` would get in each other's way.

### Restarting a stuck worker

On the Tray page, **Restart worker** restarts a worker in place, without logging in to its machine (API: `POST /api/v1/workers/{id}/restart`, administrators). Tray sends the worker a signed call; the worker takes no new runs, stops its runs, and registers again as a new process with the same id and secret, so its approval holds. Its runs end as Lost (`worker_restarted`) and are queued again when their job allows more attempts. A second restart while one is under way is refused (`already_restarting`). The Java process itself keeps running: to give a worker more memory, restart its process instead.

### Stopping a worker

For planned maintenance, **Drain** the worker on the Tray page, wait until it runs nothing, then stop it. With `shutdown_wait_seconds` set, a plain SIGTERM does the same by itself: the worker drains itself, waits for its runs, reports them to Tray, deregisters and stops. Without it, runs that were going end as Lost. If Java is started with `-Xrs`, Carte can't catch SIGTERM and logs that it stops at once.

## Registration, secrets and approval

- **Registration token:** one per environment. Every worker has it, so it only lets a worker ask to join.
- **Worker secret:** at the first registration, Tray issues each worker its own secret. The worker keeps it in `$KETTLE_HOME/.kettle/tray-worker-secret` (readable only by its account). Heartbeats, deregistering and every call Tray makes to the worker are checked with it, so one worker can't act as another. Tray's database keeps only a value to check it with.
- **Lost secret:** a worker whose secret file was lost (a rebuilt machine, a new volume) is refused: "Worker {id} is registered with a different secret …". Reset it, then restart the worker:

  ```sh
  curl -X POST https://tray.internal:8443/api/v1/workers/<worker-id>/reset-secret \
    -H "Authorization: Bearer $TRAY_ADMIN_TOKEN"
  ```

  Resetting also ends the worker's approval for runs of a Helix server.
- **Approval:** with `tray.approval-required=true`, new workers wait in **Pending**. Approve or reject them on the Tray page. A rejected worker that keeps running registers again and waits again.
- **Clocks:** signed calls allow 60 seconds of difference. Keep the clocks of Tray and every worker in sync (NTP).

## Workers for runs of the Helix server

Schedules, "Run" on a file and Studio Pipelines send **runs of the Helix server**. The worker fetches the pipeline from the server, not from its own disk. Such runs only go to a worker when all of this holds:

1. **It takes server runs only:** `server_runs_only=Y` and `pentaho_servers` names the server.
2. **Its connections are secure:** its `advertised_url` and Tray's `url` are https (or on the same machine).
3. **It has keys:** with `server_runs_only=Y` the worker makes a pair of keys once, kept in `$KETTLE_HOME/.kettle/tray-run-keys-<worker-id>`, and logs: "Fingerprint of its keys, to compare in Tray before approving it: …".
4. **An administrator approved it:** on the Tray page, under **Runs of the Pentaho Server**, compare the fingerprint, paste it and press **Approve server runs**.

The approval ends when the worker comes back with other keys, another address or other labels, stops taking server runs only, or its secret is reset. Approve it again then.

Tray behind a proxy that ends https: list the proxy in `tray.server-runs.trusted-proxies` and let it set `X-Forwarded-Proto`. Leave `server.forward-headers-strategy` off.

### One run at a time

The runs a worker takes at the same time share its Java process and its operating-system account, and with them what
the worker holds: its worker secret, its keys for runs of the Helix server, its environment and its
`kettle.properties`. For a pool that runs pipelines of different people or teams, or pipelines with sensitive data, give
each worker **one slot**:

```xml
<tray>
  ...
  <slots>1</slots>
</tray>
```

or `TRAY_SLOTS=1` in the environment. Tray then sends each worker one run (or one preview, or one data service scan) at
a time; add workers instead of slots for more runs at once. Keep such pools apart from other workers with
[labels](#labels-and-plugins).

At start, a worker with more than one slot logs a line starting with "WARN This worker takes up to … runs at a time".
Workers that take server runs only also log a warning when `TRAY_WORKER_SECRET` is set in the environment (leave it
unset and let Tray issue the secret) and when their `kettle.properties` holds settings named like passwords (runs of the
Helix server get their connections from the server, so these workers don't need them).

On the Helix server, steps that run code or commands (User Defined Java Class, Modified Java Script Value, Shell and
the like) go to workers only for administrators, people with the permission **Run code steps on workers**, and
schedules an administrator approved. See the Studio Pipelines user guide.

While a server run is going, the worker hides that run's passwords as `***` in its logs. Some output can't be checked, such as a database driver's own trace files. Keep driver trace and debug logging off on these workers.

If a worker can't reach the server, Tray tries again after 30 seconds, then longer, and fails the run after `tray.server-runs.give-up-after` (15 minutes).

## Labels and plugins

**Labels** describe a worker: `region=eu-west`, `tier=heavy`, `zone=dmz`. A run can require labels (only workers with all of them may take it) or prefer them (those with more of them win). Runs of a Helix server go only to workers with the same engine line (such as 11.1) as the server.

Changing a worker's labels ends its approval for server runs.

**Plugins:** each worker reports the plugins it has at registration: those installed by the Plugin Manager and those in its plugin folders, with their step and job entry ids. Built-in steps aren't listed. A run that needs a plugin only goes to a worker that has it; until one has it, the run waits with `missing_plugins`, and the Tray page names the plugin. Plugins are read only when Carte starts: restart the worker after installing one.

A worker whose plugin is too old to report plugins shows "Not reported", and Tray doesn't check it.

### Keep worker plugins in step

Tray can install, update and remove plugins on workers for you. You upload plugin packages (`.hpk`) to Tray and say, per label, which exact versions the workers must have: a **wanted set**. `*` is for every worker, `key=value` for the workers with that label. A worker's wanted plugins are all the sets its labels select. Two sets that want different versions of one plugin are a **conflict**: shown, and nothing changes on that worker.

Use the command line of the Tray jar, with the admin token in a file only you can read (`--token-file`) or in `TRAY_ADMIN_TOKEN`:

```
java -jar tray-server.jar plugins upload cdc-plugin-1.3.0.hpk --url https://tray.example.com --token-file ~/.tray-admin
java -jar tray-server.jar plugins set-wanted region=eu-west wanted.json --url https://tray.example.com --token-file ~/.tray-admin
java -jar tray-server.jar plugins status --url https://tray.example.com --token-file ~/.tray-admin
```

`wanted.json` is `{"plugins": {"cdc-plugin": "1.3.0"}, "removeOthers": false}`. With `removeOthers: true`, the worker also removes the plugins it has that no set wants.

A worker that differs gets the packages in its heartbeat replies, checks each one against **its own** trusted keys, and stages the changes. It then takes no new runs, waits for its running work with no time limit, says it is restarting, and exits with code **75**. Its service starts it again and the staged changes apply before Carte loads its plugins. When it registers with the wanted plugins it is in step. If it comes back with the old plugins (the staged changes were lost), it is marked **failed** and isn't asked again until the wanted set changes. A refused package (bad signature, for example) also ends in **failed**, with the reason, and leaves the worker as it was.

States in `plugins status`: `in_step`, `differs`, `queued` (waiting its turn), `staging`, `waiting_for_runs`, `restarting`, `failed`, `conflict`, `not_supported`. A worker in `staging`, `waiting_for_runs` or `restarting` gets no new jobs. At most `tray.plugins.max-updating-per-label` workers sharing a wanted set update at once, so the label keeps capacity.

What a worker needs:

- A Tray plugin with CWDI-366 and the Plugin Manager command line (`lib/helix-plugins-cli*.jar`). Other workers show `not_supported`.
- To run as a service that starts it again after it exits: `helix-worker` from the worker package (systemd `Restart=always` on Linux, WinSW `onfailure restart` on Windows). A Carte started by hand stays stopped after the exit.
- **Windows: restart-to-apply is unverified.** Reading the scripts, exit code 75 reaches WinSW (`Spoon.bat` and the `popd` in `Carte.bat` keep it, and `worker.bat` passes it on), but it hasn't been checked on a Windows host yet. Until it has, check a Windows worker after its first update.

Tray serves a package to a worker only while the package is in that worker's wanted set and its update needs it, and writes each download to the audit log.

## How Tray places runs

Every 2 seconds (`tray.dispatch.interval`), and at once when a slot comes free, Tray sends queued runs to workers.

1. **Order:** higher priority (0–9, default 5) first. Within one priority, owners take turns (see [Fair sharing](#fair-sharing)), then first come, first served. Previews from the designer go first.
2. **Eligible workers:** **Online**, all required labels, the plugins the run needs, a free slot, and allowed by the settings (https for runs with parameter values, approval for server runs).
3. **Best worker:** a score from free slots (weight 1), load per core (0.5) and free heap (0.25). Preferred labels win before the score. A worker with room for the run's expected memory (learned from earlier runs) is preferred. On a tie, the one that waited longest since its last run.

A run never fails because no worker is free: it waits, and the Tray page says why:

| Waiting code | What it means | What to do |
|---|---|---|
| `no_worker` | No worker is online | Start or approve a worker |
| `all_busy` | Every worker that can run it is busy, or resting | Wait, or add slots or workers |
| `no_matching_worker` | Workers are online, but none has the labels or engine line it needs | Add a worker with those labels |
| `missing_plugins` | No worker has the plugins it needs | Install them on a worker and restart it |
| `held_fair_share` | Its owner or project already has as many runs going as allowed | Wait, or raise the limit |
| `workers_refused` | The workers that could run it refused; they are asked again after 2 minutes | See each worker's log |
| `setting_missing` | Tray may not use those workers until a setting changes or a worker is approved for server runs | See **Placement** on the Tray page |
| `server_unreachable` | Workers can't reach the Helix server | Check the network and the server's certificate |
| `no_long_run_worker` | A long run, and no worker for long runs (`pool=long`) is online | Start the worker for long runs |

**Resting:** a worker that fails 3 runs in a row through its own fault (restart, gone, unreachable) rests for 5 minutes, then twice as long each time, up to 1 hour. While it rests, it gets runs only when no other worker can take them. A run that finishes there ends the rest. Errors in the pipeline itself don't count.

**Lost runs:** a worker that is offline or deregisters loses its runs, and so does one that restarts. A run Tray sent but the worker didn't report within 2 minutes (`tray.dispatch.ack-timeout`) is lost too. A lost run is queued again only if it allows more attempts (1 by default, since ETL isn't always safe to repeat). The runs of a worker that stays offline end as Lost after 24 hours (`tray.runs.lost-after`).

**A worker that comes back:** a worker that was cut off (not restarted) may still have the run Tray gave up on. When it registers again, a job lost on it waits for its first heartbeat:
- If the job hasn't been sent anywhere else, Tray follows the worker's run again. The lost attempt stays in the history, not counted.
- If the job was already sent again and the old run is still going, Tray asks the worker to stop it.
- If the old run had already ended, its attempt says the pipeline may have run twice.

**Long runs (CWDI-652):** a long or looping job shares its worker's memory with every other run there; when it runs out of memory, its neighbours go with it. Give long runs workers of their own: start one or more workers with the label `pool=long` (the launcher's second bundled worker has it). While any such worker is registered:
- a **long run** goes only to them, and waits (`no_long_run_worker`) while none of them is online;
- every **other run** stays off them, even when they are idle;
- a run is long when its submitter says so (`longRun: true` in the job API), or when its pipeline's last runs (up to 20, finished ones) took longer than `tray.long-runs.hours` (4) at the median. A run that names a `pool` label of its own keeps it.

Without a worker labelled `pool=long` nothing changes. A worker for long runs on the same machine runs under the same account as the first worker; keep it on its own machine or account when runs of different people must not see each other's files.

**Preview slots:** on workers for server runs, `tray.dispatch.preview-slots` (1) slots are kept free for previews from the designer, so a preview doesn't wait behind long loads. A preview may run at most `tray.dispatch.preview-max-seconds` (120 seconds).

## Fair sharing

Fair sharing stops one person or project from filling all workers.

| Setting | Default | What it does |
|---|---|---|
| `tray.fairness.fair-order` | `true` | Within one priority, the next run is the one whose owner has the fewest runs going or ahead. `false`: first come, first served |
| `tray.fairness.max-running-per-owner` | `0` (no limit) | The most runs one owner may have sent or running at once |
| `tray.fairness.max-running-per-project` | `0` (no limit) | The same for one project. Runs without a project have no project limit |
| `tray.fairness.projects.<name>` | none | A limit for one project, instead of the general one. `0`: no limit |
| `tray.fairness.submit-on-behalf` | `admin` | Who may name a run's owner and project: `admin`, `submitter`, or a named submit token, comma-separated. From anyone else these are ignored, and the run counts as the caller's |

A run's owner is the person the submitter names in the run, or else the submitter itself. A run held back waits with `held_fair_share`, and its owner sees "other runs for the same person or project go first". Previews aren't held back.

Runs from a Helix server are sent under the server's own submitter name and name no owner, so Tray counts all of one server's runs as one owner. A per-owner limit therefore limits that whole server.

## Allowed folders

Allowed folders limit which files and repository folders each caller may run, for runs and for [reading rows](#reading-rows).

With no `tray.sources.allowed.*` set, the built-in default applies: every caller may run repository objects, and no local files (as if `tray.sources.allowed.default=repository:/` were set). Runs of a Helix server are not affected (see below). To run local files, allow their folders, for example `tray.sources.allowed.default=file:/etl`; `tray.sources.allowed.default=any` allows everything, as Tray did before.

Once you set any `tray.sources.allowed.*`, the built-in default is gone and every caller is limited by your settings alone.

```properties
tray.sources.allowed.admin=any
tray.sources.allowed.etl-scheduler=file:/etl/finance,repository:prod:/public/finance
tray.sources.allowed.default=file:/etl/shared,repository:/public/shared
```

- The caller is `admin` (the admin token), `submitter` (the default submit token), or the name of a named submit token.
- `tray.sources.allowed.default` is for callers without their own entry. A caller with neither may run nothing.
- Entries, separated by commas:
  - `file:/etl/finance`: files in that folder and below;
  - `repository:/public/finance`: that repository folder and below, in any repository;
  - `repository:prod:/public/finance`: the same, only in the repository named `prod`;
  - `any`: everything.
- With the rules on, a file must be an absolute local path (no URLs, VFS or `zip:` paths), and no path may hold `.` or `..`. Letter case counts, also for Windows paths.
- Tray compares paths as written; it can't see links on the worker's disk. Keep allowed folders free of links to places outside them.
- A wrong entry stops Tray at start-up, with the entry named.

A refused run gets HTTP 403 `source_not_allowed`: "Not allowed: this file isn't in a folder {caller} may run (tray.sources.allowed.{caller})." The refusal is in the audit log.

Runs of a Helix server are never limited by allowed folders: they come from the server's repository, which checks its own permissions.

## Reading rows

Reports and dashboards can read rows from a transformation that runs on a worker (`POST /api/v1/rows`). Tray picks a worker as it does for a run, asks it, and passes the rows on. Nothing is queued or kept. Whoever may submit a run may read rows, with the same checks, including allowed folders.

| Setting | Default | Limit | What it does |
|---|---|---|---|
| `tray.rows.max-rows` | `100000` | 1 to 10,000,000 | The most rows one read sends |
| `tray.rows.max-bytes` | `67108864` (64 MB) | up to 2 GB | The most bytes one read sends |
| `tray.rows.max-seconds` | `300` | 1 to 3600 | The most time one read may take |
| `tray.rows.max-concurrent` | `4` | at least 1 | Reads at once. More get 503 `too_many_reads` |

A caller can ask for less than these, not more. Rows only come from https workers unless Tray allows http (`tray.runs.log-allow-http`).

A read takes a worker slot while its rows flow, counted with runs, so Tray doesn't place more on a worker than its slots between heartbeats. When no worker has a free slot, the read gets 503 `no_worker` at once; it doesn't wait. The worker keeps its own rules for reads too: a worker set to `server_runs_only` reads only runs of the Pentaho Server, reads at once never pass its slots, and it takes no read while its memory is high. When the worker answers busy or memory high, Tray answers 503 `no_worker` with `Retry-After`.

### Data service scans

Helix Data Services runs SQL over published pipelines (CWDI-487). It reads each pipeline's rows as a *scan*: a read of rows with a `scan` object and `format: arrow`. The rows come back as an Arrow stream, followed by one end line. Scans use the settings above, except for their limits, and these rules:

- **Slots.** A scan takes a worker slot, counted with runs. It waits up to `tray.rows.scan-wait-seconds` (default `10`, 0 to 300) for a free slot, then gets 503 `no_worker`.
- **Priority.** Scans are interactive: while one waits for a slot, Tray starts no batch run.
- **Fair sharing.** A scan counts as a running job for its owner and project (`tray.fairness.*`). The data services server names the querying user as the owner and the service's project as the project. Tray uses those names only if the server's token is in `tray.fairness.submit-on-behalf`; otherwise the scan counts as the token's own.
- **Limits.** A scan reads all of a service's rows for one query, so scans have their own limits. They match Helix Data Services' defaults (`scan.maxRows`, `scan.maxBytes`, `scan.maxSeconds`). The `tray.rows.max-*` limits stay for plain reads of rows. A scan that asks for more than these is refused with 400, and the message names the setting. Reaching a limit fails the scan: a scan never returns part of the rows as if they were all of them.

| Setting | Default | Limit | What it does |
|---|---|---|---|
| `tray.scans.max-rows` | `1000000` | 1 to 10,000,000 | The most rows one scan sends |
| `tray.scans.max-bytes` | `1073741824` (1 GB) | up to 2 GB | The most bytes one scan sends |
| `tray.scans.max-seconds` | `600` | 1 to 3600 | The most time one scan may take |

- **Records.** No run is recorded. The audit log says who scanned which service, on which worker, and how many rows came back, never the values.

The worker's Tray plugin must support scans (CWDI-492).

## Run history, logs and kept logs

- **Run history:** Tray keeps every run and ended job for 14 days (`tray.runs.retention-days`). Worker state history is kept 90 days (`tray.event-retention`).
- **Logs:** Tray asks the worker for a run's log each time someone reads it on the Tray page. Only the admin token can read logs, and each reading is written to the audit log. Logs only come from https workers unless both Tray and the worker allow http. At most 256 KB and `tray.runs.log-timeout` (4 s) per request.
- **Kept logs:** a worker keeps a finished run only for a while. To read logs later, give Tray a key. Tray then keeps the log, the final figures and the diagram of every ended run, compressed and encrypted.

  ```sh
  openssl rand -base64 32 > /etc/tray/run-log-key && chmod 600 /etc/tray/run-log-key
  export TRAY_RUNS_LOGS_KEYFILE=/etc/tray/run-log-key   # then restart Tray
  ```

  - **Back the key up, apart from the database.** Without it, nobody can read the kept logs.
  - **To change the key,** put the new one in the first line of the key file and the old one in the next line (or in `tray.runs.logs.old-keys`), for as long as logs are kept.
  - Workers stream each run's log lines to Tray while it runs, and Tray keeps the log from them (CWDI-651): at most 5 MB per running run and 256 MB in all, in memory. Tray fetches from the worker only what the stream missed, or the whole log when a run is over those caps or Tray restarted while it ran. A line over 16 KiB is kept cut, with `[line truncated]`; the worker's file keeps it whole. Upgrade Tray before the workers.
  - Tray fetches a log when the run ends. If that fails, it tries again for 24 hours.
  - Kept logs are deleted after 14 days (`tray.runs.logs.retention-days`), and the oldest go first when they take more than 2 GB (`tray.runs.logs.total-size`). A log over 5 MB of text (`tray.runs.logs.max-size`) keeps its first fifth and its end.
  - Kept logs are only shown when the reading can be written to the audit log. Keep the logger `io.github.rmansoor.tray.audit` on.

## Metrics and health

- Each heartbeat adds the worker's load, heap, slots in use and threads to 1-minute figures (kept 7 days) and 1-hour figures (kept 90 days). The Tray page shows them under **Over time**.
- Health: `/actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness`. They need no token; use them for load balancers and container probes.
- Audit: approvals, refusals, log readings, stops and cancels are written to the logger `io.github.rmansoor.tray.audit`. Send it to a file of its own if you need to keep it.

## https and http

Tray itself serves plain http unless you give it a certificate. In production mode it refuses to start over plain
http unless it answers on loopback only or `tray.http.allowed=true` is set (see [Production checklist](#production-checklist)). Either:

- put a proxy that ends https in front of Tray (and list it in `tray.server-runs.trusted-proxies`), or
- give Tray its own certificate with the standard Spring Boot settings `server.ssl.*`.

Give workers https addresses too: Carte's SSL settings, or a TLS proxy on the worker's own machine. With a proxy
(for example Caddy on port 443 in front of Carte on `127.0.0.1:8081`), set the worker's `advertised_url` to the
proxy's `https://` address and have the proxy set `X-Forwarded-Proto: https`; Caddy and nginx's usual proxy settings
do. The worker then treats the proxy's calls as https (CWDI-530): only calls from a loopback address, with an https
`advertised_url`, and with `https` as the last `X-Forwarded-Proto` value count. A proxy on another machine isn't
believed: use Carte's SSL settings there.

Over plain http, Tray holds back what could be read on the way:

| Over http | Allowed when | Setting |
|---|---|---|
| Run logs and steps | Both sides allow it | `tray.runs.log-allow-http=true` on Tray and `log_allow_http=Y` on the worker |
| Rows | Tray allows it | `tray.runs.log-allow-http=true` |
| Runs with parameter or variable values | Tray allows it | `tray.dispatch.values-allow-http=true` |
| Runs of a Helix server | Never, except on the same machine | |
| The shared Carte account for older workers | Tray allows it | `tray.carte.allow-http=true` |

Each of these settings writes a warning when Tray starts. Use them only on a network you trust.

## Older Carte workers

- **Workers with an older Tray plugin** can't check Tray's signatures. Tray then needs a shared Carte account (`tray.carte.username`, `tray.carte.password`) to start runs on them. Tray sends it only when `tray.workers.allowed-cidrs` is set, only over https (unless `tray.carte.allow-http=true`), and never to a worker that checks signatures. Such workers show **Shared login** on the Tray page. Upgrade them, then clear the shared account.
- **Carte 9.x and 10.0** can register through the old `<masters>` setting when `tray.legacy.username` and `tray.legacy.password` are set. They show as **Legacy**, with no live figures, and never get runs. With `tray.legacy.poll-interval` (for example `30s`), Tray asks them for their status to fill in their figures. Polling needs `tray.carte.username` and stays off until `tray.workers.allowed-cidrs` is set. With approval on, a legacy worker isn't polled before it is approved.

## Settings reference

Every setting can be an environment variable: upper case, with `.` and `-` replaced by `_`.

### Tokens and access

| Setting | Default | What it does |
|---|---|---|
| `tray.registration-token` | none (required) | Token workers register with. 16+ characters |
| `tray.admin-token` | none (required) | Token for the Tray page and administration. 16+ characters |
| `tray.submit-token` | empty | Token that can submit and manage its own runs |
| `tray.submitters.<name>` | none | Named submit tokens |
| `tray.mode` | `production` | `production` or `evaluation`. See [Production checklist](#production-checklist) |
| `tray.http.allowed` | `false` | Production only: plain http on more than loopback, behind a TLS proxy on another machine. Warns at every start |
| `tray.approval-required` | by mode | New workers wait for approval. On in production, off in evaluation |
| `tray.dev-mode` | `false` | Allows loopback worker addresses. Only for local tests, in evaluation mode |
| `tray.workers.allowed-cidrs` | empty | Address ranges of workers, comma-separated |
| `tray.workers.connect-timeout` | `5s` | How long Tray waits to connect to a worker |
| `tray.workers.read-timeout` | `30s` | How long Tray waits for a worker's answer |
| `tray.bundled-worker.worker-id`, `tray.bundled-worker.fingerprint` | empty | Set by a Helix server for its bundled worker. Leave them empty otherwise |
| `tray.bundled-worker.others.<worker id>` | none | Set by a Helix server for its second bundled worker, the one for long runs (CWDI-652): the fingerprint of its keys |

### Heartbeats and states

| Setting | Default | What it does |
|---|---|---|
| `tray.heartbeat-seconds` | `15` | Heartbeat interval given to workers |
| `tray.lease-seconds` | `60` | A worker silent this long goes **Offline** |
| `tray.stale-after-missed-heartbeats` | `3` | A worker that missed this many goes **Stale** |
| `tray.reaper.enabled`, `tray.reaper.interval` | `true`, `10s` | How often Tray checks for silent workers |
| `tray.event-retention` | `90d` | How long worker state history is kept |

### Placement and dispatch

| Setting | Default | What it does |
|---|---|---|
| `tray.dispatch.enabled` | `true` | Sends queued runs to workers |
| `tray.dispatch.interval` | `2s` | How often |
| `tray.dispatch.ack-timeout` | `2m` | A sent run its worker hasn't reported by then is lost |
| `tray.dispatch.refused-retry` | `2m` | A worker that refused a run is asked again after this |
| `tray.dispatch.values-allow-http` | `false` | Sends parameter values to http workers |
| `tray.dispatch.preview-slots` | `1` | Slots kept for previews on server-run workers (0–64) |
| `tray.dispatch.preview-max-seconds` | `120` | Longest a preview may run (1–3600) |
| `tray.placement.slots-weight` | `1.0` | Weight of free slots in the score |
| `tray.placement.load-weight` | `0.5` | Weight of load per core |
| `tray.placement.heap-weight` | `0.25` | Weight of free heap |
| `tray.placement.rest-after` | `3` | Failures in a row before a worker rests |
| `tray.placement.rest-min`, `tray.placement.rest-max` | `5m`, `1h` | First and longest rest |
| `tray.long-runs.hours` | `4` | With workers labelled `pool=long`: a pipeline whose runs take longer than this at the median runs only there (CWDI-652) |
| `tray.history.prune-interval` | `1h` | How often run-time history of pipelines not run for 90 days is dropped |
| `tray.plugins.dir` | `data/plugin-packages` | Where uploaded plugin packages are kept |
| `tray.plugins.max-package-mb` | `200` | Largest plugin package an admin may upload |
| `tray.plugins.max-updating-per-label` | `1` | Workers sharing a wanted set that update at once |

### Fair sharing, allowed folders, rows

See [Fair sharing](#fair-sharing), [Allowed folders](#allowed-folders) and [Reading rows](#reading-rows).

### Runs of a Helix server

| Setting | Default | What it does |
|---|---|---|
| `tray.server-runs.servers.<submitter>` | none | The server address for a named submitter. https or this machine |
| `tray.server-runs.give-up-after` | `15m` | How long a run is retried while no worker can reach the server |
| `tray.server-runs.trusted-proxies` | empty | Proxies that end https in front of Tray |

### Run history and logs

| Setting | Default | What it does |
|---|---|---|
| `tray.runs.retention-days` | `14` | Days runs and ended jobs are kept |
| `tray.runs.lost-after` | `24h` | Runs of a worker offline this long end as lost |
| `tray.runs.log-allow-http` | `false` | Fetches logs, steps and rows from http workers |
| `tray.runs.log-timeout` | `4s` | Longest a worker may take over one log request |
| `tray.runs.memory-limit-mb` | `0` | Memory limit in MB of a job that names none (`memoryLimitMb`). 0: no limit. See "Memory guard" |
| `tray.runs.logs.key` | empty | Key for kept logs (32 bytes, Base64). Empty: no logs kept |
| `tray.runs.logs.key-file` | empty | A file with the key, and older keys in the next lines |
| `tray.runs.logs.old-keys` | empty | Older keys, comma-separated |
| `tray.runs.logs.retention-days` | `14` | Days kept logs are kept |
| `tray.runs.logs.max-size` | `5MB` | Most text kept of one log (64 KB–50 MB) |
| `tray.runs.logs.total-size` | `2GB` | Most space for all kept logs |
| `tray.runs.logs.fetch-enabled`, `tray.runs.logs.fetch-interval` | `true`, `5s` | Fetching logs of ended runs |
| `tray.runs.logs.clean-interval` | `1h` | How often expired logs are deleted |
| `tray.metrics.prune-interval` | `1h` | How often expired metrics are deleted |

### Older workers

| Setting | Default | What it does |
|---|---|---|
| `tray.carte.username`, `tray.carte.password` | empty | Shared Carte account for older plugins |
| `tray.carte.allow-http` | `false` | Sends that account over http |
| `tray.legacy.username`, `tray.legacy.password` | empty | Login of old Cartes' `<masters>` entry. Empty: off |
| `tray.legacy.poll-interval` | unset | How often legacy workers are polled |
| `tray.legacy.poll-allow-http` | `false` | Polls http legacy workers |

### Other

| Setting | Default | What it does |
|---|---|---|
| `server.port` | `8070` | Tray's port |
| `spring.datasource.url` | `jdbc:h2:file:./data/tray` | Tray's database |

## Troubleshooting and FAQ

| What you see | Why | What to do |
|---|---|---|
| Tray doesn't start: "must be at least 16 characters" or "must be different" | A token is missing, short, or reused | Set distinct tokens of 16+ characters |
| Tray doesn't start: "tray.sources.allowed.… entry … must start with file: or repository:" | A wrong allowed-folder entry | Correct it |
| Carte log: "Invalid Tray configuration: …. Carte is running but is not registered with Tray." | A worker setting is wrong | Fix what it lists and restart Carte |
| Carte log: "… (retrying)" or "… Carte keeps running and will retry" | Tray can't be reached, or refused | Check the URL, the token, the network and Tray's log |
| Registration refused with `advertised_url_rejected` | The worker's address is loopback, link-local, or outside `tray.workers.allowed-cidrs` | Set `advertised_url` to an address Tray may use, or widen the ranges |
| "Worker {id} is registered with a different secret …" | The worker lost its secret file | Reset the secret (see [Registration](#registration-secrets-and-approval)) |
| The worker stays **Pending** | Approval is on | Approve it on the Tray page |
| The worker is **Stale** or **Offline** | Its heartbeats don't arrive | Check the machine, the network and Carte's log |
| **No jobs** on the Tray page | An older plugin, and no shared account, no ranges, or http | Upgrade the plugin and Carte |
| Runs wait with `setting_missing` | A worker for server runs isn't approved, or isn't https | Approve it; check its addresses |
| Runs wait with `missing_plugins` | No worker has a needed plugin | Install it on a worker and restart Carte |
| Runs wait with `workers_refused` | Workers turned the run down | Read the workers' logs; the reason is also under **Placement** |
| Logs: "The log isn't sent over plain http" | Worker is http | Use https, or allow http on both sides |
| Logs: "the two clocks may differ" | Signed calls are more than 60 s off | Sync clocks with NTP; use the same Carte release as the plugin |
| Carte log: "shutdown_wait_seconds is set, but this Java doesn't let Carte handle SIGTERM" | Java runs with `-Xrs` | Remove `-Xrs` |
| Carte log: "This worker can't take runs of the Pentaho Server: its Kettle can't hide passwords in logs" | The Carte engine doesn't match the plugin | Use the Carte from the same Helix release |
| Rows: 503 `too_many_reads` | `tray.rows.max-concurrent` reached | Try again, or raise it |

**How many slots should a worker have?** Start with one per processor core (the default), and fewer if pipelines use much memory. Watch **Heap used** under **Over time**. For pools that run pipelines of different people or with sensitive data, use one (see [One run at a time](#one-run-at-a-time)).

**Can I run Tray twice for high availability?** Run one Tray per database: Tray keeps some things in memory, such as live run events and the keys for signed calls. Workers keep running their runs while Tray restarts, and report them when it is back.

**What happens to queued runs when Tray restarts?** They stay in the database and are sent after the restart, once workers have sent a heartbeat.

**Do workers need access to the Helix repository?** For runs of a Helix server, no: they fetch each run from the server. For runs of files or a repository, the worker needs that file or repository itself.

## Screenshots to add

None of these are in the guide yet. Take them with a test Tray and two test workers, never with real tokens on screen.

1. A Carte log right after start, showing "Registering with Tray …" and "Registered with Tray: state ONLINE". File: `docs/images/admin-guide/carte-registered-log.png`.
2. A Carte log of a worker with `server_runs_only=Y`, showing the fingerprint line (blur nothing else secret). File: `docs/images/admin-guide/carte-fingerprint-log.png`.
3. The console's Tray page with the new worker **Pending** and the **Approve** button. File: `docs/images/admin-guide/worker-pending.png`.
4. The Tray page's **Queue** with a run waiting under fair sharing (**Placement** shows the owner limit). File: `docs/images/admin-guide/queue-fair-share.png`.
5. A worker's **Plugins** list. File: `docs/images/admin-guide/worker-plugins.png`.
6. A run's **Kept logs** with "Kept by Tray until …". File: `docs/images/admin-guide/kept-log.png`.

<!-- ![A worker waiting for approval](images/admin-guide/worker-pending.png) -->
