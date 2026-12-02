# G-X1 Creator delivery address: plan

Status: **approved 2026-12-02 (all six decisions as recommended); built and tested, results in section 8.**

Source: the updated Foundation v2 (F1 and F6 gap-fix lines) and `Loofie_User_Journeys.md` G-X1, the source of truth
since 2026-12-02. G-X1 is one of the five gaps the docs say to fix before the first paid pilot job.

## 1. Business purpose

The brand must post the product to the creator, but nothing says how the brand gets her address, for how long, or
what she agreed to. Under the DPDP Act her address is personal data, and here it is shared with a third party (the
brand). The docs' fix:

- The creator enters her delivery address **when she accepts a job** (pre-filled next time), with a one-line consent
  naming the brand ("Hydra Skin will see this address to ship your product").
- The brand sees it **only on that job, only until "Shipped"**, then masked to city and PIN.
- Never sent to Backend A (the `/ai/feedback` rule already bans personal data).
- Each view is logged as `address_viewed`, with no address in the record.

Without it, shipping in the real app depends on WhatsApp, the exact leakage the job thread (G-X3) is meant to stop.

## 2. What already exists

| Piece | Where | Status |
|---|---|---|
| Accept, ship, reship, receive, delivery issues | F5/F6 engine (`CREATOR_INVITED → ACCEPT → CREATOR_ACCEPTED → MARK_SHIPPED`, `DELIVERY_ISSUE → RESHIP`) | Built |
| Digital-only jobs skip shipping (`START_DIGITAL`) | F6 | Built: these need no address |
| Delivery screen for brand, creator, ops (own bulkhead) | `JobQueryService.delivery`, `GET /api/core/jobs/{id}/delivery` | Built: shows **no** address |
| A guard on ACCEPT through a port (`CreatorEligibility`) | `JobTransitionService` | Built: same pattern for "address confirmed" |
| Address shape and checks (line 1-2, city, state code, 6-digit PIN) | brand billing address, `CompanyService`, `StateCodes` | Built: reuse |
| AES-256-GCM for secrets the server reads back | `IdentityCrypto` (authenticator secrets) | Built: same method, a separate key |
| Audit log for views of personal data (`CREATOR_VIEWED`, `EVIDENCE_VIEWED`) | `AuditLog` | Built |
| Account deletion refused while the creator has active jobs; `PersonalDataHolder` erases the rest | F1 round C | Built |
| Creator city and state on the passport | `creator_profiles` | Built (no street address anywhere) |

## 3. Gaps

| # | Gap | Effect |
|---|---|---|
| G1 | **No delivery address is stored anywhere.** The brand has no way to get it in the app | Shipping only works over WhatsApp |
| G2 | **No consent record** naming who sees the address and why | No proof of consent for sharing personal data with the brand (DPDP) [LEGAL wording] |
| G3 | **The docs' "only until Shipped" breaks a reship.** After a lost or damaged parcel (`DELIVERY_ISSUE → RESHIP`) the brand must ship again, after "Shipped" | Read literally, the brand cannot reship. Needs the window to mean "while the brand has something to ship" (decision 2) |
| G4 | **A replaced creator's address** would stay visible to the brand after she leaves the job | Her data with a brand she no longer works for |
| G5 | **No retention rule**: once the parcel arrives the address has done its job | Kept for ever without a purpose (DPDP purpose limitation) |
| G6 | Nothing guarantees the address stays out of notices, outbox events, the audit log and app logs | One careless payload leaks it to Backend A or into logs |
| G7 | A creator can change her address after accepting (moved, typo) with no rule | The brand ships to the old one |
| G8 | Agency client warehouses (Agency doc scene 8: a shipping-contact link) | Not in this round: agency organisations aren't built (Agency doc sprints 1-2, 5-6) |

## 4. Plan

