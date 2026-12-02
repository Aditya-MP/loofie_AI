package com.loofie.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.loofie.core.common.Ids;
import com.loofie.core.draft.app.DraftWorker;
import com.loofie.core.job.app.JobTransitionService;
import com.loofie.core.job.domain.Actor;
import com.loofie.core.job.domain.JobAction;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;
import com.loofie.core.job.timer.DeadlineWorker;
import com.loofie.core.ops.app.OpsOverviewService;
import com.loofie.core.order.app.OrderSubmissionService;
import com.loofie.core.order.app.OrderSubmissionService.Pick;
import com.loofie.core.support.IntegrationTest;
import com.loofie.core.support.JobFixtures;
import com.loofie.core.support.MutableClock;
import com.loofie.core.support.SampleVideos;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole business, one order, through the HTTP API wherever one exists (F4 checkout and the payout facts belong to
 * Backend A / Finance, so the order is submitted and the payment and payout facts are applied through the service, as
 * their messages will be). Every feature Backend B owns is crossed on the way: F5 engine, F6 delivery, F7 drafts with
 * real FFmpeg, F9 dispute and replacement, F10 ops console, refunds, notices and the events for Backend A.
 *
 * <p>Job 1: paid → creator A invited → accepts → shipped → received → video → revision → second video → rejected →
 * dispute (A states her side) → ops replaces A → ops searches and offers creator B → brand approves → B accepts →
 * reshipped → received → video → approved → rated → master downloaded → ad code pasted → code revealed → ad rights
 * extended and paid → payout held → released → paid → closed → licence ending soon → ended → code removed.
 * Job 2 (same order): creator A declines → the 10-day window runs out → the refund is asked for → approved.
 */
@IntegrationTest
@AutoConfigureMockMvc
class CompleteWorkflowTest {

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired OrderSubmissionService orders;
    @Autowired JobTransitionService engine;
    @Autowired DraftWorker worker;
    @Autowired DeadlineWorker timers;
    @Autowired OpsOverviewService overview;
    @Autowired com.loofie.core.adrights.app.AdRightsService adRights;
    @Autowired com.loofie.core.adrights.app.AdRightsSweep adRightsSweep;
    @Autowired com.loofie.core.address.app.AddressSweep addressSweep;
    @Autowired MutableClock clock;

    final UUID brandOrg = Ids.newId();
    final String[] admin = {"BRAND_ADMIN", UUID.randomUUID().toString(), brandOrg.toString()};
    final String[] member = {"BRAND_MEMBER", UUID.randomUUID().toString(), brandOrg.toString()};
    final String[] ops = {"OPS", UUID.randomUUID().toString(), null};
    final String[] lead = {"OPS_LEAD", UUID.randomUUID().toString(), null};
    final String[] otherLead = {"OPS_LEAD", UUID.randomUUID().toString(), null};
    final String city = "Flow" + UUID.randomUUID().toString().substring(0, 6);
    static final Map<String, Object> ADDRESS_A = Map.of("recipientName", "Asha Rao", "phone", "98765 43210",
            "line1", "12, 4th Cross, Koramangala", "city", "Bengaluru", "state", "KA", "pincode", "560034");
    static final Map<String, Object> ADDRESS_B = Map.of("recipientName", "Bina Kulkarni", "phone", "+91 91234 56780",
            "line1", "Flat 3B, Baner Road", "line2", "Near the bus depot", "city", "Pune", "state", "MH",
            "pincode", "411045");

    @BeforeEach
    void freshClock() {
        clock.set(Instant.parse("2026-11-23T05:00:00Z"));
        assertThat(worker.toolsProblem()).as("ffmpeg, ffprobe and the font must be installed").isNull();
    }

