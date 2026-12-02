# Performance scripts

Measure before optimising. These load a realistic data set and measure the hot queries and the API.

| File | What it does |
|---|---|
| `load-data.sql` | Fills the **test schema** `core_test` with 1M jobs (250k orders, 2,000 brands), 1M assignments, 2M events, 2M outbox rows, 400k notices. About 10 minutes. The next `mvn test` wipes it. |
| `explain.sql` | `EXPLAIN ANALYZE` of every hot query: engine, timers, relay, ops list, job detail, retention. |
| `LoadTest.java` | Open-loop HTTP load (fixed request rate, so a slow server shows up as latency). Mix: job detail, job list, transitions. Exits 1 unless p95 <= 300 ms and 0 failed (the gate). |
| `F6LoadTest.java` | F6 actions under load: brands mark jobs shipped, then creators confirm receipt with a photo. Same gate. |
| `FakeAiServer.java` | Stand-in for Backend A's `/ai/feedback`: answers 200 after a fixed delay, prints requests/s and the most open at once. |
| `relay-backlog.sql` | 60,000 waiting job events (20,000 jobs x 3) for measuring how fast the outbox relay drains. |
| `auth-seed.sql` | F1: 100,000 creators with one live session each (cookie `perf-session-<i>-padpadpad`) in `core_test`. |
| `brand-seed.sql` | F1 round B: companies with an admin session each (cookie `perf-brand-session-<i>-padpadpad`) and accepted jobs spread over them. |
| `BrandLoadTest.java` | F1 round B: brand inbox (dev headers vs session cookies) and "Shipped" with cookie + CSRF. Start the app and wait for `/actuator/health/readiness` = 200 (the startup query warm-up runs before it), then a gentle warm-up and a 20 s pause before measuring. |
| `creator-seed.sql` | F1 round C: complete creator passports with a session each (cookie `perf-creator-session-<i>-padpad`), two self-reported numbers and one screenshot. |
| `CreatorLoadTest.java` + `FakeBackendA.java` | F1 round C: passport reads, and the Instagram status poll through Backend B against a fake Backend A called directly (start `FakeBackendA.java` on :8100 and the app with `AI_FEEDBACK_URL=http://localhost:8100 AI_FEEDBACK_API_KEY=perf-key`). Use fresh creators for each measured run: a poll changes her status once. |
| `deletion-seed.sql` + `DeletionLoadTest.java` | F1 round C part 2: creators with 20 sessions and 3 screenshots, deleted through the ops endpoint (dev headers, OPS_LEAD). Run `creator-seed.sql` first. Gate p95 <= 200 ms, all 204. |
| `AuthLoadTest.java` | F1: what login adds per request (same endpoint, dev headers vs session cookies) and OTP send / verify / signup. Reads codes from the app log (fake sender). Run the app with the per-IP OTP limits raised, since all load comes from one IP. |
| `adrights-seed.sql` + `adrights-explain.sql` + `AdRightsLoadTest.java` | F13: 500,000 licences on top of `load-data.sql` (1-2 min), plans for every F13 query and sweep step (sweeps run in a rolled-back transaction), and the creator / brand / ops screens, code paste, audited reveal and extension request under load. Export running licences first: `SELECT job_id, creator_id, brand_org_id FROM core_test.job_ad_rights WHERE ends_at > now() + interval '10 days' AND code_wiped_at IS NULL ORDER BY random() LIMIT 12000` (`-At -F,`); run `java scripts/perf/AdRightsLoadTest.java 100 3000 1000 licences.csv`. |
| `address-seed.sql` + `address-explain.sql` + `AddressLoadTest.java` | G-X1: ~665k delivery-address copies on top of `load-data.sql` (sealed parts are random bytes, plans only), plans for every address query and the wipe sweep, and confirm / accept / reveal / screens under load. Export invited physical jobs first: `SELECT j.id, a.creator_id, j.brand_org_id FROM core_test.jobs j JOIN core_test.assignments a ON a.job_id = j.id AND a.status = 'ACTIVE' WHERE j.status = 'CREATOR_INVITED' AND NOT j.digital_only AND j.accept_due_at > now() + interval '2 hours' ORDER BY random() LIMIT 5000` (`-At -F,`); start the app with `--loofie.creators.require-bookable-to-accept=false`; run `java scripts/perf/AddressLoadTest.java 100 2000 1000 invited.csv`. Start the app as its own background task: one started with `( ... &)` inside a shell that then exits was left holding port 8081 without answering. |