| # | Change | Where | Size |
|---|---|---|---|
| A1 | **V24 migration.** `creator_saved_addresses` (one per creator: the encrypted address, key id, updated_at) for the pre-fill. `job_delivery_addresses` (one per job + creator: brand org, **encrypted** line 1, line 2 and the creator's name and phone for the courier label; **plain** city, state code and PIN for the masked view and logistics numbers; consent text version + time; `wiped_at`). Partial index for the wipe sweep | new package `address` (domain/app/infra/api) | M |
| A2 | **Encryption:** AES-256-GCM with its own key `loofie.privacy.address-key` (key id stored per row, so it can be rotated); production refuses to start without it, local/tests use a public dev key with a warning, as `IdentityCrypto` does | `address.app.AddressCrypto` | S |
| A3 | **Creator:** `GET/PUT /api/core/creator/address` (her saved address); `PUT /api/core/creator/jobs/{id}/delivery-address {address? or useSaved, saveForNext, consent:true}` while invited (and later until the brand marks it shipped, G7): validates, stores the job copy with the consent line naming the brand, optionally saves it for next time. Brand told `DELIVERY_ADDRESS_CHANGED` if it changes after accept | address api/app | M |
| A4 | **Engine guard:** `ACCEPT` on a physical job is refused until this creator has confirmed an address for this job ("Confirm your delivery address first"). Digital-only jobs unaffected. Port `DeliveryAddressGate` in `job.domain`, like `CreatorEligibility` | `JobTransitionService` | S |
| A5 | **Brand:** the delivery screen gets the **masked** address (city, state, PIN) always. `POST /api/core/brand/jobs/{id}/delivery-address/reveal` returns the full address **only while the brand has something to ship** (`CREATOR_ACCEPTED`, or `DELIVERY_ISSUE` waiting for a reship); refused otherwise. Every reveal audited (`ADDRESS_VIEWED`: who, job, creator; no address). Admin and members (both ship) | address api/app | M |
| A6 | **Ops:** `GET /api/core/ops/jobs/{id}/delivery-address?reason=` full address with a reason (lost-parcel disputes), audited `ADDRESS_VIEWED_BY_OPS` | address api/app | S |
| A7 | **Lifecycle:** when the creator leaves the job (replaced, withdrew, declined after a swap) her job copy is wiped in that transaction (G4); a sweep wipes job copies **30 days after the product was received**, or when the job ends without delivery (G5). Lease-held, off with the other clocks | address app + engine hook | M |
| A8 | **Account deletion:** saved address erased; any remaining job copies wiped (deletion is already refused while jobs are active) | `PersonalDataHolder` | S |
| A9 | **Leak tests (G6):** after the full flow, the address text appears in no `notifications`, `outbox`, `job_events` or `audit_log` row, and not in the app log | tests | S |
| D1 | Docs: plan results, API notes for the app developers, ops runbook "lost parcel: reading an address", open-asks rows (prod key, lawyer consent text, apps) | docs | S |

The pilot changes nothing: until the apps ship this screen, ops passes the address on WhatsApp with the creator's
written OK (the docs' pilot rule).

## 5. Proof

- Unit: address validation (lines, city, state code, PIN), masking, encryption round trip, wrong key or tampered
  data refused, key id kept.
- Integration: accept refused without an address on a physical job and allowed on a digital one; consent required;
  the consent names the brand; saved address pre-fills; change after accept tells the brand and is refused once
  shipped; brand reveal allowed in `CREATOR_ACCEPTED` and in a reship-pending `DELIVERY_ISSUE`, refused after
  "Shipped" and after receipt; other brand / other creator 404; every reveal audited; ops needs a reason;
  replacement wipes the old creator's copy at once; the sweep wipes 30 days after receipt (and on a job that ended
  without delivery), once; deletion erases; the leak test (A9); ciphertext in the table is not the plain text.
- `CompleteWorkflowTest`: both creators confirm addresses; the brand reveals before each shipment; after the swap
  creator A's copy is gone; after receipt the brand sees only the masked address.
- e2e: real-session checks (CSRF on the address PUT, role refusals).
- Query plans (1M jobs): reveal and delivery screen by key; the wipe sweep on its partial index.
- Load (Best performance, baseline first): reveal and the delivery screen p95 ≤ 50 ms; address confirm and accept
  p95 ≤ 300 ms; 0 errors.

## 6. Decisions needed

1. **When the address is given:** a separate "confirm address" step before Accept, and Accept refused until it is
   done (recommended: the brand can ship the moment she accepts) — or accept first and give the address within a
   few hours (faster accept, but the brand's 3-working-day ship clock starts without an address).
2. **The brand's window (G3):** full address while the brand has something to ship: after accept, and again while a
   lost or damaged parcel waits for a reship; masked otherwise (recommended: the docs' "until Shipped", made to work
   for reships) — or strictly until the first "Shipped" (a reship then needs ops to pass the address by hand).
3. **Who at the brand:** admin and members, each reveal audited (recommended: whoever packs the parcel needs it) — or
   admin only.
4. **How long the job copy is kept:** 30 days after the product was received, then wiped (recommended: covers the
   damage window and a late dispute) — or wiped at receipt — or kept until the job closes.
5. **App-level encryption** with its own key (recommended: a database dump, a support query or a backup copy shows no
   addresses; costs one more production secret) — or rely on the database's disk encryption only.
6. **Name and phone on the label:** store the creator's name and the phone she gives for the courier with the job
   copy, encrypted, shown with the address (recommended: couriers need both) — or address only (the brand calls ops
   for a phone, which defeats the point).

## 7. Will stay open (who unblocks)

- Consent and privacy-notice wording for sharing the address with brands: **lawyer** (DPDP notice; the docs mark it
  [LEGAL]).
- The production encryption key: **hosting owner** (with the other secrets, open ask #2).
- The screens: **app developers**.
- Agency client warehouses (a shipping link for the client's warehouse): waits for agency organisations.

## 8. Results (2026-12-02)

Built as planned (A1-A9, D1). New package `address` (domain / app / infra / api); migration
`V24__gx1_delivery_addresses.sql`; port `job.domain.DeliveryAddressGate`.

### What was built

| # | Built | Where |
|---|---|---|
| A1 | `creator_saved_addresses` (all sealed), `job_delivery_addresses` (name, phone, lines sealed; city, state, PIN plain; consent version + time; `wipe_after`, `wiped_at`); a wiped row keeps nothing but ids and times (CHECK constraints) | V24 |
| A2 | `AddressCrypto`: AES-256-GCM, fresh IV per value, key id bound as associated data; prod refuses to start without `LOOFIE_ADDRESS_KEY`, dev key only on local/tests (refused under the prod profile) | `address.app` |
| A3 | Creator: `GET/PUT /api/core/creator/address` (saved), `GET/PUT /api/core/creator/jobs/{id}/delivery-address {address \| useSaved, saveForNext, consent}`; allowed while invited, accepted or a delivery issue is open; consent text names the brand; a change after accepting tells the brand (`DELIVERY_ADDRESS_CHANGED`, no address in it) | `AddressService` |
| A4 | Engine: `ACCEPT` on a physical job refused until this creator confirmed an address for it ("Confirm your delivery address for this job first"); digital jobs unaffected | `JobTransitionService` |
| A5 | Delivery screen: `deliveryTo` = city, state, PIN for everyone in scope; brand `POST /api/core/brand/jobs/{id}/delivery-address/reveal` (admin or member) only in `CREATOR_ACCEPTED` or `DELIVERY_ISSUE`, audited `ADDRESS_VIEWED` each time | `JobQueryService`, `AddressService` |
| A6 | Ops `GET /api/core/ops/jobs/{id}/delivery-address?reason=` (5+ characters), audited `ADDRESS_VIEWED_BY_OPS` with the reason | `AddressService` |
| A7 | Engine hooks: a creator leaving (decline, timeout, expiry, replace, refund, cancel, withdraw, release) wipes her copy in the same transaction; `PRODUCT_RECEIVED` sets wipe at +30 days (a later receipt after a reship moves it on); a terminal state times any untimed copy for now; lease-held sweep `address-wipe` every 30 min, off with `loofie.timers.enabled=false` | `AddressGateAdapter`, `AddressSweep` |
| A8 | Account deletion: saved address deleted, every copy wiped | `AddressErasure` |
| A9 | Leak checks in `AddressFlowTest` and `CompleteWorkflowTest` (below); app logs checked after e2e and load (0 matches) | tests |
| D1 | `docs/ops/delivery-addresses.md` (runbook), `docs/ops/deploy-runbook.md` (new required secret), open-asks sheet #2 and #47 updated, #53 added (lawyer: consent wording) | docs |

Also fixed while running the suite: `HolidayAdminTest` assumed the shared test clock was still on its start date and
failed once a new test class moved it; it now sets its own clock.

**API notes for the app developers (open ask #47):** Accept on a job with a product now needs the delivery address
first (422 "Confirm your delivery address for this job first"). New endpoints above; `deliveryTo` on
`GET /api/core/jobs/{id}/delivery`; new notice `DELIVERY_ADDRESS_CHANGED` (brand). The consent text to show comes in
`GET /api/core/creator/jobs/{id}/delivery-address` (`consentText`, `consentVersion`). Phone is returned as +91 and
10 digits.

### Proof

| Test | What it proves |
|---|---|
| `DeliveryAddressTest` (3) | tidying, masking, phone forms (+91, 91, 0, spaces, brackets), every field's limits, state codes, PIN |
| `AddressCryptoTest` (3) | round trip, a new ciphertext each time, no plain text in it, a changed byte / another key id / another key refused, prod needs a real 32-byte key, dev key refused under prod |
| `AddressFlowTest` (8) | accept refused without an address; consent required; no saved address refused; other creator 404; brand cannot confirm; confirm tidies, saves for next time, names the brand in the consent text, audited, consent version stored; accept then works; next job pre-fills and `useSaved` works; digital job needs none and accepts; brand: no reveal before accept, masked screen, reveal (line 2 included) audited per reveal, other brand 404, creator 403, change before shipping tells the brand once and shows the new one, no reveal and no change after "Shipped", screen still masked; reveal works again in a delivery issue; ops needs a reason, brand 403, audited; decline wipes at once; receipt keeps 30 days then the sweep wipes it (nothing left: lines, city, PIN all null); ended job wiped on the next sweep; deletion erases saved + copies; street, phone and name appear in no row of `job_delivery_addresses`, `creator_saved_addresses`, `notifications`, `outbox`, `job_events`, `audit_log` |
| `CompleteWorkflowTest` | accept refused, consent required, A confirms over HTTP, accepts; delivery screen masked; member reveals; masked after "Shipped"; A replaced: her copy wiped; B confirms, accepts, admin reveals; B's receipt sets wipe at +30 days; at the end the sweep wipes it; no street or phone in notifications, outbox, job_events, audit_log or the address table; A's saved address comes back |
| Existing tests | 10 accepts of physical jobs now confirm an address first (`JobFixtures.confirmAddress`) |
| `ArchitectureTest` | new rule: nothing outside `address` touches its repository (13 rules) |
| `FullFlowCheck` (e2e, real cookies) | 79/79 (7 new): save without CSRF 403, saved address tidied, bad PIN 422, confirm on a job she is not on 404, creator reveal 403, creator on the ops view 403, member reveal on another job 404 |
| Full suite | 401 run, 0 failures, 4 skipped (the usual Backend A contract and real-store tests) |

### Query plans (1M jobs, ~665k address copies: `scripts/perf/address-seed.sql`, `address-explain.sql`)

| Query | Plan | Time |
|---|---|---|
| One job copy (reveal, screens) | primary key | 0.4 ms |
| Accept guard (confirmed?) | `job_delivery_addresses_creator_idx` | 0.04 ms |
| Wipe sweep, batch of 500 | `job_delivery_addresses_wipe_idx`, then primary key | 6.8 ms |
| Receipt (time one job's copies) | primary key | 0.2 ms |
| Account deletion (one creator) | `job_delivery_addresses_creator_idx` | 0.1 ms |

### Load (laptop, Best performance confirmed, `scripts/perf/AddressLoadTest.java`)

Baseline first: `LoadTest 500 60 jobs.txt 0.02` gave p95 2 ms, 0 errors (after one discarded cold run). The app ran
with `--loofie.creators.require-bookable-to-accept=false` (the perf creators have no passports). 100 rps, 2,000
measured per phase after 1,000 warm-up, each invited job used once, 0 errors everywhere:

| Phase | p50 | p95 | p99 | Gate |
|---|---|---|---|---|
| Confirm address (validate, seal, consent, audit) | 2 ms | 3 ms | 4 ms | ≤ 300 ms PASS |
| Accept (engine with the address guard) | 2 ms | 3 ms | 4 ms | ≤ 300 ms PASS |
| Brand reveal (open + audit) | 2 ms | 3 ms | 3 ms | ≤ 300 ms PASS |
| Delivery screen (masked address) | 1 ms | 2 ms | 3 ms | ≤ 50 ms PASS |
| Creator address screen (opens her copy and saved address) | 1 ms | 2 ms | 3 ms | ≤ 50 ms PASS |

App log after the run: 0 errors, 0 lines with the test address or phone. Laptop numbers are a lower bound; the real
gate is production-like hosting (open ask #8).

### Known limits

- **Key rotation is not built.** Each row stores its key id, and a value under another key is refused (never
  mis-read), but there is no re-seal job yet: keep one key until one is needed.
- The consent text is a draft (`gx1-share-with-brand-draft-1`) until the lawyer's wording (open ask #53).
- A wrong address after "Shipped" cannot be changed in the app (by design); ops handles it with the courier, or a
  delivery issue reopens it.
- Agency client warehouses wait for agency organisations.

### Still open (who unblocks)

- **Lawyer:** consent wording and the privacy-notice line (#53).
- **Hosting owner:** `LOOFIE_ADDRESS_KEY` in production with the other secrets (#2).
- **App developers:** the confirm screen before Accept, the reveal on the brand's shipping screen (#47).
