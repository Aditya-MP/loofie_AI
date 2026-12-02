# F13 Partnership ad code and ad rights: plan

Status: **approved 2026-12-02 as recommended (decisions 1, 3-6, 8, 10; 2 and 7 settled by the docs); built and tested, results in section 8. Decision 9 decided 2026-12-03: post and hide (account-level permission only as a fallback).**

Source: the updated Foundation v2 (2 Dec, Feature 13 + its gap-fix lines) and `Loofie_User_Journeys.md` (G-B10,
G-C9), which Rishabh made the source of truth on 2026-12-02. Their gap fixes are in scope, not optional.

## 1. Business purpose

Foundation v2, Feature 13: "After approval, if the brief includes ad rights, the creator sees an illustrated guide to
generating a Partnership Ad Code in Instagram. [VERIFY] current Instagram steps. The creator pastes the code. Loofie
stores it with the rights start/end dates and reminds the brand 7 days before rights expire." Foundation correction 8
says the same and adds "Loofie reminds **both sides** before expiry".

Why it matters to the business:
- The brand bought ad rights; without the code it can't run the video as a partnership ad (the ad shows the
  creator's handle, which is what makes UGC ads work).
- Rights with dates are what Loofie sells: "rights written down" is part of why the principal model holds up.
- The research behind `Loofie_User_Journeys.md` found that creators' **#1 complaint** is brands using videos after
  the agreed period. G-C9: the creator's job page shows "Licensed to <brand> for paid ads until <date>", and tells
  her when it is extended (and pays her) or ends.
- G-B10: an "Extend rights" button on the 7-day reminder: +30/60/90 days at a set % of the creator's rate
  (suggested 30% per 30 days [TEST]), invoiced like a job, the creator gets her share. **Split by owner:** the
  checkout and invoice are Backend A's (F4); the creator's share is paid by F8 (blocked on the CA). Backend B builds
  the rights side: the extension request, adding the period when payment is confirmed, notices, and the share recorded
  for F8 to pay.

Backend B builds the APIs, storage, reminders and audit; the illustrated guide and the screens belong to the apps.

## 2. What already exists

| Piece | Where | Status |
|---|---|---|
| Ad-rights length on the job's brief copy (`adRightsDays`, 1-3650, null = brief didn't say) | `draft.domain.Brief`, `job_briefs`, ops `PUT /api/core/ops/jobs/{id}/brief` | Built (F7 D1) |
| Video retention = rights period + 30 days after approval (null → 90 days) | `DraftGateAdapter.approved`, `DraftRetention` | Built (F7 D9) |
| One hook called on every approval path (brand approve, auto-approve, ops resolves a dispute as approved) | `job.domain.DraftGate.approved` | Built |
| Things after approval that outlive the job (master link, rating, open in `APPROVED`...`CLOSED`) | `DraftRules.APPROVED_STATES`, `BrandDraftService` | Built: same pattern to follow |
| Notices to the brand org / creator / ops | `NotificationService.toBrand/toCreator/toOps` | Built |
| Lease-held background sweep | `RetentionJob` (one instance holds the lease) | Built: same pattern |
| Creator's "willing to do partnership ads" | `creator_profiles.partnership_ads` | Built (F1 C); **not checked anywhere when a creator is offered a job** |
| Personal data erased on account deletion | `PersonalDataHolder` | Built |

## 3. Gaps

**From checking Instagram's current rules (Meta developer docs, 2 Dec 2026), the spec's main [VERIFY]:**

