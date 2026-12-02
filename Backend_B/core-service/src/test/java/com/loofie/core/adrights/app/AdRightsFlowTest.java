package com.loofie.core.adrights.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.time.Instant;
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
import org.springframework.transaction.support.TransactionTemplate;

import com.loofie.core.common.Ids;
import com.loofie.core.draft.app.OpsDraftService;
import com.loofie.core.draft.domain.Brief;
import com.loofie.core.job.app.JobTransitionService;
import com.loofie.core.job.app.SwapOfferService;
import com.loofie.core.job.domain.Actor;
import com.loofie.core.job.domain.JobAction;
import com.loofie.core.job.domain.JobExceptions.ActorNotAllowedException;
import com.loofie.core.job.domain.JobExceptions.JobNotFoundException;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;
import com.loofie.core.job.domain.JobStatus;
import com.loofie.core.ops.app.OpsOverviewService;
import com.loofie.core.support.IntegrationTest;
import com.loofie.core.support.JobFixtures;
import com.loofie.core.support.JobFixtures.Seeded;
import com.loofie.core.support.MutableClock;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** F13 partnership ad code and ad rights, with G-C9 (creator's licence view) and the rights side of G-B10. */
@IntegrationTest
@AutoConfigureMockMvc
class AdRightsFlowTest {

    static final Instant T0 = Instant.parse("2026-12-01T06:00:00Z"); // a Tuesday

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired JobFixtures fixtures;
    @Autowired JobTransitionService engine;
    @Autowired OpsDraftService opsDrafts;
    @Autowired AdRightsService rights;
    @Autowired AdRightsSweep sweep;
    @Autowired AdRightsErasure erasure;
    @Autowired SwapOfferService swaps;
    @Autowired OpsOverviewService overview;
    @Autowired TransactionTemplate tx;
    @Autowired MutableClock clock;

    final Actor ops = Actor.ops(UUID.randomUUID());

    @BeforeEach
    void freshClock() {
        clock.set(T0);
    }

    // ------------------------------------------------------------------ the licence starts on approval

    @Test
    void everyApprovalPathStartsTheLicenceOnceAndOnlyWhenTheBriefSoldAdRights() {
        Seeded byBrand = approvedWithRights(60);

        Seeded auto = fixtures.jobIn(JobStatus.IN_REVIEW);
        brief(auto, 30);
        fixtures.setDeadline(auto.jobId(), "review_due_at", T0.minusSeconds(1));
        engine.transition(auto.jobId(), JobAction.AUTO_APPROVE, Actor.system(), null);

        Seeded resolved = fixtures.jobIn(JobStatus.DISPUTED);
        brief(resolved, 90);
        engine.transition(resolved.jobId(), JobAction.RESOLVE_APPROVE, ops, "video meets the checklist");

        Seeded noRights = fixtures.jobIn(JobStatus.IN_REVIEW);
        brief(noRights, null);
        engine.transition(noRights.jobId(), JobAction.APPROVE, admin(noRights), null);
        Seeded noBrief = fixtures.jobIn(JobStatus.IN_REVIEW);
        engine.transition(noBrief.jobId(), JobAction.APPROVE, admin(noBrief), null);

        assertThat(endsAt(byBrand)).isEqualTo(T0.plus(Duration.ofDays(60)));
        assertThat(endsAt(auto)).isEqualTo(T0.plus(Duration.ofDays(30)));
        assertThat(endsAt(resolved)).isEqualTo(T0.plus(Duration.ofDays(90)));
        assertThat(rows(noRights)).as("brief without ad rights: no code asked").isZero();
        assertThat(rows(noBrief)).as("no brief at all").isZero();

        AdRightsViews.CreatorLicence l = rights.creatorView(creator(byBrand), byBrand.jobId());
        assertThat(l.status()).isEqualTo(AdRightsViews.Status.RUNNING);
        assertThat(l.codeSaved()).isFalse();
        // Approved Tuesday 11:30 IST: 2 working days -> end of Thursday India time.
        assertThat(l.codeDueAt()).isEqualTo(Instant.parse("2026-12-03T18:30:00Z"));
        assertThat(l.periods()).singleElement().satisfies(p -> {
            assertThat(p.source()).isEqualTo("ORIGINAL");
            assertThat(p.days()).isEqualTo(60);
        });
        assertThat(notices(byBrand, "AD_CODE_REQUESTED", "CREATOR")).isEqualTo(1);

        // Approval called again (a retry): nothing changes, nobody is told twice.
        tx.executeWithoutResult(s -> rights.startOnApproval(byBrand.jobId(), null, 30, T0.plusSeconds(60)));
        assertThat(endsAt(byBrand)).isEqualTo(T0.plus(Duration.ofDays(60)));
        assertThat(notices(byBrand, "AD_CODE_REQUESTED", "CREATOR")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ the code

    @Test
    void onlyTheCreatorPastesTheCodeAndEveryBrandRevealIsRecorded() throws Exception {
        Seeded job = approvedWithRights(60);
        Actor admin = admin(job);
        Actor member = Actor.brandMember(UUID.randomUUID(), job.brandOrgId());

        assertThatThrownBy(() -> rights.reveal(admin, job.jobId())).hasMessageContaining("not pasted the code yet");
        assertThatThrownBy(() -> rights.saveCode(Actor.creator(UUID.randomUUID()), job.jobId(), "PAC-123456"))
                .as("another creator").isInstanceOf(JobNotFoundException.class);
        assertThatThrownBy(() -> rights.saveCode(creator(job), job.jobId(), "my code")).hasMessageContaining("no spaces");
        assertThat(status(as(put("/api/core/creator/jobs/{id}/ad-rights/code", job.jobId()), creator(job)),
                Map.of("code", "abc"))).isEqualTo(422);

        JsonNode saved = body(as(put("/api/core/creator/jobs/{id}/ad-rights/code", job.jobId()), creator(job)),
                Map.of("code", " PAC-123456 "), 200);
        assertThat(saved.get("codeSaved").asBoolean()).isTrue();
        assertThat(saved.has("code")).as("the creator's view never echoes the code").isFalse();
        assertThat(notices(job, "AD_CODE_SAVED", "BRAND_ORG")).isEqualTo(1);
        assertThat(audits(job, "AD_CODE_SAVED")).isEqualTo(1);
        assertThat(outbox(job, "AdCodeSaved")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT envelope::text FROM outbox WHERE message_key = ? AND event_type = 'AdCodeSaved'")
                .param(job.jobId().toString()).query(String.class).single()).doesNotContain("PAC-123456");

        rights.saveCode(creator(job), job.jobId(), "PAC-123456"); // same code again: nothing new
        assertThat(audits(job, "AD_CODE_SAVED") + audits(job, "AD_CODE_REPLACED")).isEqualTo(1);
        rights.saveCode(creator(job), job.jobId(), "PAC-654321");
        assertThat(audits(job, "AD_CODE_REPLACED")).isEqualTo(1);

        JsonNode view = body(as(get("/api/core/brand/jobs/{id}/ad-rights", job.jobId()), member), null, 200);
        assertThat(view.get("codeSaved").asBoolean()).isTrue();
        assertThat(view.toString()).doesNotContain("PAC-654321");
        assertThat(body(as(post("/api/core/brand/jobs/{id}/ad-rights/code/reveal", job.jobId()), member), null, 200)
                .get("code").asString()).isEqualTo("PAC-654321");
        rights.reveal(admin, job.jobId());
        assertThat(audits(job, "AD_CODE_REVEALED")).as("each reveal").isEqualTo(2);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE details::text LIKE '%PAC-%'").query(Long.class)
                .single()).as("the code is never in the audit log").isZero();

        assertThat(status(as(get("/api/core/brand/jobs/{id}/ad-rights", job.jobId()),
                Actor.brandAdmin(UUID.randomUUID(), Ids.newId())), null)).as("another brand").isEqualTo(404);
        assertThat(status(as(post("/api/core/brand/jobs/{id}/ad-rights/code/reveal", job.jobId()), creator(job)),
                null)).isEqualTo(403);
    }

    @Test
    void opsEntersACodeTheCreatorSentAnotherWayWithAReason() {
        Seeded job = approvedWithRights(30);
        assertThatThrownBy(() -> rights.opsSetCode(ops, job.jobId(), "PAC-777777", "wa")).hasMessageContaining("reason");
        assertThatThrownBy(() -> rights.opsSetCode(admin(job), job.jobId(), "PAC-777777", "from WhatsApp"))
                .isInstanceOf(ActorNotAllowedException.class);
        AdRightsViews.OpsRights v = rights.opsSetCode(ops, job.jobId(), "PAC-777777", "creator sent it on WhatsApp");
        assertThat(v.codeSaved()).isTrue();
        assertThat(v.codeSavedRole()).isEqualTo("OPS");
        assertThat(audits(job, "AD_CODE_SET_BY_OPS")).isEqualTo(1);
        assertThat(rights.reveal(admin(job), job.jobId()).code()).isEqualTo("PAC-777777");
    }

    // ------------------------------------------------------------------ reminders

    @Test
    void theSweepChasesTheCodeWarnsBeforeTheEndClosesTheLicenceAndThenRemovesTheCode() {
        Seeded late = approvedWithRights(30);
        Seeded onTime = approvedWithRights(30);
        rights.saveCode(creator(onTime), onTime.jobId(), "PAC-ONTIME1");

        clock.set(Instant.parse("2026-12-03T18:30:01Z")); // just after the code was due
        sweepAll();
        sweepAll();
        assertThat(notices(late, "AD_CODE_OVERDUE", "CREATOR")).as("once, across runs").isEqualTo(1);
        assertThat(notices(late, "AD_CODE_MISSING", "OPS")).isEqualTo(1);
        assertThat(notices(onTime, "AD_CODE_OVERDUE", "CREATOR")).isZero();
        assertThat(rights.missingCodes(ops, null, 100).items()).extracting(AdRightsViews.MissingCode::jobId)
                .contains(late.jobId()).doesNotContain(onTime.jobId());
        assertThat(overview.refresh().queues().adCodesOverdue()).isGreaterThanOrEqualTo(1);

        clock.set(T0.plus(Duration.ofDays(23)).plusSeconds(1)); // 7 days before the end
        sweepAll();
        assertThat(notices(onTime, "AD_RIGHTS_EXPIRING", "BRAND_ORG")).isEqualTo(1);
        assertThat(notices(onTime, "AD_RIGHTS_EXPIRING", "CREATOR")).as("both sides").isEqualTo(1);

        Actor admin = admin(onTime);
        rights.requestExtension(admin, onTime.jobId(), 30); // never paid

        clock.set(T0.plus(Duration.ofDays(30)));
        sweepAll();
        sweepAll();
        assertThat(notices(onTime, "AD_RIGHTS_ENDED", "BRAND_ORG")).isEqualTo(1);
        assertThat(notices(onTime, "AD_RIGHTS_ENDED", "CREATOR")).isEqualTo(1);
        assertThat(notices(onTime, "AD_RIGHTS_EXPIRING", "BRAND_ORG")).as("no late warning").isEqualTo(1);
        assertThat(jdbc.sql("SELECT status FROM ad_rights_extensions WHERE job_id = ?").param(onTime.jobId())
                .query(String.class).single()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> rights.reveal(admin, onTime.jobId())).hasMessageContaining("no longer available");
        assertThatThrownBy(() -> rights.saveCode(creator(late), late.jobId(), "PAC-TOOLATE"))
                .hasMessageContaining("ended");
        assertThatThrownBy(() -> rights.requestExtension(admin, onTime.jobId(), 30)).hasMessageContaining("ended");
        assertThat(rights.creatorView(creator(onTime), onTime.jobId()).status()).isEqualTo(AdRightsViews.Status.ENDED);
        assertThat(code(onTime)).as("kept 30 more days").isEqualTo("PAC-ONTIME1");

        clock.set(T0.plus(Duration.ofDays(60)));
        sweepAll();
        assertThat(code(onTime)).isNull();
        assertThat(rights.brandView(admin, onTime.jobId()).codeRemoved()).isTrue();
    }

    // ------------------------------------------------------------------ G-B10 extensions (rights side)

    @Test
    void theAdminAsksForMoreDaysCheckoutConfirmsPaymentAndTheLicenceGrows() throws Exception {
        Seeded job = approvedWithRights(60);
        Actor admin = admin(job);

        AdRightsViews.BrandRights before = rights.brandView(admin, job.jobId());
        assertThat(before.canExtend()).isTrue();
        assertThat(before.extensionQuote()).extracting(AdRightsViews.ExtensionView::creatorSharePaise)
                .containsExactly(150_000L, 300_000L, 450_000L); // 30% of Rs 5,000 per 30 days
        assertThat(before.extensionQuote()).extracting(AdRightsViews.ExtensionView::loofieFeePaise)
                .containsExactly(22_500L, 45_000L, 67_500L);

        assertThat(status(as(post("/api/core/brand/jobs/{id}/ad-rights/extensions", job.jobId()), admin),
                Map.of("days", 30))).as("money: Idempotency-Key required").isEqualTo(428);
        assertThat(status(as(post("/api/core/brand/jobs/{id}/ad-rights/extensions", job.jobId())
                .header("Idempotency-Key", "k-" + UUID.randomUUID()),
                Actor.brandMember(UUID.randomUUID(), job.brandOrgId())), Map.of("days", 30))).isEqualTo(403);
        assertThatThrownBy(() -> rights.requestExtension(admin, job.jobId(), 45)).hasMessageContaining("30, 60 or 90");

        String key = "k-" + UUID.randomUUID();
        MockHttpServletResponse first = call(as(post("/api/core/brand/jobs/{id}/ad-rights/extensions", job.jobId())
                .header("Idempotency-Key", key), admin), Map.of("days", 30));
        assertThat(first.getStatus()).isEqualTo(201);
        MockHttpServletResponse retry = call(as(post("/api/core/brand/jobs/{id}/ad-rights/extensions", job.jobId())
                .header("Idempotency-Key", key), admin), Map.of("days", 30));
        assertThat(retry.getHeader("Idempotent-Replayed")).isEqualTo("true");
        UUID extensionId = UUID.fromString(json.readTree(first.getContentAsString()).get("id").asString());
        assertThat(json.readTree(retry.getContentAsString()).get("id").asString()).isEqualTo(extensionId.toString());
        assertThat(notices(job, "AD_RIGHTS_EXTENSION_REQUESTED", "OPS")).isEqualTo(1);
        assertThatThrownBy(() -> rights.requestExtension(admin, job.jobId(), 60)).hasMessageContaining("already waiting");
        assertThat(rights.brandView(admin, job.jobId()).canExtend()).isFalse();

        assertThatThrownBy(() -> rights.extensionPaid(ops, extensionId)).isInstanceOf(ActorNotAllowedException.class);
        clock.set(T0.plus(Duration.ofDays(55))); // after the "ends in 7 days" notice
        sweepAll();
        assertThat(notices(job, "AD_RIGHTS_EXPIRING", "BRAND_ORG")).isEqualTo(1);

        AdRightsViews.ExtensionView paid = rights.extensionPaid(Actor.system(), extensionId);
        assertThat(paid.status()).isEqualTo("PAID");
        assertThat(rights.extensionPaid(Actor.system(), extensionId).status()).as("a repeated fact").isEqualTo("PAID");
        Instant newEnd = T0.plus(Duration.ofDays(90));
        assertThat(endsAt(job)).as("the new period starts when the old one ends").isEqualTo(newEnd);
        AdRightsViews.CreatorLicence l = rights.creatorView(creator(job), job.jobId());
        assertThat(l.periods()).extracting(AdRightsViews.PeriodView::source).containsExactly("ORIGINAL", "EXTENSION");
        assertThat(l.periods().get(1).creatorSharePaise()).isEqualTo(150_000L);
        assertThat(notices(job, "AD_RIGHTS_EXTENDED", "CREATOR")).isEqualTo(1);
        assertThat(audits(job, "AD_RIGHTS_EXTENDED")).isEqualTo(1);
        assertThat(outbox(job, "AdRightsExtended")).isEqualTo(1);

        clock.set(newEnd.minus(Duration.ofDays(7)).plusSeconds(1));
        sweepAll();
        assertThat(notices(job, "AD_RIGHTS_EXPIRING", "BRAND_ORG")).as("warned again for the new end").isEqualTo(2);

        // Withdrawn requests cannot be paid.
        UUID second = rights.requestExtension(admin, job.jobId(), 90).id();
        rights.withdrawExtension(admin, job.jobId(), second);
        assertThatThrownBy(() -> rights.extensionPaid(Actor.system(), second)).hasMessageContaining("refunded");
        assertThatThrownBy(() -> rights.withdrawExtension(admin, job.jobId(), second)).hasMessageContaining("WITHDRAWN");

        assertThatThrownBy(() -> jdbc.sql("DELETE FROM ad_rights_periods WHERE job_id = ?").param(job.jobId()).update())
                .hasStackTraceContaining("append-only");
    }

    // ------------------------------------------------------------------ account deletion, swaps

    @Test
    void aDeletedCreatorsCodeLastsUntilTheLicenceEndsAndCannotBeExtended() {
        Seeded running = approvedWithRights(60);
        rights.saveCode(creator(running), running.jobId(), "PAC-RUNNING");
        Actor admin = admin(running);
        UUID open = rights.requestExtension(admin, running.jobId(), 30).id();

        tx.executeWithoutResult(s -> erasure.erase(running.creatorId()));

        assertThat(code(running)).as("the brand's licence still runs").isEqualTo("PAC-RUNNING");
        assertThat(jdbc.sql("SELECT status FROM ad_rights_extensions WHERE id = ?").param(open).query(String.class)
                .single()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> rights.requestExtension(admin, running.jobId(), 30)).hasMessageContaining("left Loofie");
        clock.set(T0.plus(Duration.ofDays(60)));
        sweepAll();
        assertThat(code(running)).as("removed at the end, not 30 days later").isNull();
        assertThat(notices(running, "AD_RIGHTS_ENDED", "CREATOR")).as("nobody to tell").isZero();
        assertThat(notices(running, "AD_RIGHTS_ENDED", "BRAND_ORG")).isEqualTo(1);
    }

    @Test
    void aReplacementForAJobWithAdRightsMustDoPartnershipAds() {
        Seeded job = fixtures.jobIn(JobStatus.REPLACEMENT_NEEDED);
        brief(job, 60);
        UUID unwilling = bookableCreator(false);
        assertThatThrownBy(() -> swaps.offer(ops, job.jobId(), unwilling, "next on the shortlist", null))
                .isInstanceOf(TransitionGuardException.class).hasMessageContaining("partnership ads");
        assertThat(swaps.offer(ops, job.jobId(), bookableCreator(true), "next on the shortlist", null).status())
                .isEqualTo("OFFERED");

        Seeded noRights = fixtures.jobIn(JobStatus.REPLACEMENT_NEEDED);
        assertThat(swaps.offer(ops, noRights.jobId(), bookableCreator(false), "no ad rights here", null).status())
                .isEqualTo("OFFERED");
    }

    @Test
    void theCreatorSeesEveryLicenceOnHerVideosAfterTheJobClosed() throws Exception {
        Seeded job = approvedWithRights(60);
        engine.transition(job.jobId(), JobAction.PAYOUT_QUEUED, Actor.system(), null);
        engine.transition(job.jobId(), JobAction.PAYOUT_COMPLETED, Actor.system(), null);
        assertThat(fixtures.status(job.jobId())).isEqualTo("CLOSED");

        JsonNode page = body(as(get("/api/core/creator/ad-rights"), creator(job)), null, 200);
        assertThat(page.get("items")).anySatisfy(i -> {
            assertThat(i.get("jobId").asString()).isEqualTo(job.jobId().toString());
            assertThat(i.get("use").asString()).isEqualTo("PAID_ADS");
            assertThat(i.get("status").asString()).isEqualTo("RUNNING");
        });
        assertThat(body(as(get("/api/core/creator/jobs/{id}/ad-rights", job.jobId()), creator(job)), null, 200)
                .get("canPasteCode").asBoolean()).as("closed job, running licence").isTrue();
        assertThat(status(as(get("/api/core/creator/jobs/{id}/ad-rights", job.jobId()),
                Actor.creator(UUID.randomUUID())), null)).isEqualTo(404);
        assertThat(status(as(get("/api/core/ops/jobs/{id}/ad-rights", job.jobId()), ops), null)).isEqualTo(200);
        assertThat(status(as(get("/api/core/ops/jobs/{id}/ad-rights", job.jobId()), creator(job)), null)).isEqualTo(403);
    }

    // ------------------------------------------------------------------ helpers

    private Seeded approvedWithRights(int days) {
        Seeded job = fixtures.jobIn(JobStatus.IN_REVIEW);
        brief(job, days);
        engine.transition(job.jobId(), JobAction.APPROVE, admin(job), null);
        return job;
    }

    private void brief(Seeded job, Integer adRightsDays) {
        opsDrafts.setBrief(ops, job.jobId(), new Brief(List.of(new Brief.ChecklistItem("hook", "Opens with the hook")),
                15, 90, adRightsDays, true), "from the signed brief");
    }

    private void sweepAll() {
        for (int i = 0; i < 100 && sweep.runOnce().didWork(); i++) {
            // until nothing is due
        }
    }

    private static Actor admin(Seeded job) {
        return Actor.brandAdmin(UUID.nameUUIDFromBytes(job.brandOrgId().toString().getBytes()), job.brandOrgId());
    }

    private static Actor creator(Seeded job) {
        return Actor.creator(job.creatorId());
    }

    private Instant endsAt(Seeded job) {
        return jdbc.sql("SELECT ends_at FROM job_ad_rights WHERE job_id = ?").param(job.jobId())
                .query(java.time.OffsetDateTime.class).single().toInstant();
    }

    private String code(Seeded job) {
        return jdbc.sql("SELECT code FROM job_ad_rights WHERE job_id = ?").param(job.jobId()).query(String.class)
                .optional().orElse(null);
    }

    private long rows(Seeded job) {
        return jdbc.sql("SELECT count(*) FROM job_ad_rights WHERE job_id = ?").param(job.jobId()).query(Long.class)
                .single();
    }

    private long notices(Seeded job, String kind, String recipient) {
        return jdbc.sql("SELECT count(*) FROM notifications WHERE job_id = ? AND kind = ? AND recipient_type = ?")
                .params(job.jobId(), kind, recipient).query(Long.class).single();
    }

    private long audits(Seeded job, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action = ? AND details->>'jobId' = ?")
                .params(action, job.jobId().toString()).query(Long.class).single();
    }

    private long outbox(Seeded job, String type) {
        return jdbc.sql("SELECT count(*) FROM outbox WHERE message_key = ? AND event_type = ?")
                .params(job.jobId().toString(), type).query(Long.class).single();
    }

    private UUID bookableCreator(boolean partnershipAds) {
        UUID id = Ids.newId();
        jdbc.sql("""
                INSERT INTO users (id, account_type, status, phone, phone_verified_at, adult_confirmed_at,
                                   onboarding_completed, created_at, updated_at)
                VALUES (:id, 'CREATOR', 'ACTIVE', :phone, now(), now(), true, now(), now())""")
                .param("id", id).param("phone", "+9197" + String.format("%08d", Math.floorMod(id.hashCode(), 100_000_000)))
                .update();
        jdbc.sql("""
                INSERT INTO creator_profiles (user_id, display_name, city, state, languages, categories, formats,
                    rate_per_reel_rupees, partnership_ads, turnaround_days, sample_links, instagram_handle,
                    marketplace_status, review_status, completed_at, level, created_at, updated_at)
                VALUES (:id, 'Ad Rights Test', 'Pune', 'MH', :langs, :cats, :formats, 4000, :ads, 5, :links, :handle,
                        'LISTED', 'APPROVED', now(), 'NEW', now(), now())""")
                .param("id", id).param("langs", new String[] {"Hindi"}).param("cats", new String[] {"other"})
                .param("formats", new String[] {"REEL"}).param("ads", partnershipAds)
                .param("links", new String[] {"https://www.instagram.com/reel/x/"})
                .param("handle", "adr." + id.toString().substring(0, 8)).update();
        return id;
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, Actor who) {
        b.header("X-Dev-Role", who.role().name()).header("X-Dev-User-Id", who.userId().toString());
        if (who.orgId() != null) {
            b.header("X-Dev-Org-Id", who.orgId().toString());
        }
        return b;
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder b, Object body) throws Exception {
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    private int status(MockHttpServletRequestBuilder b, Object body) throws Exception {
        return call(b, body).getStatus();
    }

    private JsonNode body(MockHttpServletRequestBuilder b, Object body, int expected) throws Exception {
        MockHttpServletResponse r = call(b, body);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(expected);
        return json.readTree(r.getContentAsString());
    }
}