```bash
PSQL="/c/Program Files/PostgreSQL/18/bin/psql.exe"
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -f scripts/perf/load-data.sql
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -f scripts/perf/explain.sql > explain.out

# job ids to hit
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -At \
  -c "SELECT id FROM core_test.jobs WHERE status='IN_PRODUCTION' ORDER BY random() LIMIT 20000" > jobs.txt

# app against the perf data, background jobs off so they do not skew the numbers
java -jar core-service/target/core-service-0.0.1-SNAPSHOT.jar --spring.profiles.active=local \
  "--spring.datasource.url=jdbc:postgresql://localhost:5432/core_db?currentSchema=core_test" \
  --spring.flyway.schemas=core_test --loofie.timers.enabled=false --loofie.outbox.relay.enabled=false \
  --loofie.retention.enabled=false

java scripts/perf/LoadTest.java <rps> <seconds> jobs.txt [listShare, default 0.25]
```

**Caveat:** on a laptop the app, the database and the load generator share one machine. Results are a lower
bound for the engine and not a capacity number for production; the real test runs on production-like hosting.

**Windows power mode (found 2026-11-27): set Settings → System → Power & battery → Power mode = Best performance
before any run.** On Balanced, Windows throttles the windowless app, load generator and Postgres on this hybrid CPU
(i5-13450HX): CPU ~30% but 15-84 threads waiting for a core, realistic mix at 500 rps p95 10 s instead of 5 ms, and the
2026-11-18 code failed the same way. This is the "intermittent database stall" of F1 round C, F7 and F9. Check it:
registry `HKLM:\SYSTEM\CurrentControlSet\Control\Power\User\PowerSchemes` `ActiveOverlayAcPowerScheme` must be
`ded574b5-45a0-4f42-8737-46345c09c238`. Then run the **baseline** first, `LoadTest.java 500 60 jobs.txt 0.02` → p95 ≈ 5 ms;
if not, stop: the machine is not fit, do not tune code.

**Seed order:** every seed tags its sessions `perf-seed` and `auth-seed.sql` deletes them all first. Run auth-seed +
`AuthLoadTest` before (or re-run) `brand-seed`, `creator-seed`, `deletion-seed`. Phone prefixes must stay distinct:
creator 90, ops 93, auth 94, swap 95, AuthLoadTest signups 96, e2e 97/98.

**Results 2026-11-27 (all ten, Best performance, after warm-up, 0 errors everywhere):**