    @Test
    void oneOrderFromPaymentToClosingThroughEveryFeature() throws Exception {
        UUID creatorA = bookableCreator(4000);
        UUID creatorB = bookableCreator(3500);
        String[] asA = {"CREATOR", creatorA.toString(), null};
        String[] asB = {"CREATOR", creatorB.toString(), null};

        // ---- F4 handover (Backend A's checkout): an order of two jobs at Rs 7,500 each (the Rs 15,000 minimum), then the payment fact.
        List<UUID> jobIds = orders.submit(brandOrg, Actor.brandAdmin(UUID.fromString(admin[1]), brandOrg),
                List.of(new Pick(false, 7_500_00L, false), new Pick(false, 7_500_00L, false))).jobIds();
        UUID job = jobIds.get(0);
        UUID job2 = jobIds.get(1);
        for (UUID id : jobIds) {
            engine.transition(id, JobAction.PAYMENT_CONFIRMED, Actor.system(), null);
        }
        assertThat(status(job)).isEqualTo("PAID");
        // The brief copy (F7 D1, from Backend A's brief): the usual checklist, and 60 days of ad rights (F13).
        body(put("/api/core/ops/jobs/{id}/brief", job), ops, Map.of("checklist", List.of(
                Map.of("key", "hook", "label", "Strong hook in the first 3 seconds"),
                Map.of("key", "product", "label", "The product is shown clearly"),
                Map.of("key", "key_points", "label", "Says the key points from the brief"),
                Map.of("key", "cta", "label", "Ends with the call to action or code"),
                Map.of("key", "disclosure", "label", "The paid partnership is disclosed")),
                "minSeconds", 15, "maxSeconds", 90, "adRightsDays", 60, "reason", "from the signed brief"), 200);

        // ---- F5 invitation: ops invites A, she is told and accepts.
        move(job, ops, Map.of("action", "INVITE", "creatorId", creatorA.toString(), "reason", "best fit"));
        assertThat(inbox(asA)).contains("JOB_INVITED");
        // G-X1: A confirms where the product goes, with consent naming the brand, before she can accept.
        assertThat(send(post("/api/core/jobs/{id}/transitions", job), asA, Map.of("action", "ACCEPT")).getStatus())
                .as("no address yet").isEqualTo(422);
        assertThat(send(put("/api/core/creator/jobs/{id}/delivery-address", job), asA,
                Map.of("address", ADDRESS_A, "consent", false)).getStatus()).as("consent is required").isEqualTo(422);
        JsonNode given = body(put("/api/core/creator/jobs/{id}/delivery-address", job), asA,
                Map.of("address", ADDRESS_A, "saveForNext", true, "consent", true), 200);
        assertThat(given.get("consentText").asString()).contains("will see this address to ship the product");
        move(job, asA, Map.of("action", "ACCEPT"));
        assertThat(status(job)).isEqualTo("CREATOR_ACCEPTED");
        JsonNode screen = body(get("/api/core/jobs/{id}/delivery", job), member, null, 200);
        assertThat(screen.get("deliveryTo").get("pincode").asString()).isEqualTo("560034");
        assertThat(screen.toString()).as("the delivery screen is masked").doesNotContain("Koramangala");
        assertThat(body(post("/api/core/brand/jobs/{id}/delivery-address/reveal", job), member, null, 200)
                .get("address").get("line1").asString()).as("for the label, audited").contains("Koramangala");

        // ---- F6 delivery: the brand ships, A uploads a receipt photo and confirms; production starts.
        move(job, admin, Map.of("action", "MARK_SHIPPED", "courierCode", "DELHIVERY",
                "trackingNumber", JobFixtures.trackingNumber()));
        assertThat(inbox(asA)).contains("PRODUCT_SHIPPED");
        assertThat(send(post("/api/core/brand/jobs/{id}/delivery-address/reveal", job), member, null).getStatus())
                .as("shipped: masked again").isEqualTo(422);
        move(job, asA, Map.of("action", "CONFIRM_RECEIVED", "photoRef", photo(job, asA)));
        assertThat(status(job)).isEqualTo("IN_PRODUCTION");
        assertThat(brandInbox()).contains("PRODUCTION_STARTED");

        // ---- F7 first video: uploaded, checked by real FFmpeg, previewed; the brand asks for the free revision.
        submitVideo(job, asA);
        assertThat(status(job)).isEqualTo("IN_REVIEW");
        JsonNode view = body(get("/api/core/brand/jobs/{id}/draft", job), member, null, 200);
        assertThat(view.get("previewUrl").isNull()).isFalse();
        UUID first = UUID.fromString(view.get("current").get("id").asString());
        body(post("/api/core/brand/jobs/{id}/draft/review", job), member, review(first, "REVISION",
                Map.of("cta", "Say the code clearly"), null), 200);
        assertThat(status(job)).isEqualTo("REVISION_REQUESTED");
        assertThat(inbox(asA)).contains("DRAFT_REVISION_REQUESTED");

        // Second video; the brand admin rejects it: a dispute opens and ops is told.
        submitVideo(job, asA);
        UUID second = currentDraft(job);
        body(post("/api/core/brand/jobs/{id}/draft/review", job), admin, review(second, "REJECT",
                Map.of("product", "Wrong shade shown"), "The product shown is not the one we sent"), 200);
        assertThat(status(job)).isEqualTo("DISPUTED");

        // ---- F9 dispute: A states her side, ops reads both sides, logs time, and replaces her.
        assertThat(send(post("/api/core/creator/jobs/{id}/dispute-statement", job), asA,
                Map.of("statement", "The brand sent this shade; the receipt photo shows the box.")).getStatus())
                .isEqualTo(201);
        JsonNode dispute = body(get("/api/core/ops/jobs/{id}/dispute", job), ops, null, 200);
        assertThat(dispute.get("statements")).hasSize(1);
        assertThat(dispute.get("reviewDueAt").isNull()).isFalse();
        body(get("/api/core/ops/jobs/{id}/drafts", job), ops, null, 200);
        assertThat(send(post("/api/core/ops/time"), ops, Map.of("jobId", job.toString(), "minutes", 40,
                "activity", "DISPUTE", "note", "watched both videos")).getStatus()).isEqualTo(201);
        move(job, ops, Map.of("action", "RESOLVE_REPLACE", "reasonCode", "OTHER", "reason", "shade mismatch, redo"));
        assertThat(status(job)).isEqualTo("REPLACEMENT_NEEDED");
        assertThat(inbox(asA)).contains("DISPUTE_RESOLVED_REPLACED");
        assertThat(brandInbox()).contains("REPLACEMENT_STARTED");

        // ---- F10 search + F9 swap: ops finds B (A is excluded from her own job), offers her; the admin approves.
        JsonNode found = body(get("/api/core/ops/creators?city=" + city), ops, null, 200);
        assertThat(found.get("items")).hasSize(2);
        assertThat(send(post("/api/core/ops/jobs/{id}/swap-offers", job), ops,
                Map.of("creatorId", creatorA.toString(), "note", "same creator again")).getStatus())
                .as("not the creator who just left").isEqualTo(422);
        assertThat(send(post("/api/core/ops/jobs/{id}/swap-offers", job), ops,
                Map.of("creatorId", creatorB.toString(), "note", "similar look, lower rate")).getStatus())
                .isEqualTo(201);
        JsonNode offer = body(get("/api/core/brand/jobs/{id}/swap-offer", job), member, null, 200);
        assertThat(offer.get("creator").get("creatorId").asString()).isEqualTo(creatorB.toString());
        body(post("/api/core/brand/jobs/{id}/swap-offer/approve", job), admin, null, 200);
        assertThat(status(job)).isEqualTo("CREATOR_INVITED");
        assertThat(inbox(asB)).contains("JOB_INVITED");

        // B takes it from the start: accept, a fresh shipment, receipt, video, approval.
        assertThat(jdbc.sql("SELECT wiped_at IS NOT NULL FROM job_delivery_addresses WHERE job_id = ? AND creator_id = ?")
                .params(job, creatorA).query(Boolean.class).single()).as("A left: her address went with her").isTrue();
        body(put("/api/core/creator/jobs/{id}/delivery-address", job), asB,
                Map.of("address", ADDRESS_B, "consent", true), 200);
        move(job, asB, Map.of("action", "ACCEPT"));
        assertThat(body(post("/api/core/brand/jobs/{id}/delivery-address/reveal", job), admin, null, 200)
                .get("address").get("line1").asString()).contains("Baner");
        move(job, admin, Map.of("action", "MARK_SHIPPED", "courierCode", "DELHIVERY",
                "trackingNumber", JobFixtures.trackingNumber()));
        move(job, asB, Map.of("action", "CONFIRM_RECEIVED", "photoRef", photo(job, asB)));
        assertThat(jdbc.sql("SELECT wipe_after FROM job_delivery_addresses WHERE job_id = ? AND creator_id = ?")
                .params(job, creatorB).query(java.time.OffsetDateTime.class).single().toInstant())
                .as("G-X1: kept 30 days after receipt").isEqualTo(clock.instant().plus(Duration.ofDays(30)));
        submitVideo(job, asB);
        UUID third = currentDraft(job);
        body(post("/api/core/brand/jobs/{id}/draft/review", job), admin, review(third, "APPROVE", Map.of(), null), 200);
        assertThat(status(job)).isEqualTo("APPROVED");
        assertThat(inbox(asB)).contains("DRAFT_APPROVED");
        body(post("/api/core/brand/jobs/{id}/draft/rating", job), member, Map.of("stars", 5, "comment", "great"), 200);
        JsonNode master = body(post("/api/core/brand/jobs/{id}/draft/master", job), admin, null, 200);
        assertThat(master.get("url").asString()).contains("drafts/");

        // ---- F13 ad rights: B (whose video was approved) is asked for the partnership ad code and pastes it; the
        // brand reveals it (audited); the admin extends the licence by 30 days and checkout confirms the payment.
        Instant approvedAt = clock.instant();
        assertThat(inbox(asB)).contains("AD_CODE_REQUESTED");
        assertThat(send(put("/api/core/creator/jobs/{id}/ad-rights/code", job), asA, Map.of("code", "PAC-NOTHERS"))
                .getStatus()).as("A's video was not the one approved").isEqualTo(404);
        body(put("/api/core/creator/jobs/{id}/ad-rights/code", job), asB, Map.of("code", "PAC-FLOW-1234"), 200);
        assertThat(brandInbox()).contains("AD_CODE_SAVED");
        assertThat(body(post("/api/core/brand/jobs/{id}/ad-rights/code/reveal", job), member, null, 200)
                .get("code").asString()).isEqualTo("PAC-FLOW-1234");
        JsonNode extension = body(post("/api/core/brand/jobs/{id}/ad-rights/extensions", job)
                .header("Idempotency-Key", UUID.randomUUID().toString()), admin, Map.of("days", 30), 201);
        assertThat(extension.get("creatorSharePaise").asLong()).as("30% of the Rs 7,500 fee").isEqualTo(225_000L);
        adRights.extensionPaid(Actor.system(), UUID.fromString(extension.get("id").asString())); // checkout's fact
        JsonNode licence = body(get("/api/core/creator/jobs/{id}/ad-rights", job), asB, null, 200);
        Instant licenceEnd = approvedAt.plus(Duration.ofDays(90));
        assertThat(Instant.parse(licence.get("endsAt").asString())).isEqualTo(licenceEnd);
        assertThat(licence.get("periods")).hasSize(2);
        assertThat(inbox(asB)).contains("AD_RIGHTS_EXTENDED");
        assertThat(jdbc.sql("SELECT delete_after FROM job_drafts WHERE id = ?").param(third)
                .query(java.time.OffsetDateTime.class).single().toInstant())
                .as("F7 D9: the video is kept for the longer licence + 30 days")
                .isEqualTo(licenceEnd.plus(Duration.ofDays(30)));

        // ---- F10 payout hold: ops holds, the payout cannot be queued, another lead releases, then it is paid.
        assertThat(send(post("/api/core/ops/jobs/{id}/payout-hold", job), lead,
                Map.of("reason", "brand asked about usage rights")).getStatus()).isEqualTo(201);
        try {
            engine.transition(job, JobAction.PAYOUT_QUEUED, Actor.system(), null);
            throw new AssertionError("a held payout was queued");
        } catch (TransitionGuardException expected) {
            assertThat(expected.getMessage()).contains("on hold");
        }
        assertThat(send(post("/api/core/ops/jobs/{id}/payout-hold/release", job), lead,
                Map.of("reason", "rights confirmed")).getStatus()).as("not the one who placed it").isEqualTo(403);
        body(post("/api/core/ops/jobs/{id}/payout-hold/release", job), otherLead, Map.of("reason", "rights confirmed"),
                200);
        engine.transition(job, JobAction.PAYOUT_QUEUED, Actor.system(), null);
        engine.transition(job, JobAction.PAYOUT_COMPLETED, Actor.system(), null);
        assertThat(status(job)).isEqualTo("CLOSED");

        // ---- The record: the ops timeline tells the whole story in order.
        JsonNode detail = body(get("/api/core/ops/jobs/{id}", job), ops, null, 200);
        List<String> actions = new ArrayList<>();
        detail.get("timeline").forEach(e -> actions.add(e.get("action").asString()));
        assertThat(actions).containsSubsequence("SUBMIT_ORDER", "PAYMENT_CONFIRMED", "INVITE", "ACCEPT", "MARK_SHIPPED",
                "CONFIRM_RECEIVED", "START_PRODUCTION", "SUBMIT_DRAFT", "PREVIEW_READY", "REQUEST_REVISION", "RESUBMIT",
                "PREVIEW_READY", "REJECT", "RESOLVE_REPLACE", "APPROVE_SWAP", "ACCEPT", "MARK_SHIPPED",
                "CONFIRM_RECEIVED", "SUBMIT_DRAFT", "PREVIEW_READY", "APPROVE", "PAYOUT_QUEUED", "PAYOUT_COMPLETED",
                "CLOSE");
        assertThat(detail.get("assignments")).hasSize(2);

        // ---- What Backend A will receive: state changes, an outcome for each creator, the rating (stars only).
        List<String> events = jdbc.sql("SELECT event_type FROM outbox WHERE message_key = ? ORDER BY created_at, id")
                .param(job.toString()).query(String.class).list();
        assertThat(events).contains("JobStateChanged", "JobRating");
        assertThat(events.stream().filter("JobOutcome"::equals).count()).as("A replaced, B closed").isEqualTo(2);
        assertThat(jdbc.sql("SELECT envelope::text FROM outbox WHERE message_key = ? AND event_type = 'JobRating'")
                .param(job.toString()).query(String.class).single()).doesNotContain("great");

        // ---- Job 2: A declines, the 10-day promise runs out, the system asks for a full refund, a lead approves.
        move(job2, ops, Map.of("action", "INVITE", "creatorId", creatorA.toString(), "reason", "second slot"));
        move(job2, asA, Map.of("action", "DECLINE"));
        assertThat(status(job2)).isEqualTo("DECLINED");
        jdbc.sql("UPDATE jobs SET replacement_due_at = ? WHERE id = ?")
                .params(java.time.OffsetDateTime.ofInstant(clock.instant().minusSeconds(60), java.time.ZoneOffset.UTC),
                        job2).update();
        timers.runOnce();
        JsonNode requests = body(get("/api/core/ops/refund-requests"), lead, null, 200);
        String requestId = null;
        for (JsonNode r : requests) {
            if (r.get("jobId").asString().equals(job2.toString())) {
                requestId = r.get("id").asString();
                assertThat(r.get("refundCase").asString()).isEqualTo("FULL");
            }
        }
        assertThat(requestId).as("the timer asked for the refund").isNotNull();
        // Money moves: the endpoint requires an Idempotency-Key (a retried click never approves twice).
        body(post("/api/core/ops/refund-requests/{id}/approve", requestId).header("Idempotency-Key",
                UUID.randomUUID().toString()), lead, Map.of(), 200);
        assertThat(status(job2)).isEqualTo("REFUNDED");
        assertThat(brandInbox()).contains("REFUND_APPROVED");

        // ---- F10 overview and margin report see it all.
        JsonNode home = json.readTree(json.writeValueAsString(overview.refresh()));
        assertThat(home.get("jobs").get("byStatus").get("CLOSED").asLong()).isPositive();
        JsonNode report = body(get("/api/core/ops/time/report?from=" + clock.instant().minus(Duration.ofDays(1))
                + "&to=" + clock.instant().plus(Duration.ofDays(1))), lead, null, 200);
        boolean reported = false;
        for (JsonNode line : report) {
            if (line.get("jobId").asString().equals(job.toString())) {
                reported = line.get("minutes").asLong() == 40;
            }
        }
        assertThat(reported).as("the 40 ops minutes are on the margin report").isTrue();

        // ---- F13 reminders, after the job closed: 7 days before the end both sides are told; at the end the brand is told
        // to stop new ads and the code can no longer be revealed; 30 days later the code is removed.
        clock.set(licenceEnd.minus(Duration.ofDays(7)).plusSeconds(1));
        sweepAdRights();
        assertThat(brandInbox()).contains("AD_RIGHTS_EXPIRING");
        assertThat(inbox(asB)).contains("AD_RIGHTS_EXPIRING");
        clock.set(licenceEnd);
        sweepAdRights();
        assertThat(brandInbox()).contains("AD_RIGHTS_ENDED");
        assertThat(send(post("/api/core/brand/jobs/{id}/ad-rights/code/reveal", job), member, null).getStatus())
                .isEqualTo(422);
        clock.set(licenceEnd.plus(Duration.ofDays(30)));
        sweepAdRights();
        assertThat(body(get("/api/core/brand/jobs/{id}/ad-rights", job), member, null, 200).get("codeRemoved")
                .asBoolean()).isTrue();
        assertThat(body(get("/api/core/creator/ad-rights"), asB, null, 200).get("items").get(0).get("status")
                .asString()).isEqualTo("ENDED");

        // ---- G-X1: well past 30 days after receipt the sweep wipes B's copy; no address ever left its table.
        while (addressSweep.runOnce() > 0) {
            // other tests' copies may come first
        }
        assertThat(jdbc.sql("SELECT wiped_at IS NOT NULL FROM job_delivery_addresses WHERE job_id = ? AND creator_id = ?")
                .params(job, creatorB).query(Boolean.class).single()).isTrue();
        for (String table : List.of("notifications", "outbox", "job_events", "audit_log", "job_delivery_addresses")) {
            assertThat(jdbc.sql("SELECT count(*) FROM " + table + " t WHERE t::text ~ 'Koramangala|Baner Road|9876543210|9123456780'")
                    .query(Long.class).single()).as("no address or phone in " + table).isZero();
        }
        assertThat(body(get("/api/core/creator/address"), asA, null, 200).get("line1").asString())
                .as("A's saved address for next time").contains("Koramangala");
    }

