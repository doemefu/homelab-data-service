# Deployment — homelab-data-service

data-service runs in namespace `apps` of the homelab k3s cluster and is deployed by Flux from this repo's `k8s/` directory. The platform side (Postgres DB/role, the Secret, the Flux objects) lives in the `homelab` repo (doemefu/homelab#115, PR doemefu/homelab#126). Contract: `docs/060-network-monitoring.md` §9 and §11.

## Manifests (`k8s/`)

| File | Content |
|---|---|
| `deployment.yaml` | `data-service`, `replicas: 1`, `automountServiceAccountToken: false`, port 8082, env from `data-service-secrets` (DB keys required; Cloudflare/AbuseIPDB keys `optional: true`), requests `100m`/`256Mi`, limits `1000m`/`512Mi`, startup/liveness/readiness on `/actuator/health` (300 s startup budget), Flux marker `# {"$imagepolicy": "flux-system:data-service"}` |
| `service.yaml` | ClusterIP `data-service:8082` (port name `http`) |
| `kustomization.yaml` | Lists both; this is the path (`./k8s`) that Flux syncs and updates |

The pod is hardened (#24): pod-level `runAsNonRoot` with numeric `runAsUser: 100` / `runAsGroup: 101` (the ids of the image's `appuser`; re-check them when the base image changes), `seccompProfile: RuntimeDefault`; container-level `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: [ALL]`. `/tmp` (a 64Mi disk-backed `emptyDir`) is the only writable path. After merging, check `kubectl -n apps rollout status deploy/data-service --timeout=400s`; a stalled rollout means revert (the old pod keeps serving meanwhile).

There is no Ingress and no Cloudflare Tunnel route. Only cluster-internal callers (furchert-ch) reach the API.

### JVM settings

`JAVA_TOOL_OPTIONS=-Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`.

This follows the §9 / 052 baseline except the metaspace cap. A local run of the NM-0 image under a 512 MiB limit measured about 56 MB of metaspace after startup and the first requests, which is 87 % of the 64m baseline before any collector code exists. The cap is therefore 96m. Heap use was about 37 MB and the container used about 170 MiB in total. Raise `-Xmx` to `192m` if a later collector needs it (§9 allows this).

## Image

GitHub Actions `Build and Push` (`.github/workflows/build.yml`) runs on every push to `main` except `k8s/**` changes. It runs `./mvnw verify`, then builds `linux/amd64` + `linux/arm64` and pushes:

- `ghcr.io/doemefu/homelab-data-service:<short-sha>`
- `ghcr.io/doemefu/homelab-data-service:main-<YYYYMMDDTHHMMSS>` — the tag Flux selects with `^main-[0-9]{8}T[0-9]{6}$`

No `latest` tag is published.

A push whose commits since the last successful run change only root `*.md` files, `docs/`, `.claude/`, `k8s/`, `LICENSE`, issue templates, `dependabot.yml` or the CI and CodeQL workflows runs the tests but builds no image, so nothing restarts (`.github/scripts/image_build_needed.py`, #86). To force a build: `gh workflow run build.yml --ref main`.

The push job runs only on `main` (job-level branch guard). The QEMU (`tonistiigi/binfmt`) and BuildKit (`moby/buildkit`) images it uses are pinned by tag and index digest in `build.yml`; Dependabot does not track them, so bump tag and digest together by hand. Pull requests build the image for `linux/amd64` without pushing (`ci.yml`, job `image`), and the `pin-check` job rejects any action that is not pinned by full commit SHA.

## Bootstrap sequence (NM-0) — completed 2026-09-23

`k8s/deployment.yaml` starts with the placeholder tag `main-20260923T000000`. That image was never built. auth-service and device-service were bootstrapped the same way: Flux image automation replaces the placeholder with the newest real tag and commits that change to `main`.

1. **Owner:** add the SOPS variable `data_service_db_password` in the `homelab` repo.
2. **Merge PR #18** (issue #13). `Build and Push` publishes the first `main-<timestamp>` image.
3. **Owner:** make the GHCR package `homelab-data-service` public. New GHCR packages are private by default. Keeping it private needs **two** credentials: `ghcr-auth` in `flux-system`, with the `secretRef` in `cluster/apps/data-service/imagerepo.yaml` enabled, only lets Flux scan tags. The pod also needs a docker-registry Secret in `apps`, referenced via `imagePullSecrets` in `k8s/deployment.yaml`, or the rollout ends in `ImagePullBackOff`. See the infrastructure repo's `DEPLOYMENT.md`, section "data-service (Flux, NM-0 onboarding)".
4. **Owner:** create an SSH deploy key with **write** access on this repo and store its private half as Secret `data-service-flux-auth` in `flux-system`. Allow the Flux push to `main` in this repo's branch ruleset, as for the other service repos.
5. **Merge homelab#126 and run playbook 59** (owner go). This creates the `data_service` role and DB and the `data-service-secrets` Secret. A second run must report 0 changes.
6. Flux reconciles `cluster/apps/data-service/`. The GitRepository and Kustomization apply `k8s/`, and the pod briefly shows `ImagePullBackOff` on the placeholder tag. The ImagePolicy then picks the tag from step 2, and ImageUpdateAutomation commits `chore: update data-service image to …` to `main`. That commit does not trigger a rebuild because `k8s/**` is ignored.
7. The pod starts and Flyway applies `V1__netmon_baseline`.

Steps 1, 3, 4 and 5 are owner actions (secrets, cluster mutations, merges). No automation in this repo performs them.

## NM-1 rollout (#14): Cloudflare inbound, blocklists, enrichment

NM-1 adds four collectors and the migration `V2__netmon_inbound` (five tables, additive). Merge order across repos (docs/060 §11): **doemefu/homelab#116 → this repo's #14 PR → doemefu/furchert-ch#61**.

1. **Cloudflare field probe (§4.2): done 2026-09-24.** The owner ran the `settings` probe against zone furchert.ch. Result:

   | | `httpRequestsAdaptiveGroups` | `firewallEventsAdaptive` |
   |---|---|---|
   | `enabled` | true | true |
   | `maxDuration` (max span of one query) | 2 592 000 s (30 d) | 2 592 000 s (30 d) |
   | `notOlderThan` (history available) | 2 678 400 s (31 d) | 2 678 400 s (31 d) |
   | `maxPageSize` | 10 000 | 10 000 |
   | `maxNumberOfFields` | 40 | 40 |
   | ASN fields | **not available** (`clientAsn`, `clientASNDescription` missing) | available |

   The collectors request only fields the probe lists:
   - `httpRequestsAdaptiveGroups` (query A): `count`, `avg.sampleInterval`, and the dimensions `clientIP`, `clientCountryName`, `clientRequestHTTPHost`, `clientRequestHTTPMethodName`, `clientRequestPath`, `edgeResponseStatus`. There is no ASN. A request-only IP has no ASN until it appears in a firewall event.
   - `firewallEventsAdaptive` (query B): `datetime`, `rayName`, `clientIP`, `clientCountryName`, `clientAsn`, `clientASNDescription`, `action`, `source`, `ruleId`, `clientRequestHTTPHost`, `clientRequestHTTPMethodName`, `clientRequestPath`, `userAgent`.

   If Cloudflare later drops a field, every run fails with `upstream` (GraphQL `errors[]`) until the field is removed from the query. The design keeps 5-minute runs and at most 24 h per query and catch-up, so the 31-day history is not used yet. The page sizes 5000/1000 stay below the 10 000 maximum. A 30-day initial backfill is a follow-up.
2. **Owner:** merge homelab#116 and run playbook 59. It adds the Secret keys `cloudflare-api-token` and `cloudflare-zone-id` to `data-service-secrets` (SOPS vars `data_service_cloudflare_analytics_token`, `data_service_cloudflare_zone_id`), plus the ServiceMonitor and the `NetmonCollectorStale` rule.
3. **Merge this PR.** Flux rolls out the new image; Flyway applies V2 on startup.
4. The env vars use `optional: true`. If step 2 has not run yet, the pod still starts; `cloudflare-requests` and `cloudflare-firewall` then fail every run with `lastErrorCode=credentials` in `/api/netmon/status`, never call out, and export no freshness gauge, so `NetmonCollectorStale` stays quiet. A running pod does not see Secret changes in env vars: after playbook 59 adds the keys, restart it once (`kubectl -n apps delete pod -l app=data-service`, owner go). Do not use `kubectl rollout restart`: the Deployment is Flux-managed, and Flux's next apply strips the `restartedAt` annotation, which can cancel the restart (verified 2026-09-24).
5. `reputation` (AbuseIPDB): the key is optional and set via playbook 59 (doemefu/homelab#146). The collector is disabled (`enabled=false`, no gauge) while `abuseipdb-api-key` is absent from the Secret. After adding it, recreate the pod as in step 4.

### Verification (§11 NM-1)

```bash
kubectl -n apps logs deploy/data-service | grep -E 'Migrating schema .* to version "2|\[cloudflare-|\[blocklists\]'
PSQL='kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service -c'
$PSQL "select version, success from public.flyway_schema_history_data order by installed_rank"     # 1 and 2
$PSQL "select window_start, is_final, count(*), sum(request_count) from netmon.inbound_request_groups group by 1,2 order by 1 desc limit 5"
$PSQL "select count(*) from netmon.firewall_events"            # run twice 5+ min apart: stable unless new events
$PSQL "select list_name, outcome, entry_count, fetched_at from netmon.blocklist_snapshots order by fetched_at desc limit 4"
$PSQL "select count(*) from netmon.ip_enrichment where blocklisted and (ip << '10.0.0.0/8' or ip << '172.16.0.0/12' or ip << '192.168.0.0/16')"   # 0
$PSQL "select collector, last_success_at, last_window_end, consecutive_failures, last_error_code from netmon.collector_state"
```

The first blocklist refresh runs at the next 05:00 UTC. There is no manual trigger in v1 (§7.3), so the blocklist checks above pass only after that run.

## NM-4 rollout (#17): login events

NM-4 adds the `login-events` collector, the migration `V5__netmon_login_events` (one table, additive) and four env vars: `AUTH_TOKEN_URL`, `AUTH_SERVICE_URL` and `AUTH_CLIENT_ID` as plain values, and `AUTH_CLIENT_SECRET` from Secret key `auth-client-secret` with `optional: true`. Order across repos (docs/060 §9, §11): **SOPS vars → playbook 59 (doemefu/homelab#134) → auth-service restart (doemefu/homelab-auth-service#96) → this repo's #17 PR → doemefu/furchert-ch#64**. The first three steps were done on 2026-09-24: auth-service logs "Login-event outbox enabled" since 13:03 UTC, and `data-service-secrets` has `auth-client-secret`.

1. **Merge this PR.** Flux rolls out the new image and a new pod, which reads `AUTH_CLIENT_SECRET` at start. Flyway applies V5 on startup.
2. `login-events` runs every minute at :15 s. The first run pulls the whole outbox from `after=0`, up to 10 pages of 500 events per run, so at most 72 h of history. The cursor (the last outbox id) lives in `collector_state.cursor`.
3. Status while something is missing:
   - **Secret key absent or empty when the pod started:** every run fails with `lastErrorCode=credentials` without calling out, and no freshness gauge is exported. After adding the key, recreate the pod once (`kubectl -n apps delete pod -l app=data-service`, owner go).
   - **Wrong secret, or the `data-service` client not seeded in auth-service:** the token call answers 401 `invalid_client`, and the run fails with `credentials`. Runs then back off (1, 2, 4 … up to 30 min) so auth-service does not log a failed client authentication every minute. The gauge exists and turns stale, so `NetmonCollectorStale` (15 min class) fires.
   - **auth-service outbox disabled** (its HMAC key missing): the endpoint answers 503, and the run succeeds with `lastErrorCode=upstream` and `consecutiveFailures: 0` ("no data yet"). The WARN line `[login-events] run completed with warning: code=upstream …` is expected.
4. An outage of data-service shorter than the outbox TTL (72 h) loses nothing; the next run catches up from the cursor. Events purged during a longer outage are lost without a marker; the first run after it logs `[login-events] last success older than the 72 h outbox TTL`.
   - `lastErrorCode=partial` with `consecutiveFailures: 0` means a run skipped outbox rows that violate the `login_events` contract (producer shape drift); the WARN line carries only the count.
5. **Secret rotation** needs both sides: the SOPS value, playbook 59, an update of the `oauth2_registered_client` row in auth-service (its seeder never updates an existing client; auth-service `INTERFACES.md`), then a data-service pod restart.

### Troubleshooting: auth-service database restored

`login_event_outbox` ids come from a sequence in `homelabdb`. After a restore of that database (or a recreated outbox table), new ids can start **below** the stored cursor. Runs then succeed with empty pages and `/status` looks fresh, while new events are skipped until the 72 h purge removes them. After any such restore, reset the cursor (owner go); the replay is absorbed by `event_id`:

```bash
kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service \
  -c "UPDATE netmon.collector_state SET cursor = NULL WHERE collector = 'login-events'"
```

### Verification (§11 NM-4)

```bash
PSQL='kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service -c'
$PSQL "select version, success from public.flyway_schema_history_data order by installed_rank"     # 1 to 5
$PSQL "select collector, last_success_at, last_window_end, cursor, consecutive_failures, last_error_code from netmon.collector_state where collector = 'login-events'"
# §11: a failed login from a test client appears within 2 min with ip_source = cf-connecting-ip
$PSQL "select occurred_at, outcome, ip_source, left(username_hmac, 8) from netmon.login_events order by occurred_at desc limit 5"
kubectl -n apps logs deploy/data-service | grep -E 'Migrating schema .* to version "5|\[login-events\]'
```

## NM-2 rollout (#16): egress snapshots

NM-2 adds the `egress` collector and the migration `V4__netmon_egress` (one table, additive). It needs no new env var or Secret: `PROMETHEUS_URL` exists since NM-3. Order across repos (docs/060 §11): **doemefu/homelab#118 coroot-node-agent DaemonSet → this repo's #16 PR → doemefu/furchert-ch#63** (already merged; its egress section shows "no data" until rows exist). This PR does not depend on the agents at merge time.

1. **Merge this PR.** Flux rolls out the new image; Flyway applies V4 on startup.
2. `egress` runs hourly at :07 UTC for the last completed hour and backfills up to 48 h (12 hours per run). While no coroot-node-agent publishes connect series (the node gate `coroot_node_agent_nodes` is empty, or the ServiceMonitor is not scraping), every run succeeds with `lastErrorCode=upstream` and `consecutiveFailures: 0`; the WARN line `[egress] run completed with warning: code=upstream warning=CollectorWarning: no node exposes the coroot egress metrics` is expected. The freshness gauge is set on every run, so `NetmonCollectorStale` (3 h class) stays quiet.
3. With agents running (raspi5 and mba1 since the spike), rows appear after the next :07 run and `lastErrorCode` becomes `null`. Hours from nodes without an agent simply have no rows.

**What a row is (§3.3, §4.6).** One row per hour, node, `container_id`, `destination` and `actual_destination`, from `increase(...[1h])` evaluated at the hour's end, plus a row for every connect series that merely existed in the hour (a brand-new destination has a single sample, which `increase()` cannot see; its first-hour counters are therefore a lower bound or 0). External destinations whose name resolves to several IPs are reported by coroot by name only (`destination = api.example.com:443`, empty `actual_destination`, `destination_ip` null). `is_new` marks a (namespace/workload/container, destination, port) not seen in the previous 30 days, so the first 30 days after the rollout over-report new destinations.

### Verification (§11 NM-2)

```bash
PSQL='kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service -c'
$PSQL "select version, success from public.flyway_schema_history_data order by installed_rank"     # 1 to 4
$PSQL "select collector, last_success_at, last_window_end, consecutive_failures, last_error_code from netmon.collector_state where collector = 'egress'"
$PSQL "select workload, destination_host, destination_port, fqdn, sum(bytes_sent) sent, sum(connects) from netmon.egress_flow_snapshots where workload = 'litellm' and destination_scope = 'external' group by 1,2,3,4 order by sent desc limit 10"   # §11: litellm's external destinations with FQDNs
$PSQL "select window_start, count(*) from netmon.egress_flow_snapshots group by 1 order by 1 desc limit 6"   # rows per hour, far below the 2 000 cap
```

## NM-3 rollout (#15): LAN snapshots

NM-3 adds the `lan` collector, the migration `V3__netmon_lan` (three tables, additive) and `PROMETHEUS_URL` (a plain value, no Secret). Order across repos (docs/060 §11): **doemefu/homelab#117 role rollout → this repo's #15 PR → doemefu/furchert-ch#62**. This PR does not depend on the role at merge time.

1. **Merge this PR.** Flux rolls out the new image; Flyway applies V3 on startup.
2. **Until the owner runs `10_base.yml --tags netmon_node`** (doemefu/homelab#117, needs the LAN), no node exposes the metrics. `lan` still succeeds every 15 min, advances its high-water mark and reports `lastErrorCode=upstream` with `consecutiveFailures: 0` in `/api/netmon/status`. Its freshness gauge is set on every run, so `NetmonCollectorStale` (90 min class) stays quiet; the WARN line `[lan] run completed with warning: code=upstream warning=CollectorWarning: no node exposes the homelab_netmon metrics` is expected.
3. After the role rollout, the next run (at most 15 min later) writes rows and `lastErrorCode` becomes `null`. It also backfills up to 48 h, but only from when the script started publishing.

**How windows are finalised (§4.6).** For the window `[T-15m, T)`, connections are evaluated at `T`, and node discovery plus the guarded bucket queries at `T+4m`. A node exposing `homelab_netmon_last_success_timestamp_seconds` is expected; it has published when its `homelab_netmon_bucket_end_timestamp_seconds` equals `T`. An expected node that has not published by `T+4m` holds the high-water mark and is re-checked once at `T+12m` (next run). If it still has not published then, the window is final without bucket rows for that node (WARN `[lan] window end=… not published by nodes=[…]`), and the mark moves on. A node whose series are gone entirely, such as a rebooting MacBook, is not expected and does not block anything. Its connection samples from the window are still written.

### Verification (§11 NM-3)

```bash
PSQL='kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service -c'
$PSQL "select version, success from public.flyway_schema_history_data order by installed_rank"     # 1, 2 and 3
$PSQL "select collector, last_success_at, last_window_end, consecutive_failures, last_error_code from netmon.collector_state where collector = 'lan'"
$PSQL "select node, dport, src_ip, max(peak_connections) from netmon.lan_connection_snapshots where dport = 1883 group by 1,2,3 order by 1,3"   # mosquitto clients by LAN IP
$PSQL "select window_start, node, sum(blocks) from netmon.ufw_block_snapshots group by 1,2 order by 1 desc limit 8"   # a test block appears within 30 min
```

**Post-rollout manual check (bucket guard and staleness).** The tests use canned Prometheus answers, so they cannot prove that the live guard and staleness handling stop a bucket from being counted twice. Once, after the role rollout, compare two adjacent windows of one node against that node's raw journal. The counts must match per window. The value for window `S` must not repeat in window `S+900` unless the journal shows the same count there.

```bash
S=$(( $(date -u +%s) / 900 * 900 - 3600 ))        # a completed bucket start, 1 h ago
for W in $S $((S + 900)); do
  echo "window $(date -u -r $W +%H:%M)"
  ssh raspi5 "sudo journalctl -k --since @$W --until @$((W + 900)) --no-pager -o cat | grep -cF '[UFW BLOCK]'"
  $PSQL "select coalesce(sum(blocks), 0) from netmon.ufw_block_snapshots where node = 'raspi5' and window_start = to_timestamp($W)"
done
```

The journal count includes the overflow row (`src_ip=other`), which the SQL sum covers as well. A mismatch in only one window points at the guard. If every window is 0 in the database, the node has not published: check `/status` for the "node window(s) finalised without the node's bucket" warning.

## WA-1 rollout (#53): web analytics ingest

WA-1 adds the migration `V6__webanalytics_ingest` (schema `webanalytics`, three tables, additive) and `POST /api/webanalytics/events` (contract `docs/100-web-analytics.md` §6, §7 in the `homelab` repo; Epic doemefu/homelab#348). No new env var, Secret key, NetworkPolicy or outbound destination; the write scope comes from auth-service (doemefu/homelab-auth-service#142, Flyway V10, live since 2026-11-08). Nothing writes to the endpoint until furchert-ch WA-2b is merged, and analytics stays dark until WA-6.

1. **Merge this PR.** Flux rolls out the new image; Flyway applies V6 on startup. The WARN line `DB: schema "webanalytics" already exists, skipping` is expected: Flyway creates the listed schema before V6 runs its `CREATE SCHEMA IF NOT EXISTS`.
2. Smoke test via port-forward (docs/100 §12.3). Request a furchert-ch client-credentials token with `scope=analytics:write` (same client and secret as the `netmon:read` token in "Verification (§11 NM-0)"), read it into `$TOKEN` without echoing it, and never paste tokens into logs or tickets:

   ```bash
   kubectl -n apps port-forward svc/data-service 8082:8082 &
   EMPTY='{"events":[],"edgeDrops":{"bot":0,"signed_in":0,"consent":0,"invalid":0,"path":0,"rate_limited":0,"mint_limited":0,"overflow":0,"expired":0}}'
   curl -s -o /dev/null -w '%{http_code}\n' -X POST -H 'Content-Type: application/json' -d "$EMPTY" localhost:8082/api/webanalytics/events   # 401
   curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "$EMPTY" \
     localhost:8082/api/webanalytics/events                              # {"accepted":0,"duplicates":0,"rejected":0,"capped":false}
   curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer $TOKEN" localhost:8082/api/netmon/status   # 403
   curl -s localhost:8082/actuator/prometheus | grep -c '^webanalytics_'   # 18 series
   kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service -c '\dt webanalytics.*'   # 3 tables
   ```

3. Database size baseline at WA-1 (2026-11-08): `data_service` 1 409 MB (`netmon.egress_flow_snapshots` 1 329 MB of it), the `data-postgresql-0` filesystem 48 % of 4.9 G. Re-measure with `select pg_size_pretty(pg_database_size('data_service'))` and `df -h` in the PostgreSQL pod; the WA-5 caps and the `WebAnalyticsTableLarge` alert bound the analytics share.

### Troubleshooting (WA-1)

| Symptom | Likely cause |
|---|---|
| 403 for the furchert-ch write token | Token requested with another data-service scope instead of `analytics:write`, or it carries a `role` claim. Without any data-service scope (or a user token) the answer is 401, because the audience is missing. Without auth-service V10 (doemefu/homelab-auth-service#142) the client cannot request the scope at all |
| 413 on `POST /api/webanalytics/events` | Batch over 64 KiB or more than 200 events; furchert-ch splits and retries |
| 400 for every batch | furchert-ch serialises a shape that differs from docs/100 §6.2 (missing or extra key, wrong JSON type); compare with `src/test/resources/webanalytics/c13-fixtures.json` |
| 500 with `[webanalytics] batch write failed: <class>` | Database unavailable, the 2 s statement timeout, or (a bug) a row that passed validation but hit a V6 CHECK; the log names only the exception class |

## WA-3a rollout (#54): rollup and read API

WA-3a adds the migration `V7__webanalytics_core_aggregates` (nine tables, additive), the `webanalytics-rollup` collector **shipped disabled**, and the read API `GET /api/webanalytics/*` (contract `docs/100-web-analytics.md` §7.5-§8.4, rev 3.4). No new env var, Secret key, NetworkPolicy, outbound destination or dependency; the read scope comes from auth-service (`analytics:read`, doemefu/homelab-auth-service#142).

1. **Merge this PR.** Flux rolls out the image; Flyway applies V7. The rollup stays off; no freshness series is exported, so `NetmonCollectorStale` cannot fire.
2. Verify via port-forward with an `analytics:read` token (read into `$TOKEN` without echoing it): `GET /api/webanalytics/status` → `webanalytics-rollup` `enabled: false`, `lastCompleteDay: null`; `GET /api/webanalytics/overview` → empty range; `GET /api/netmon/status` unchanged (no `webanalytics-*`); `curl -s localhost:8082/actuator/prometheus | grep -c 'collector="webanalytics-rollup"'` → 0. No latency check yet: without a final day the read endpoints return before running any aggregate query.
3. **Gate N1 (owner):** doemefu/homelab#350 (daily-class alert + catch-all exclusion) merged, then the owner runs playbook `41_monitoring.yml`; the run is recorded as a comment on #350.
4. **Enable follow-up PR** (separate, only after step 3; its description links the #350 comment): `k8s/deployment.yaml` gains

   ```yaml
   - name: NETMON_COLLECTORS_WEBANALYTICS_ROLLUP_ENABLED
     value: "true"
   ```

   This env var binds to the dashed key only because `application.yaml` defines `netmon.collectors.webanalytics-rollup.enabled`; `RollupEnableBindingTest` pins both the YAML entry and this binding, and shows that without the YAML entry no env var reaches the dashed key. Alternative: `SPRING_APPLICATION_JSON` with `{"netmon":{"collectors":{"webanalytics-rollup":{"enabled":true}}}}`. After rollout: the next 01:12 run writes yesterday with `final = false`, the 07:30 run rewrites it as final; `/api/webanalytics/status.lastCompleteDay` then shows yesterday.
5. **Latency check on the cluster** (docs/100 §17 WA-3a, Q4 b): only meaningful once final days cover the 365-day range, i.e. about a year after go-live. Until then record it in #54 as pending; the local test with 365 seeded days (under 60 ms per endpoint) is the gate. When the data exists, time each read endpoint with `from` = `lastCompleteDay` − 364 d and `to` = `lastCompleteDay` via port-forward and record the times; each must stay under 2 s.

### Troubleshooting (WA-3a)

| Symptom | Likely cause |
|---|---|
| `/status`: `webanalytics-rollup` `lastErrorCode=partial` | Another session held the rollup's advisory lock; the run stopped and the next run continues |
| `/status`: `webanalytics-rollup` `lastErrorCode=internal`, `consecutiveFailures` > 0 | A day failed (statement timeout, database error); the log names only the exception class; the next run retries the same days |
| `lastCompleteDay` stays the day before yesterday after 07:30 | Spring-forward day (the close moves to 08:15) or the 07:30 run failed; the next 01:12 run finalises it |
| 403 for the furchert-ch read token | Token requested with another data-service scope instead of `analytics:read`, or it carries a `role` claim. Without any data-service scope (or a user token) the answer is 401, because the audience is missing |

## WA-3b rollout (#55): paths, funnels, audience, coverage

WA-3b adds the migration `V8__webanalytics_path_aggregates` (eight tables, additive), raises the rollup definition to 2, and adds `GET /api/webanalytics/funnels`, `/paths`, `/audience`, `/coverage` plus the `/pages/detail` drilldown (contract `docs/100-web-analytics.md` rev 3.5). No new env var, Secret key, NetworkPolicy, outbound destination or dependency. The rollup gate N1 is unchanged.

1. **Merge this PR.** Flux rolls out the image; Flyway applies V8. `/api/webanalytics/status` then shows `definitionVersion: 2`; the four new endpoints answer with the empty state.
2. **Rollup still disabled:** nothing else happens. On the first enabled run (after gate N1) the collector backfills `daily_cf_baseline` from every day netmon holds (about 90 days, one statement and transaction per day) and recomputes the last 30 days with definition 2 (at most 31 days per run).
3. **Rollup already enabled when WA-3b ships:** the same happens on the next trigger (01:12 or 07:30). Check afterwards: `select count(*), min(day), max(day) from webanalytics.daily_cf_baseline;` and `select definition_version, count(*) from webanalytics.rollup_day group by 1;`.
4. `/coverage` compares nothing until WA-6 sets the go-live date (see "WA-6 rollout (#61)"); a future date also compares nothing until that day.

### Troubleshooting (WA-3b)

| Symptom | Likely cause |
|---|---|
| `/status`: `webanalytics-rollup` `lastErrorCode=partial`, message names the CF baseline | The Cloudflare-baseline step failed or its lock was held; the analytics days were written; the next run retries. The backfill message counts the failed days (`CF baseline backfill: n day(s) failed (…)`, with `remaining days deferred` after three failures in a row; the replace of rolled days reports `CF baseline refresh: n day(s) failed (…)`, with `remaining days skipped` after three failures in a row; a final day whose refresh failed keeps its earlier rows; it is not retried); the days already written stay, and the next run fills only the days still missing |
| `daily_cf_baseline` stays empty after enabling | netmon holds no request groups yet (Cloudflare collectors without credentials); the backfill retries on every run until netmon has data |
| The same day fails on every run with `QueryTimeoutException` | One Zurich day of netmon request groups exceeds the 120 s statement timeout; the other days are written. Time the day's `SELECT` with `EXPLAIN ANALYZE` in the PostgreSQL pod (index on `netmon.inbound_request_groups.window_start`) |
| `/funnels`, `/paths` or `/audience` return an empty range, or `/coverage` an empty `daily` although the go-live date has passed | No final day with definition 2 yet, or none after the newest final definition-1 day (for example after a rollback longer than 30 days; `definitionFrom` null) |

## WA-5 rollout (#56): caps, erasure, retention, freeze guard

WA-5 adds the ingest caps (429 `capScope`/`retryAt`, per-visitor cap), `DELETE /api/webanalytics/visitors/{visitorId}` with 2 h tombstones, the 396-day retention of `webanalytics.events`, the rollup freeze guard, the gauges `webanalytics_ingest_capped`, `webanalytics_events_today`, `webanalytics_raw_table_bytes` and the `/status` fields `dailyCap`, `capped`, `rawRetentionStart` (contract `docs/100-web-analytics.md` §6.3-§6.5, §7.5, §7.7, §7.9, §8.2; INTERFACES §1b, §1c, §2). **No migration**, no new Secret key, env var (defaults in `application.yaml`), NetworkPolicy or dependency.

Order (§17): roll this out **before** furchert-ch #157 merges (it needs the 429 and the DELETE) and before homelab #351 PR 2 (the gauge rules).

1. **Merge this PR.** Flux rolls out the new image.
2. Checks via port-forward (tokens read into variables without echoing them):

   ```bash
   kubectl -n apps port-forward svc/data-service 8082:8082 &
   curl -s localhost:8082/actuator/prometheus | grep -E '^webanalytics_(ingest_capped|events_today|raw_table_bytes) '   # three gauges
   curl -s localhost:8082/actuator/prometheus | grep -E 'webanalytics_events_rejected_total\{reason="(erased|visitor_cap)"\}'   # both at 0
   curl -s -H "Authorization: Bearer $READ_TOKEN" localhost:8082/api/webanalytics/status   # ingest.dailyCap 10000, capped false, rawRetentionStart = today − 395
   curl -s -o /dev/null -w '%{http_code}\n' -X DELETE -H "Authorization: Bearer $TOKEN" \
     localhost:8082/api/webanalytics/visitors/00000000-0000-4000-8000-000000000000   # 204 (nothing matched)
   ```

3. After the next 03:30 UTC run the log contains `[retention] webanalytics.events deleted=0` (it stays 0 until rows older than 396 days exist).

### Runbooks (canonical; the homelab `DEPLOYMENT.md` keeps only the cluster-level steps and links here)

All SQL runs in the PostgreSQL pod: `kubectl -n apps exec -it postgresql-0 -c postgresql -- psql -U postgres -d data_service`. Replace the example date `2026-11-05` (a Zurich day). Every block below is executed as written by `RunbookSqlIntegrationTest`, so keep the `-- runbook:` marker lines.

**Dump first.** Before any manual delete, stream a dump of the schema to the Mac (no copy inside the pod):

```bash
kubectl -n apps exec postgresql-0 -c postgresql -- pg_dump -U postgres -d data_service -Fc -n webanalytics \
  > "webanalytics-$(date +%Y%m%dT%H%M%S).dump"
```

**(1) Purge a poisoned day** (for example a bot burst that got through). Deletes the day's raw events and, in the same transaction, the `rollup_day` rows of D − 1, D and D + 1: visits reach 6 h into the neighbouring days, and without the rows the freeze guard (d) would keep the old aggregates of a final day. The next run (01:12 or 07:30) recomputes the three days (at most 31 missing days per run, only within the raw retention). `daily_ingest_stats` and `daily_enquiries` keep their counts.

```sql
-- runbook:purge-day
BEGIN;
DELETE FROM webanalytics.events
 WHERE occurred_at >= (DATE '2026-11-05')::timestamp AT TIME ZONE 'Europe/Zurich'
   AND occurred_at <  (DATE '2026-11-05' + 1)::timestamp AT TIME ZONE 'Europe/Zurich';
DELETE FROM webanalytics.rollup_day WHERE day BETWEEN DATE '2026-11-05' - 1 AND DATE '2026-11-05' + 1;
COMMIT;
```

**(2) Reset D − 1, D, D + 1** (recompute without deleting raw events, for example after a fix). The rows go, the days count as missing and are recomputed by the next run:

```sql
-- runbook:reset-days
DELETE FROM webanalytics.rollup_day WHERE day BETWEEN DATE '2026-11-05' - 1 AND DATE '2026-11-05' + 1;
```

**(3) Re-mark rollup days** (recompute days of the last 30 days on the next run, kept in place until then). Re-marking lifts the freeze guard (d): check first that the raw events are still there (`raw_now` close to `raw_events`), otherwise the recompute writes zeros. Older days: use (2), which deletes the row.

```sql
-- runbook:remark-days
SELECT r.day, r.raw_events,
       (SELECT count(*) FROM webanalytics.events e
         WHERE e.occurred_at >= r.day::timestamp AT TIME ZONE 'Europe/Zurich'
           AND e.occurred_at <  (r.day + 1)::timestamp AT TIME ZONE 'Europe/Zurich') AS raw_now
  FROM webanalytics.rollup_day r WHERE r.day BETWEEN DATE '2026-11-05' AND DATE '2026-11-06' ORDER BY r.day;
UPDATE webanalytics.rollup_day SET final = false WHERE day BETWEEN DATE '2026-11-05' AND DATE '2026-11-06';
```

**(4) Adjust caps.** A `k8s/deployment.yaml` PR in this repo (merged, Flux applies it), then `kubectl -n apps delete pod -l app=data-service`; the new pod re-seeds the counts from `events.received_at`:

```yaml
- name: WEBANALYTICS_INGEST_DAILYCAP      # default 10000
  value: "20000"
- name: WEBANALYTICS_INGEST_HOURLYCAP     # default 2500
  value: "5000"
- name: WEBANALYTICS_INGEST_VISITORDAILYCAP   # default 500
  value: "500"
```

**(5) Stop analytics ingest on the data side.** Prefer furchert-ch's kill switch `ANALYTICS_COLLECT_ENABLED=false` (its repo's DEPLOYMENT), which stops collection at the source. On this side set `WEBANALYTICS_INGEST_DAILYCAP` to `"0"` as in (4): every batch with analytics events gets the capped 429, while goals, enquiries and `DELETE /visitors/{id}` keep working. Side effects: `webanalytics_ingest_capped` is 1 all day, so `WebAnalyticsIngestCapped` fires, and every such day counts in `/coverage.dataQuality.cappedDays`.

### Troubleshooting (WA-5)

| Symptom | Likely cause |
|---|---|
| furchert-ch reports 429 for every analytics batch | A cap is reached (`/status` `ingest.capped`, `eventsToday`); the batch's `retryAt` says when it opens; caps of 0 cap everything (runbook (5)) |
| `/status`: `webanalytics-rollup` `lastErrorCode=partial` "freeze guard kept n day(s)" | A final day lost its raw events (manual delete without the `rollup_day` rows); follow runbook (1) or (2) for that day, or leave it (its aggregates stay as they were) |
| `DELETE /visitors/{id}` answers 503 | An ingest batch held the barrier for more than 1 s, a statement timed out, or more rows than fit into 2.5 s; furchert-ch retries, the tombstone keeps new rows out, the next call finishes it |
| WARN `ingest activity seed failed: <class>` at startup | Database not reachable at startup; caps count from 0 and one re-seed runs 5 minutes later |
| `webanalytics_raw_table_bytes` missing | No successful measurement yet (database unreachable since startup); WARN `raw table size not measured: <class>` |

## #57 rollout: egress volume (daily aggregate, 8-day raw retention)

data-service#57 (owner decision 2026-11-09): the hourly `netmon.egress_flow_snapshots` rows (≈ 1.36 GB, 94 % of `data_service`, ≈ 46 000 rows/day) shrink to 8 days, and the new daily aggregate `netmon.egress_flow_daily` (≈ 727 rows/day, ≈ 9 MB for 32 days) serves the older part of `/egress/top` windows (contract: docs/060 §3.3, §3.5, §7.2 as amended 2026-11-09; INTERFACES `/egress/top`).
- V9 is DDL only. data-service fills the daily rows itself: with every window replace, and through a per-day repair at the start of each `egress` run.
- The PVC threshold for the web analytics owner check (doemefu/homelab#351) is recorded here: the shared PostgreSQL volume `data-postgresql-0` grows to **10 GiB** (doemefu/homelab#359), and `WebAnalyticsTableLarge` fires at **3 GiB** (owner decision 2026-11-09).

**Preconditions:**
- doemefu/homelab#359 is done and the 10 GiB volume is verified.
- The docs/060 spec PR is merged.
- Merging is the rollout (Flux image automation). Do not merge, roll out or delete the pod within 30 min of 00:00 UTC (day boundary of the daily rows).

**Stage 1 (this PR):** it ships `NETMON_RETENTION_EGRESSFLOWSNAPSHOTSDAYS: "30"` in `k8s/deployment.yaml`. Nothing is deleted, `/egress/top` reads the hourly rows only (every allowed window starts after `now − 30 d`, with one hour of grace for a request whose window was computed a moment earlier), and the daily table fills.
1. After the first `egress` run (:07): the log has `[egress] daily repair recomputed=… failed=0`. The first run fills ≈ 30 days, one statement per day (estimated 1–3 s each; worst case ≈ 30 min if every day hits the 60 s statement timeout). A run that takes longer than an hour makes the next :07 run skip (per-collector lock); the 48 h catch-up then collects the windows.
2. `select count(*), min(day), max(day) from netmon.egress_flow_daily;` → about 700–800 rows per day, back to the oldest hourly day.
3. Parity, read-only, for a few days. Every row must show `equal = t` and the second query `differing = 0`. Replace `30` with the current raw retention.

```sql
-- runbook:egress-parity
-- Completed UTC days entirely inside the raw retention: daily sums equal the hourly ones.
WITH r AS (SELECT (window_start AT TIME ZONE 'UTC')::date AS day, count(*) AS rows, sum(bytes_sent) AS bs,
                  sum(bytes_received) AS br, sum(connects) AS c, sum(failed_connects) AS f
             FROM netmon.egress_flow_snapshots
            GROUP BY 1),
     d AS (SELECT day, sum(hourly_rows) AS rows, sum(bytes_sent) AS bs, sum(bytes_received) AS br,
                  sum(connects) AS c, sum(failed_connects) AS f
             FROM netmon.egress_flow_daily
            GROUP BY 1)
SELECT coalesce(r.day, d.day) AS day, r.rows AS raw_rows, d.rows AS daily_rows,
       (r.rows, r.bs, r.br, r.c, r.f) IS NOT DISTINCT FROM (d.rows, d.bs, d.br, d.c, d.f) AS equal
  FROM r FULL JOIN d ON d.day = r.day
 WHERE coalesce(r.day, d.day) > ((now() - interval '30 days') AT TIME ZONE 'UTC')::date
   AND coalesce(r.day, d.day) < (now() AT TIME ZONE 'UTC')::date
 ORDER BY 1;
```

```sql
-- runbook:egress-isnew-parity
-- Rows of the last 3 days whose 30-day look-back lies fully inside the hourly rows: is_new equals the old rule.
SELECT count(*) AS differing
  FROM netmon.egress_flow_snapshots s
 WHERE s.ingested_at > now() - interval '3 days'
   AND s.window_start >= (SELECT min(window_start) FROM netmon.egress_flow_snapshots) + interval '30 days'
   AND s.is_new <> NOT EXISTS (SELECT 1 FROM netmon.egress_flow_snapshots p
                                WHERE p.workload_key = s.workload_key AND p.destination_host = s.destination_host
                                  AND p.destination_port = s.destination_port
                                  AND p.window_start < s.window_start
                                  AND p.window_start >= s.window_start - interval '30 days');
```

The new rule looks back 30 whole UTC days plus the current day, so a difference can only come from an identity last seen 30–31 days earlier. Review any nonzero count before stage 2.

**Stage 2 (one-line follow-up PR):** remove the `NETMON_RETENTION_EGRESSFLOWSNAPSHOTSDAYS` entry, so the default of 8 days applies.
- The next 03:30 UTC retention run deletes ≈ 21–22 days (≈ 1.0 M rows) in batches of 5 000, each its own transaction. Hourly rows of a day without daily rows are never deleted (guard). The raw target runs before the daily target (32 d).
- Cost: a DELETE writes the heap pages and WAL; it does not touch the indexes. The autovacuum that follows scans the heap and all six indexes to remove the dead entries, which is the I/O burst. Let both land before the web analytics go-live.
- Wait for that vacuum: `select last_autovacuum, n_dead_tup from pg_stat_user_tables where relname = 'egress_flow_snapshots';` and `select * from pg_stat_progress_vacuum;`.
- Afterwards `/egress/top` serves 30-day windows from daily rows plus 8–9 days of hourly rows. Check the dashboard's 24 h, 7 d and 30 d egress sections.

**Optional: give the space back to the filesystem.**
- PostgreSQL keeps the ≈ 1.36 GB file and reuses the freed pages for new egress rows. With the 10 GiB volume the filesystem stays well below 50 %, so this step is only for the owner who wants the ≈ 1 GB back.
- Preconditions: stage 2 is done, the first retention pass and its autovacuum have finished, and at least 1 GB is free on the volume.
- Run it between :15 and :55 UTC, as a single statement:

```bash
kubectl -n apps exec postgresql-0 -c postgresql -- env PGOPTIONS='-c lock_timeout=5s' \
  psql -U postgres -d data_service -c 'VACUUM (FULL, ANALYZE) netmon.egress_flow_snapshots'
```

- It rewrites the ≈ 0.4 GB of live rows and indexes under an ACCESS EXCLUSIVE lock, estimated at 1–5 minutes. An `egress` run that starts meanwhile waits on the lock and then finishes; the dashboard egress section may show its fallback for that time.
- Compare `select pg_size_pretty(pg_total_relation_size('netmon.egress_flow_snapshots'));` before and after.
- Then do the Longhorn trim/snapshot checkbox on doemefu/homelab#359; the block-level size only shrinks after a filesystem trim.

### Troubleshooting (#57)

| Symptom | Likely cause |
|---|---|
| `/status` `egress` failed run, `lastErrorCode=partial` "daily rows missing in the is_new look-back", `consecutiveFailures` rising | The repair could not fill a day of the previous 30 days yet (more than 32 days to fill, or a recompute failed: WARN `daily recompute day=… failed: <class>`). The run counts as failed (no backoff), so `NetmonCollectorStale` (3 h class) fires if it persists; the windows are collected by the next successful run (48 h catch-up). Look at the WARN lines and the recompute statement timeout |
| `partial` "… day(s) of egress_flow_daily could not be recomputed" | A recompute failed (statement timeout 60 s, database); retried on the next run |
| The egress 30 d section shows less than before after stage 2 | The older part of 30-day windows counts whole UTC days only (the partial first day is left out, docs/060 §7.2) |

## WA-6 rollout (#61): coverage go-live date

WA-6 sets `webanalytics.coverage.go-live-date` with the env var `WEBANALYTICS_COVERAGE_GOLIVEDATE` in `k8s/deployment.yaml`. From that Europe/Zurich day on, `/api/webanalytics/coverage` compares consented tracking with the Cloudflare baseline (contract: `docs/100-web-analytics.md` §8.2, §11, §17 WA-6).
- No code change: the explicit empty YAML entry, the binding and the "null while unset or in the future" rule exist since WA-3b.
- The entry stays in the manifest after go-live. Rollback = remove the line.
- `GoLiveDateBindingTest.theManifestValueBindsToADate` checks the manifest value before Flux rolls it out: a quoted ISO date on the `data-service` container, no `valueFrom`, no other `WEBANALYTICS_COVERAGE*` entry, and it binds to a date. Without the entry the test is skipped (= no go-live date set). In the go-live PR, check in the surefire report (`target/surefire-reports/TEST-…GoLiveDateBindingTest.xml`, `skipped="0"`) that it ran.

**Choosing the day D.**
- D is the Europe/Zurich calendar day on which the flipped furchert-ch image (furchert-ch#158) is rolled out.
- Take the new furchert-ch pod's start time (`kubectl -n apps get pods -l app=furchert-ch -o jsonpath='{.items[*].status.startTime}'`, UTC) and convert it to Europe/Zurich.
- If that disagrees with the first `[analytics] forward summary` line with accepted > 0 in the furchert-ch log, the summary line wins.
- It is not the merge day of #158 if the build runs past midnight.
- D is partial by design: tracking starts at the flip, while Cloudflare counts the whole day, so D's coverage reads low. Flip in the morning so D has most of a day of tracking.

**Order:**
1. furchert-ch#158 is merged, its image is built and rolled out (the flip).
2. The furchert-ch post-flip checks V0–V13 pass.
3. Merge the manifest PR in this repo. It adds one entry to the `data-service` container's `env` list (D as a quoted ISO date, e.g. `"2026-11-20"`):

   ```yaml
               - name: WEBANALYTICS_COVERAGE_GOLIVEDATE
                 value: "2026-11-20"
   ```

   Merging on D + 1 is still valid: the date names the day, not the merge time.
4. Post-merge check (below), then the remaining E2E items that need it.
5. homelab#352 (`WebAnalyticsIngestSilent`) after the checklist has passed.

**Merge time.**
- Merging restarts the pod: Flux applies the env change.
- Do not merge or roll back in these UTC windows: **23:00–00:45** (egress day boundary at 00:00 UTC; rollup 01:12 Zurich = 00:12 UTC in winter, 23:12 UTC in summer), **03:15–03:45** (retention 03:30 UTC), **05:15–06:45** (rollup 07:30 Zurich = 06:30 UTC in winter, 05:30 UTC in summer).
- The other collectors run every few minutes and simply catch up after the restart.
- Like every restart, the WA-5 caps ledger re-seeds from `events.received_at` and the erasure tombstones are reset.

**Post-merge check (read-only, port-forward, `analytics:read` token read into `$TOKEN` without echoing it):**

```bash
kubectl -n apps port-forward svc/data-service 8082:8082 &
# --fail turns a 401/403/5xx into an error instead of an empty-looking answer; jq -e rejects any other shape.
curl -sS --fail -H "Authorization: Bearer $TOKEN" localhost:8082/api/webanalytics/coverage \
  | jq -e 'if has("baselineFrom") and (.daily | type == "array")
           then {baselineFrom, days: (.daily | length), firstDay: .daily[0].day}
           else error("not a /coverage response") end'
curl -sS --fail -H "Authorization: Bearer $TOKEN" localhost:8082/api/webanalytics/status | jq -e '.lastCompleteDay'
```

| When | Expected |
|---|---|
| Before D (a future date) | `baselineFrom: null`, `daily` empty |
| On D, before D + 1 07:30 Zurich | `baselineFrom: "D"`, `daily` still empty: D is not final yet, and only final days are served (WA-3a rule) |
| Once `/status` `lastCompleteDay` ≥ D (the 07:30 Zurich run on D + 1 starts the rollup; check its success, not the clock) | `firstDay == "D"`, and `daily[0].consentedPageviews > 0`; `byPage` and `enquiries` from D. `/status` otherwise unchanged |

The pre-launch Cloudflare rows (backfilled since WA-3b) stay stored and are never compared.

**Rollback.**
- Remove the `WEBANALYTICS_COVERAGE_GOLIVEDATE` entry (revert PR), within the same merge-time rules. The pod restarts, with the same ledger re-seed and tombstone reset.
- `baselineFrom` becomes `null` and `/coverage` is empty again. No data changes: aggregates, CF baseline and ingest stats stay.
- A wrong date is fixed by a one-line PR with the right one; nothing is stored per go-live date.

## Verification (§11 NM-0)

```bash
kubectl -n apps get pods -l app=data-service                 # Ready
kubectl -n apps logs deploy/data-service | grep -E 'Successfully applied|Started DataServiceApplication'
kubectl -n apps exec postgresql-0 -c postgresql -- psql -U postgres -d data_service \
  -c "select version, description, success from public.flyway_schema_history_data"   # contains version 1

kubectl -n apps port-forward svc/data-service 8082:8082 &
curl -s -o /dev/null -w '%{http_code}\n' localhost:8082/api/netmon/status              # 401
# With a furchert-ch client-credentials token (provided by homelab-auth-service PR #95, Flyway V6, live since 2026-09-23); read the secret into
# a variable without echoing it, and never paste tokens into logs or tickets:
curl -s -o /dev/null -w '%{http_code}\n' -H "Authorization: Bearer $TOKEN" localhost:8082/api/netmon/status   # 200
```

A token with another data-service scope instead of `netmon:read` (for example `analytics:read`) must get 403. A token without any data-service scope gets 401, because its `aud` lacks `https://data.furchert.ch`.

## Rollback

- **Rollback floor (`docs/054-access-token-audiences.md` §4 in the `homelab` repo):** while this service requires `aud` = `https://data.furchert.ch`, auth-service must not go back behind the release that issues it, not even for an unrelated reason: tokens would lose the name and every API call would answer 401. If it cannot be avoided, revert the data-service change first, wait until that is live (new pod ready, old one gone), then revert auth-service. Reverting data-service alone is safe at any time: the client id stays in `aud`.
- Code: revert the image tag commit in `k8s/deployment.yaml`, or suspend the Flux Kustomization `data-service`.
- Schema: migrations are forward-only. An older image ignores newer migrations only if they are additive, so never edit or delete a merged migration.
- WA-1 (V6, docs/100 §12.4): the previous image starts on a V6 database because Flyway ignores applied future migrations (`spring.flyway.ignore-migration-patterns` default `*:future`, not overridden here). Verified in WA-1 phase 1 and pinned by `WebAnalyticsUpgradeIntegrationTest`. Never edit or undo V6; the `webanalytics` schema simply stays. To stop ingest without a data-service change, set `ANALYTICS_COLLECT_ENABLED=false` in furchert-ch (pod delete).
- #57 (V9): additive. The previous image ignores V9 (`*:future`) and the daily table. During stage 1 nothing is lost. After stage 2 the previous image's 30-day egress view shows only the 8–9 retained days. On roll-forward the repair rebuilds missing and stale daily days.
- WA-5 (#56): no migration; revert the merge commit or pin the previous image. The previous image ignores the WA-5 settings and the `capped` stats rows, answers 200 again for every batch (no caps, no tombstones) and has no `DELETE /visitors/{id}` (the path is denied with 403, so furchert-ch keeps the forget pending). Rows deleted by retention or erasure cannot be restored (except from a dump), but retention deletes nothing before 396 days after the first event.
- WA-3b (V8): additive; the previous image (definition 1) starts on a V8 database (`*:future`) and treats definition-2 days as current, so it does not rewrite them; the V8 tables stay. No new dependency.
- WA-3a (V7): additive; the previous image starts on a V7 database (`*:future`). To stop the rollup without a code change, set `NETMON_COLLECTORS_WEBANALYTICS_ROLLUP_ENABLED` to `"false"` (or remove it; the YAML default is `false`) and delete the pod. If the alternative `SPRING_APPLICATION_JSON` was used to enable it, change it there too: it outranks the env var. Aggregates stay as they are. A re-enabled run only writes days that are missing, provisional days once they have closed, and days on an outdated definition within the last 30 days (final ones included); at most 31 days per category per run, so a long backlog takes several runs. Other final days are not rewritten. WA-3a adds no dependency.
- Collectors: set `netmon.collectors.<name>.enabled=false` to stop one source without a code change. Collector names contain dashes (for example `cloudflare-requests`), which a plain env var cannot express, so use `SPRING_APPLICATION_JSON` in the deployment:

  ```yaml
  - name: SPRING_APPLICATION_JSON
    value: '{"netmon":{"collectors":{"cloudflare-requests":{"enabled":false}}}}'
  ```

## Troubleshooting

| Symptom | Likely cause |
|---|---|
| Pod `CreateContainerConfigError` | Secret `data-service-secrets` missing, because playbook 59 has not run |
| `ImagePullBackOff` on `main-20260923T000000` | Expected until Flux writes the first real tag (step 6). If it persists, check GHCR visibility (step 3) and the Flux deploy key and ruleset (step 4). |
| Startup fails with `FlywayValidateException` | A merged migration was edited, or migrations were merged out of order |
| Every API call answers 500 `code=internal` | auth-service JWKS unreachable (`[auth] token validation unavailable` in the log) |
| 401 for a fresh furchert-ch token | Wrong `JWT_ISSUER`, the token was minted by another auth-service instance or key, or its `aud` does not contain `https://data.furchert.ch` (`spring.security.oauth2.resourceserver.jwt.audiences`): a token without a data-service scope, or auth-service is older than the audience release (see "Rollback") |
| 403 for a furchert-ch token | Token carries another data-service scope but not `netmon:read` (the scope was not requested, or the client migration from homelab-auth-service PR #95, Flyway V6, is not applied), or it carries a `role` claim |
| `/status`: `cloudflare-*` with `lastErrorCode=credentials` | `CLOUDFLARE_API_TOKEN`/`CLOUDFLARE_ZONE_ID` empty (Secret keys missing, or pod not restarted after playbook 59), token revoked/expired, or the token lacks Analytics:Read (firewall events may also need Firewall Services:Read, §4.2) |
| `/status`: `cloudflare-*` with `lastErrorCode=upstream` | Cloudflare 5xx/unreachable, or GraphQL `errors[]` — the WARN log line `[cloudflare] GraphQL errors: … first=…` names the problem (typically a field not available on the plan) |
| `/status`: `lastErrorCode=rate_limited` | Cloudflare 429; runs back off exponentially up to 30 min |
| `/status`: `lan` with `lastErrorCode=upstream` and 0 failures | No node exposes the NM-3 metrics: the `netmon_node` role is not rolled out (doemefu/homelab#117) or node-exporter is not scraping its textfile directory. Check `max by (node) (homelab_netmon_last_success_timestamp_seconds)` in Prometheus |
| `/status`: `lan` with `lastErrorCode=upstream` and 0 failures, `lastError` "… node window(s) finalised without the node's bucket …" | A node exposes `homelab_netmon_last_success_timestamp_seconds` but did not publish the bucket by `T+12m`: its script is failing while node-exporter keeps serving the last textfile (`NetmonNodeScriptStale` fires too). Check `systemctl status homelab-netmon.service` on the node named in the WARN line `[lan] window end=… not published by nodes=[…]` |
| `/status`: `lan` with `lastErrorCode=upstream` and failures > 0 | Prometheus unreachable or answering 5xx (`PROMETHEUS_URL`); runs back off up to 30 min and catch up afterwards (48 h cap) |
| `/status`: `egress` with `lastErrorCode=upstream` and 0 failures | No coroot-node-agent publishes `container_net_tcp_successful_connects_total` in the hour before the last window end: the DaemonSet's node gate is empty or the ServiceMonitor is not scraping (doemefu/homelab#118). Check `count by (node) (container_net_tcp_successful_connects_total)` in Prometheus |
| `/status`: `egress` with `lastErrorCode=truncated` | An hour had more than `netmon.egress.max-rows-per-window` (2 000) flows, so the smallest by bytes sent were dropped (WARN `[egress] window end=… kept … of … rows`). Or the bytes-sent query returned its full `topk` of 500 series, so smaller flows show 0 bytes sent (WARN `… hit its topk bound`). Raise the property or look for a workload with a destination explosion |
| `/status`: `lan` with `lastErrorCode=internal` | Prometheus rejected a query (HTTP 400/422 `bad_data`), a data-service bug. HTTP 422 `execution`/`timeout`/`canceled` is `upstream` (transient, with backoff) |
| `/status`: `lastErrorCode=truncated` with 0 failures | A 5-minute slice or a firewall page hit the page limit; data was written, the window may be incomplete |
| `/status`: `blocklists` with `upstream` | One list failed to download or parse; see `netmon.blocklist_snapshots.error`. The previous entries stay active |