| Test | Measured | Gate |
|---|---|---|
| `LoadTest` realistic mix (2% lists) | 500 rps p95 5 ms; 1,000 rps p95 4 ms | PASS |
| `LoadTest` heavy mix (25% lists), 200 rps | all p95 28 ms; **ops job list alone p95 51-63 ms** | PASS (300 ms); list just over the 50 ms read rule |
| `RefundLoadTest` 50 rps × 3,000 | request p95 6 ms, approve p95 7 ms | PASS |
| `F6LoadTest` 100 rps × 5,000 (whole flow) | every phase p95 3-6 ms | PASS |
| `DraftLoadTest endpoints` 100 rps × 1,000 | submit 5, review 8, screens 3 ms | PASS |
| `DraftLoadTest processing` 20 × 60 s 43 MB videos | 20/20 READY, 5.0 s each; screens p95 3 ms while transcoding | PASS (failed 2026-11-18) |
| `SwapLoadTest` 100 rps × 2,400 | offer 4, view 3, approve 5 ms | PASS (unproven before) |
| `OpsLoadTest` 100 rps × 3,000 | search 12, overview 1 (p99 208: 30 s refresh), payouts 3, time log 3 ms | PASS |
| `BrandLoadTest` inbox 500 rps, ship 300 rps | session adds 0 ms; ship p95 4 ms | PASS |
| `AuthLoadTest` 500 rps; OTP 50 rps × 1,500 | login adds 0 ms; send 5, verify 4, signup 5 ms | PASS |
| `CreatorLoadTest` 300 rps reads; 100 rps polls | read p95 1 ms; poll adds 3 ms | PASS |
| `DeletionLoadTest` 2 × 600 at 20/s | p95 10 ms, all 204; 0 live sessions left | PASS |
| `AdRightsLoadTest` 100 rps × 3,000 (2026-12-02, F13) | reads p95 2-11 ms (creator list 11), paste 4, reveal 2, extension 4 ms; baseline p95 3 ms first | PASS |
| `AddressLoadTest` 100 rps × 2,000 (2026-12-03, G-X1) | confirm 3, accept 3, reveal 3 ms; delivery and creator screens 2 ms; baseline p95 2 ms first | PASS |

Still laptop numbers (one machine for everything): the real gate is on production-like hosting.

**Gotcha found while writing this:** after a bulk load, run `ANALYZE` before inserting rows with foreign keys
into it. Otherwise the foreign-key checks are planned as if the table were empty and every insert scans it
(the first attempt took over 20 minutes for 1M rows instead of about 1).

F6 actions (each job can be shipped and received once, so take fresh `CREATOR_ACCEPTED` jobs per run):

```bash
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -At -F, -c "SELECT j.id, j.brand_org_id, a.creator_id
  FROM core_test.jobs j JOIN core_test.assignments a ON a.job_id = j.id AND a.status = 'ACTIVE'
  WHERE j.status = 'CREATOR_ACCEPTED' AND NOT j.digital_only ORDER BY random() LIMIT 6000" > f6jobs.txt
java scripts/perf/F6LoadTest.java <rps> <jobsPerPhase> f6jobs.txt
```

Outbox relay throughput (fake Backend A at 20 ms per request; only the relay runs):

```bash
java scripts/perf/FakeAiServer.java 8100 20 &
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -f scripts/perf/relay-backlog.sql
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -c "DELETE FROM core_test.scheduler_leases" # after a hard kill
AI_FEEDBACK_URL=http://127.0.0.1:8100 AI_FEEDBACK_API_KEY=perf java -jar core-service/target/core-service-0.0.1-SNAPSHOT.jar \
  --spring.profiles.active=local "--spring.datasource.url=jdbc:postgresql://localhost:5432/core_db?currentSchema=core_test" \
  --spring.flyway.schemas=core_test --loofie.timers.enabled=false --loofie.retention.enabled=false
# watch: SELECT count(*) FROM core_test.outbox WHERE published_at IS NULL AND parked_at IS NULL;
```

Measured 2026-11-15: 1,145 events/s with the defaults (32 in flight, batch 200). Throughput = in-flight / latency.
Warm the app up (a short low-rate run) before a gated load test: the first seconds after boot are slow.

Refund requests and approvals (an OPS_LEAD asks and approves PAID jobs: nobody accepted, under Rs 10,000):

```bash
PGPASSWORD=core_local "$PSQL" -h localhost -U core_app -d core_db -At -c "SELECT id FROM core_test.jobs WHERE status='PAID' ORDER BY random() LIMIT 3000" > paid.txt
java scripts/perf/RefundLoadTest.java 50 3000 paid.txt
```

Measured 2026-11-16: request p95 5 ms, approve p95 6 ms at 50 rps; engine at 500 rps unchanged (p95 2 ms).