    // ------------------------------------------------------------------ helpers

    private void sweepAdRights() {
        for (int i = 0; i < 100 && adRightsSweep.runOnce().didWork(); i++) {
            // until nothing is due (other tests' licences may come first)
        }
    }

    private void submitVideo(UUID job, String[] creator) throws Exception {
        byte[] video = SampleVideos.good();
        JsonNode t = body(post("/api/core/creator/jobs/{id}/drafts/upload", job), creator,
                Map.of("contentType", "video/mp4", "sizeBytes", video.length), 200).get("ticket");
        assertThat(mvc.perform(put(URI.create(t.get("url").asString())).header("Content-Type", "video/mp4")
                .content(video)).andReturn().getResponse().getStatus()).isEqualTo(200);
        body(post("/api/core/creator/jobs/{id}/drafts", job), creator, Map.of("key", t.get("key").asString()), 202);
        for (int i = 0; i < 30 && !"IN_REVIEW".equals(status(job)); i++) {
            worker.runOnce(); // other tests' leftovers may come first
        }
        assertThat(status(job)).as("the video passed the checks").isEqualTo("IN_REVIEW");
    }

    private String photo(UUID job, String[] who) throws Exception {
        JsonNode t = body(post("/api/core/jobs/{id}/uploads", job), who,
                Map.of("purpose", "RECEIPT_PHOTO", "contentType", "image/jpeg", "sizeBytes", 2048), 200);
        assertThat(mvc.perform(put(URI.create(t.get("url").asString())).header("Content-Type", "image/jpeg")
                .content(new byte[2048])).andReturn().getResponse().getStatus()).isEqualTo(200);
        return t.get("key").asString();
    }