| # | Gap | Effect |
|---|---|---|
| G1 | **A partnership ad code belongs to a post on the creator's own Instagram.** Meta: "You can create an ad code for media you own" (`/{ig-media-id}/partnership_ad_code`). Hidden/archived posts can be used, but some post must exist. Loofie sells ad videos, not posts on her feed (the Agency doc calls feed posts "a different product, not v1") | The creator must upload the video to her Instagram (and may hide/archive it) to make a code. Nobody has told creators or brands this. **Founder decision + a real test with one Creator account.** Alternative Meta offers: *account-level permission* (the brand sends a request, the creator accepts in the Instagram app, the brand can run ads from her handle "without a pre-existing post"). That needs the brand's Meta business set-up, not a code |
| G2 | **How long a code lasts is unclear.** Instagram's help page (per search) says 180 days; third-party guides (Billo, July 2026) say 60 days; Meta's API docs say nothing | A 90-day right with a 60-day code stops the ad early. Backend B stores what we know; the guide copy waits for the test |
| G3 | **Turning the code off doesn't stop ads already running** (Instagram: "any active ads using the code will continue running") | Loofie can't technically end the rights. The end is contractual: the reminders and the "rights ended" notice are the enforcement, and they're logged |
| G4 | Spec disagrees with itself: F13 says remind **the brand**; correction 8 says **both sides** | Decide (decision 2) |
| G5 | **No rule if the creator never pastes the code.** No deadline, no chase, no ops queue | The brand paid for ad rights and gets nothing; ops only finds out when the brand complains |
| G6 | Creators who said "no partnership ads" on their profile can still be offered a job with ad rights (F9 swap offers are Backend B's) | A replacement creator refuses the code after delivery |
| G7 | No record of who looked at the code. It lets the brand run ads under the creator's name | Nothing to show in a dispute over misuse |
| G8 | Account deletion: the code ties to her Instagram, and the brand's licence still runs | Decide whether deletion removes the code before rights end (decision 5) |

## 4. Plan

| # | Change | Where | Size |
|---|---|---|---|
| T1 | **V23 migration.** `job_ad_rights` (one row per approved job whose brief has ad rights): job, creator, brand org, `rights_days`, `starts_at`, `ends_at`, `code` (nullable text), `code_saved_at/by`, `code_due_at`, `code_chased_at`, `expiry_notice_at`, `ended_notice_at`, `code_wiped_at`, `version`. `ad_rights_periods` (job, seq, starts_at, ends_at, source `ORIGINAL` / later `EXTENSION`): **`ends_at` = the last period's end**, so G-B10 adds rows, not columns. Partial indexes for each sweep (due and not yet done) | new package `adrights` (domain/app/infra/api, ArchitectureTest rules) | M |
| T2 | **Created on approval** through `DraftGate.approved` (every approval path), in the same transaction, only when `adRightsDays` is set. Start = approval time (decision 1), end = start + days. Idempotent: a second approval call changes nothing. Creator notice `AD_CODE_REQUESTED` | `DraftGateAdapter` → `AdRightsService` (a port in `job.domain`, no cross-feature infra) | S |
| T3 | **Creator:** `GET /api/core/creator/jobs/{id}/ad-rights` (G-C9: brand name, "paid ads", from/to, code status, code due) and `PUT .../ad-rights/code` (assigned creator only; from approval until rights end; replacing a wrong code is allowed and audited; format check: 6-256 printable characters, no spaces, final rule after G1's test). Also on her job list: "licensed until" | adrights api/app | M |
| T4 | **Brand:** `GET /api/core/brand/jobs/{id}/ad-rights` (dates, whether a code exists) and `POST .../ad-rights/code/reveal` (returns the code; **each reveal audited**, G7). Admin and members of that company only; other companies get 404 | adrights api/app | S |
| T5 | **Ops:** view any job's rights; set the code for the creator with a reason (pilot: the creator sends it on WhatsApp); `GET /api/core/ops/ad-rights?missingCode=true` queue sorted by how overdue; the count joins the F10 overview | adrights + ops overview | S |
| T6 | **Sweep** (lease-held, every 10 min, small batches, `FOR UPDATE SKIP LOCKED`): (a) code due (approval + 2 working days, creator's calendar) and missing → creator reminder + ops queue (G5); (b) 7 days before `ends_at` → `AD_RIGHTS_EXPIRING` to the brand (and the creator, decision 2); (c) at `ends_at` → `AD_RIGHTS_ENDED`: brand "stop running ads with this video", creator "your licence ended; you can turn the code off" (G3); (d) at `ends_at` + 30 days (with the videos, D9) → code wiped. Each step marks its time, so restarts never send twice | adrights app + scheduler | M |
| T7 | **G6 guard:** a F9 swap offer for a job whose brief has ad rights is refused for a creator whose profile says no partnership ads (clear reason). Uses the existing `CreatorEligibility` port | job app (swap offers) | S |
| T8 | **Records:** audit rows for code saved / replaced / revealed / set by ops / wiped; ad-rights facts in the job detail timeline. No code value in any log or event. Backend A event (`partnership_code_saved`) **not** sent until Aditya adds it to the contract with a test (decision 6) | adrights + audit | S |
| T9 | **Deletion:** `PersonalDataHolder` for ad rights per decision 5 | adrights | S |
| T10 | **G-B10 rights side.** Brand admin `POST /api/core/brand/jobs/{id}/ad-rights/extensions` (30/60/90 days, only while rights run, needs `Idempotency-Key`): records an extension request with its price (the % rule) and the creator's share, for Backend A's checkout. A SYSTEM call `confirmExtensionPaid` (same route as other payment facts) adds an `EXTENSION` period, moves `ends_at`, resets the reminder/end notices, tells the creator ("extended until X, you get ₹Y") and records her share for F8. Unpaid requests expire with the rights. The new period never starts before the old one ends | adrights + the payment-facts entry point | M |
| D1 | Docs: this plan's results, API notes for the app developers (new endpoints + 4 notice types), ops runbook "missing ad codes", open-asks sheet rows | docs | S |

## 5. Proof

- Unit: dates (start, end, 7-day point, working-day code due), code format, period maths for future extensions.
- Integration: rights created on **all three** approval paths and never for a brief without ad rights; created once
  on a repeated call; creator / brand / ops permissions (other creator, other company, member vs admin, ops reason
  required); code save window (before approval refused, after end refused); reveal audited; sweep sends each notice
  once across two runs and a restart; the code is wiped on time; deletion per decision 5; swap guard.
- `CompleteWorkflowTest` extended: approve → code requested → creator pastes → brand reveals → clock moved to
  7 days before end → reminder → end → ended notices → wipe.
- e2e (`FullFlowCheck`) gets the creator paste + brand reveal steps through real logins.
- Query plans on 1M jobs with ~500k rights rows: every sweep uses its partial index; creator/brand view by primary key.
- Load (laptop, Best performance mode, after the 5 ms baseline): views p95 ≤ 50 ms, code save / reveal p95 ≤ 300 ms,
  0 errors; sweep batch time with 10k due rows. Laptop numbers are a lower bound (hosting ask 8).

## 6. Decisions needed

1. **When rights start:** at approval (recommended: matches video retention, the brand pays for a fixed period, no
   dependence on the creator) — or when the code is saved.
2. ~~Expiry reminder~~ **Settled by the docs:** both sides (correction 8 "reminds both sides"; G-C9 tells the creator
   when it's extended or ends).
3. **Missing code:** the payout does **not** wait for the code (recommended: "paid on approval" is the promise, and
   G1 may make codes slow); creator reminder after 2 working days + ops queue — or hold the payout until the code is in.
4. **Who sees the code:** admin and members of that company, each reveal audited (recommended) — or admin only.
5. **Code after rights end / account deletion:** wiped with the videos at end + 30 days; if the creator deletes her
   account during the rights period, the code stays until the end and is then wiped (recommended: the licence is a
   contract Loofie sold; her code isn't contact data) — or wiped at deletion (the brand's ads lose the code mid-licence).
6. **Backend A events:** the docs add `rights_extended` (and the agency doc `partnership_code_saved`). Each needs a
   schema, example and contract test before we send it (FLOW.md). Recommended: build them behind the outbox now, ask
   Aditya to add them to the contract; send once his test exists.
7. ~~Periods table~~ **Settled by the docs:** G-B10 extensions are in scope, so rights are stored as periods.
10. **Extension price:** the docs suggest 30% of the creator's rate per 30 days [TEST], creator share "like any job".
    Recommended: price rule as a setting (not hard-coded) so the pilot can change it; Loofie's 15% fee on top as for jobs.
8. **G6 swap guard:** refuse offers to "no partnership ads" creators on ad-rights jobs (recommended) — or warn only.
9. **Decided 2026-12-03: post and hide is the standard.** The creator posts the video, makes the code and archives
   the post (one video, one licence, one end date). Account-level permission only as a fallback for a creator who
   cannot make a code; the end-of-licence notice then tells her to revoke it. Still needs one real test with a
   Creator account (does the code work after archiving; 60 or 180 days?) before the guide is written; the "post then
   archive" step goes into the creator terms and the booking screen.

## 7. Will stay open (who unblocks)

- G1 / G2: the real Instagram test and the guide's steps: **founders** (one Creator account and one brand ad account).
- The illustrated guide and the screens: **app developers**.
- Usage-rights terms in the brand MSA and creator Supplier Agreement (what "rights end" obliges the brand to do):
  **lawyer**.
- G-B10 money: the checkout and invoice are **Backend A's (F4)**; paying the creator's share is **F8 (CA tax model)**.
  Usage-rights extension terms: **lawyer**.
- Agency version (the code and the reminder go to the agency admin + assigned members; [VERIFY] whether an agency
  can use the code): in the docs, but agency organisations aren't built yet (Agency doc sprints 1-2). The rights
  record keeps the brand org id, so the reminder can widen to assigned members when agencies arrive.
- Real-server load numbers: **hosting ask 8**.

## 8. Results (2026-12-02)

Built as planned (T1-T10, D1). New package `adrights` (domain / app / infra / api); migration
`V23__f13_ad_rights.sql`.

### What was built

| # | Built | Where |
|---|---|---|
| T1 | `job_ad_rights` (one row per approved job with ad rights), `ad_rights_periods` (append-only, DB trigger), `ad_rights_extensions` (one open request per job, unique partial index); a partial index per sweep step | V23 |
| T2 | Licence starts in the approval transaction on all three paths (`APPROVE`, `AUTO_APPROVE`, `RESOLVE_APPROVE`) through `DraftGate.approved`; only when the brief copy has `adRightsDays`; idempotent; creator told `AD_CODE_REQUESTED`; code due = 2 working days (national holidays) | `DraftGateAdapter`, `AdRightsService.startOnApproval` |
| T3 | Creator: `GET /api/core/creator/ad-rights` (all her licences, keyset paged, works after the job closed), `GET /api/core/creator/jobs/{id}/ad-rights`, `PUT .../ad-rights/code {code}` (6-256 printable characters, no spaces; same code again = no change; a replacement is audited) | `AdRightsControllers.CreatorAdRights` |
| T4 | Brand: `GET /api/core/brand/jobs/{id}/ad-rights` (dates, periods, `codeSaved`, quotes for 30/60/90 days, `canExtend`), `POST .../code/reveal` (admin or member; audited every time; refused before a code exists and after the end) | `BrandAdRights` |
| T5 | Ops: `GET /api/core/ops/jobs/{id}/ad-rights`, `PUT .../ad-rights/code {code, reason}`, `GET /api/core/ops/ad-rights/missing-codes`; `queues.adCodesOverdue` in the overview | `OpsAdRights`, `OpsOverviewService` |
| T6 | Sweep, lease `ad-rights`, every 10 min, off with `loofie.timers.enabled=false`: (a) code overdue: creator + ops, once; (b) 7 days before the end: brand + creator; (c) the end: brand + creator, open extension expired; (d) end + 30 days: code removed. Each step marks and notifies in one transaction (`FOR UPDATE SKIP LOCKED`) | `AdRightsSweep` |
| T7 | Swap offers refused for a creator without "partnership ads" on a job whose brief has ad rights | `SwapOfferService` + `DraftGate.briefIncludesAdRights` |
| T8 | Audit actions `AD_CODE_SAVED/REPLACED/SET_BY_OPS/REVEALED`, `AD_RIGHTS_EXTENSION_REQUESTED/WITHDRAWN`, `AD_RIGHTS_EXTENDED` (never the code). Outbox events `AdCodeSaved`, `AdRightsExtensionRequested`, `AdRightsExtended` (never the code); the relay skips them until Backend A's contract has them (decision 6) | `AdRightsService` |
| T9 | Account deletion: a running licence keeps its code until the end, then it goes at once; ended ones go now; the open extension expires; no new extension | `AdRightsErasure` |
| T10 | G-B10 rights side: `POST /api/core/brand/jobs/{id}/ad-rights/extensions {days}` (admin only, `Idempotency-Key` required, 428 without), `POST .../extensions/{id}/withdraw`; `AdRightsService.extensionPaid` (SYSTEM only, no HTTP route, like order payment): new period from the old end, video retention moved to the new end + 30 days, creator told her share, a repeat is harmless, paid after withdraw/expiry refused ("refund it"). Price settings `loofie.ad-rights.*` (30% per 30 days + 15% fee) | `AdRightsService`, `DraftRetentionKeeper` |
| D1 | `docs/ops/ad-codes.md` (ops runbook), `docs/ops/daily-console.md` (queue), `docs/integration/backend-a-ai-service.md` ("F13 additions"); open-asks sheet #41, #47, #48 updated, #49-#52 added | docs |

**API notes for the app developers (open ask #47):** the endpoints above; new notice kinds `AD_CODE_REQUESTED`,
`AD_CODE_OVERDUE`, `AD_CODE_SAVED`, `AD_RIGHTS_EXPIRING`, `AD_RIGHTS_ENDED`, `AD_RIGHTS_EXTENDED` (brand / creator)
and `AD_CODE_MISSING`, `AD_RIGHTS_EXTENSION_REQUESTED`, `AD_RIGHTS_NO_CREATOR` (ops). A job without ad rights, or
someone else's, answers 404. The code appears only in the reveal response.

### Proof

| Test | What it proves |
|---|---|
| `AdRightsRulesTest` (5) | code format; licence end; 30/60/90 only; share = % of the fee per 30 days, rounded half up (Rs 5,000 fee: Rs 1,500 per 30 days); overflow refused; Loofie fee on top |
| `AdRightsFlowTest` (8) | all three approval paths start a licence, none without ad rights or brief, a repeat changes nothing; due = end of the 2nd working day (IST); other creator 404, bad code 422, creator view never shows the code, same code writes no new audit, replacement audited, member and admin reveal (2 audit rows), the code is in no audit row or outbox payload, other brand 404, creator reveal 403; ops sets a code with a reason, brand 403 there; sweep: chase once across runs (creator + ops), on-time code not chased, queue + overview count, 7-day notice to both sides, end notices once, no late 7-day notice, unpaid extension EXPIRED, reveal / paste / extend refused after the end, view says ENDED, code kept 30 days then removed; extensions: quotes, 428 without key, member 403, 45 days refused, key retry replays the same request, second open request refused, ops cannot mark it paid, paid: new end, 2 periods with the share, creator told, audit + outbox, repeat harmless, new 7-day notice for the new end, a withdrawn one cannot be paid or withdrawn again; periods append-only in the database; deletion keeps a running code to the end, expires the open request, blocks extensions, removes the code at the end, tells the deleted creator nothing; swap guard; creator sees her licence after the job CLOSED, other creator 404, ops 200, creator on the ops route 403 |
| `CompleteWorkflowTest` | brief with 60 days; creator A (replaced) cannot paste (404); creator B is asked, pastes, brand told, member reveals, admin extends 30 days (Rs 2,250 share on a Rs 7,500 fee), payment fact: end = approval + 90 days, 2 periods, creator told, the approved video's `delete_after` = new end + 30 days; after the job closed: 7-day notices to both, end notice, reveal 422, code removed 30 days later, creator list says ENDED |
| `ArchitectureTest` | new rule: nothing outside `adrights` touches its repository |
| `FullFlowCheck` (e2e, real cookies) | 72/72 (8 new): creator list empty, paste without CSRF 403, paste with no licence 404, creator reveal 403, creator on the ops queue 403, member on another job 404, extension without key 428, member extension 403 |
| Full suite | 386 run, 0 failures, 4 skipped (the usual Backend A contract and real-store tests) |

### Query plans (1M jobs + 500k licences: `scripts/perf/adrights-seed.sql`, `adrights-explain.sql`)

| Query | Plan | Time |
|---|---|---|
| Licence by job (every screen) | primary key | under 1 ms (the raw output's 61 ms is the script's `OFFSET 250000` picking an id) |
| Creator list, page of 20 | `job_ad_rights_creator_idx` | 0.1 ms |
| Periods / extensions of a job | primary key / `ad_rights_extensions_job_idx` | 0.1 ms |
| Ops missing-code page of 50 | `job_ad_rights_code_missing_idx` | 0.1 ms |
| Overview overdue count | was a bitmap scan reading ~25k table rows, **39 ms**; `ends_at` added to the index (INCLUDE), now index-only | **3.5 ms** |
| Sweep steps (a)-(d), batch of 200 | each step's partial index, then primary key | 3-7 ms per batch |
| Idle sweep step | partial index, 0 rows | 0.03 ms |
| Account deletion (one creator) | `job_ad_rights_creator_idx` | 0.5 ms |

### Load (laptop, Best performance confirmed in the registry, `scripts/perf/AdRightsLoadTest.java`)

Baseline first: `LoadTest 500 60 jobs.txt 0.02` gave p95 3 ms, 0 errors (after one discarded cold run on the freshly
loaded data: 134 x 503 from the ops-list bulkhead within one second, p99 0.9 s). Then 100 rps, 3,000 measured per
phase after 1,000 warm-up, 0 errors everywhere:

| Phase | p50 | p95 | p99 | Gate |
|---|---|---|---|---|
| Creator licence | 1 ms | 2 ms | 2 ms | ≤ 50 ms PASS |
| Creator list (20 per page) | 7 ms | 11 ms | 14 ms | ≤ 50 ms PASS |
| Brand view (with quotes) | 1 ms | 2 ms | 2 ms | ≤ 50 ms PASS |
| Ops missing-code queue | 1 ms | 2 ms | 2 ms | ≤ 50 ms PASS |
| Paste code (write + audit + notice + outbox) | 3 ms | 4 ms | 5 ms | ≤ 300 ms PASS |
| Reveal (audited) | 1 ms | 2 ms | 3 ms | ≤ 300 ms PASS |
| Extension request (idempotency key + audit + notice + outbox) | 3 ms | 4 ms | 8 ms | ≤ 300 ms PASS |

Laptop numbers are a lower bound (app, database and load tool on one machine); the real gate is production-like
hosting (open ask #8).

### Known costs and limits

- The creator list does 3 small lookups per licence (periods, extensions, brand name): 11 ms p95 for 20. Fine at
  ~25 licences per creator; batch them if a creator ever has hundreds.
- The extension's payment fact has no HTTP route (as for orders): F4 must call it. In the pilot ops confirms
  payments by hand; there is deliberately no ops route for money facts.
- The creator's "code due" counts national holidays only (the job engine's calendar has no creator state).
- Agency recipients (admin + assigned members) wait for agency organisations (Agency doc sprints 1-2).

### Still open (who unblocks)

- **Founders / ops:** decision 9 is decided (post and hide, 2026-12-03); still one real test with a Creator account
  (open ask #48: does the code work after archiving, 60 or 180 days?). The review window is decided too: 120 hours (#22).
- **Aditya:** event contract, extension payment fact from F4, shortlist filter (#50).
- **Lawyer:** what the end of a licence obliges the brand to do; extension terms (#51).
- **F8 (CA tax model):** paying the creator's share of paid extensions (#52).
- **App developers:** the guide screens, the new endpoints and notices (#47).
