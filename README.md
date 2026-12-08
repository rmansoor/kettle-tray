# Tray

Tray is a worker registry and dispatcher for Kettle (Pentaho Data Integration) Carte workers.

- **Carte 10.1+ registers itself.** It registers on start, sends a heartbeat every 15 s with metrics and run changes, and deregisters on shutdown.
- **Tray is the source of truth.** It knows which workers exist, their state, their capacity, and which jobs and transformations ran where.
- **Admins see it in Helix Console.** Pentaho Server proxies `/api/tray/*` to Tray for the Console's **Tray** tab. Only users with Administer Security can use it.

Older Carte versions (9.x, 10.0) can still register through the legacy `<masters>` call and show up as legacy workers.

## Status

This repo holds the `/api/v1` contract (phase 1, CWDI-169). The Tray service itself (Java 21, Spring Boot) comes next in CWDI-172.

| Path | Contents |
| --- | --- |
| [`api/openapi.yaml`](api/openapi.yaml) | OpenAPI 3.1 contract for every endpoint, phases 1–3 |
| [`api/fixtures/`](api/fixtures) | Canonical mock data: 7 workers (every state plus a legacy worker), 200 runs, 24 h of metrics, and example request and response bodies |
| [`scripts/generate-fixtures.mjs`](scripts/generate-fixtures.mjs) | Seeded generator; output is the same on every run |
| [`scripts/validate-fixtures.mjs`](scripts/validate-fixtures.mjs) | Checks every fixture against its schema in the spec |

```sh
npm ci
npm run check      # lint the spec and validate the fixtures
npm run fixtures   # regenerate the fixtures after changing the generator
```

CI fails if the spec doesn't lint, if a fixture doesn't match the spec, or if the committed fixtures are out of date.

## Worker states

`PENDING → ONLINE ⇄ STALE → OFFLINE`, and `ONLINE ⇄ DRAINING`. Any state can move to `DEREGISTERED`. Registering again returns the worker to `ONLINE`, or to `PENDING` when approval is required.

A worker is `STALE` after 3 missed heartbeats and `OFFLINE` when its 60 s lease ends.

## Defaults

| Setting | Default |
| --- | --- |
| Heartbeat interval | 15 s (Tray can change it in each response) |
| Lease | 60 s |
| Approval for new workers | On in production |
| Run history retention | 10 days (configurable) |
| Worker state history | 90 days |
| Metrics | 1-minute buckets for 7 days, 1-hour roll-ups for 90 days |

## Security

| Link | Auth |
| --- | --- |
| Carte → Tray | Bearer registration token, one per environment; a worker can only act on its own `workerId` |
| Pentaho Server → Tray | Bearer admin service token from `tray.properties` |
| Tray → Carte | Cluster service account (Carte basic auth or JAAS) |
| Browser → Pentaho Server | Existing session; `/api/tray/*` requires Administer Security |

Tray rejects an `advertisedUrl` that points to a loopback or link-local address unless it runs in dev mode.

## License

Apache License 2.0. See [LICENSE](LICENSE).