    private UUID currentDraft(UUID job) {
        return jdbc.sql("SELECT id FROM job_drafts WHERE job_id = ? AND status = 'READY' ORDER BY attempt DESC LIMIT 1")
                .param(job).query(UUID.class).single();
    }

    private static Map<String, Object> review(UUID draftId, String decision, Map<String, String> no, String note) {
        List<Map<String, Object>> answers = new ArrayList<>();
        for (String key : List.of("hook", "product", "key_points", "cta", "disclosure")) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("key", key);
            a.put("ok", !no.containsKey(key));
            if (no.containsKey(key)) {
                a.put("note", no.get(key));
            }
            answers.add(a);
        }
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("draftId", draftId.toString());
        b.put("decision", decision);
        b.put("answers", answers);
        if (note != null) {
            b.put("note", note);
        }
        return b;
    }

    private void move(UUID job, String[] who, Map<String, Object> body) throws Exception {
        MockHttpServletResponse r = send(post("/api/core/jobs/{id}/transitions", job), who, body);
        assertThat(r.getStatus()).as(body.get("action") + ": " + r.getContentAsString()).isEqualTo(200);
    }

    private String status(UUID job) {
        return jdbc.sql("SELECT status FROM jobs WHERE id = ?").param(job).query(String.class).single();
    }

    private List<String> inbox(String[] who) throws Exception {
        List<String> kinds = new ArrayList<>();
        JsonNode page = body(get("/api/core/notifications"), who, null, 200);
        (page.has("items") ? page.get("items") : page).forEach(n -> kinds.add(n.get("kind").asString()));
        return kinds;
    }

    private List<String> brandInbox() throws Exception {
        return inbox(member);
    }

    private UUID bookableCreator(int rate) {
        UUID id = Ids.newId();
        jdbc.sql("""
                INSERT INTO users (id, account_type, status, phone, phone_verified_at, adult_confirmed_at,
                                   onboarding_completed, created_at, updated_at)
                VALUES (:id, 'CREATOR', 'ACTIVE', :phone, now(), now(), true, now(), now())""")
                .param("id", id).param("phone", "+9192" + String.format("%08d", Math.floorMod(id.hashCode(), 100_000_000)))
                .update();
        jdbc.sql("""
                INSERT INTO creator_profiles (user_id, display_name, city, state, languages, categories, formats,
                    rate_per_reel_rupees, partnership_ads, turnaround_days, sample_links, instagram_handle,
                    marketplace_status, review_status, completed_at, created_at, updated_at)
                VALUES (:id, 'Flow Creator', :city, 'MH', :langs, :cats, :formats, :rate, true, 5, :links, :handle,
                        'LISTED', 'APPROVED', now(), now(), now())""")
                .param("id", id).param("city", city).param("langs", new String[] {"Hindi"})
                .param("cats", new String[] {"beauty_skincare"}).param("formats", new String[] {"REEL"})
                .param("rate", rate).param("links", new String[] {"https://www.instagram.com/reel/x/"})
                .param("handle", "flow." + id.toString().substring(0, 8)).update();
        return id;
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder b, String[] who, Object body) throws Exception {
        b.header("X-Dev-Role", who[0]).header("X-Dev-User-Id", who[1]);
        if (who[2] != null) {
            b.header("X-Dev-Org-Id", who[2]);
        }
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletRequestBuilder b, String[] who, Object body, int expected) throws Exception {
        MockHttpServletResponse r = send(b, who, body);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(expected);
        return json.readTree(r.getContentAsString());
    }
}
