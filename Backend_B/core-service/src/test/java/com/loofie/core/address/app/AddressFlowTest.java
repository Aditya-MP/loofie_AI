package com.loofie.core.address.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.loofie.core.address.app.AddressViews.AddressForm;
import com.loofie.core.job.app.JobQueryService;
import com.loofie.core.job.app.JobTransitionService;
import com.loofie.core.job.app.TransitionCommand;
import com.loofie.core.job.app.TransitionDetails;
import com.loofie.core.job.domain.Actor;
import com.loofie.core.job.domain.DeliveryAddressGate;
import com.loofie.core.job.domain.JobAction;
import com.loofie.core.job.domain.JobExceptions.ActorNotAllowedException;
import com.loofie.core.job.domain.JobExceptions.JobNotFoundException;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;
import com.loofie.core.job.domain.JobStatus;
import com.loofie.core.support.IntegrationTest;
import com.loofie.core.support.JobFixtures;
import com.loofie.core.support.JobFixtures.Seeded;
import com.loofie.core.support.MutableClock;

/** G-X1 creator delivery address: consent before accept, masked screen, audited reveal, wipes, no leaks. */
@IntegrationTest
class AddressFlowTest {

    static final AddressForm HOME = new AddressForm("Meera S", "98450 12345", "7, Rose Villa, Indiranagar",
            "2nd floor", "Bengaluru", "KA", "560038");
    static final AddressForm WORK = new AddressForm("Meera S", "9845012345", "WeWork, Residency Road", null,
            "Bengaluru", "KA", "560025");

    @Autowired AddressService addresses;
    @Autowired AddressSweep sweep;
    @Autowired AddressErasure erasure;
    @Autowired DeliveryAddressGate gate;
    @Autowired JobTransitionService engine;
    @Autowired JobQueryService queries;
    @Autowired JobFixtures fixtures;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MutableClock clock;

    final Actor ops = Actor.ops(UUID.randomUUID());

    @BeforeEach
    void freshClock() {
        clock.set(Instant.parse("2026-12-02T06:00:00Z"));
    }

    @Test
    void aPhysicalJobCannotBeAcceptedUntilTheCreatorGivesHerAddressWithConsent() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        Actor creator = Actor.creator(job.creatorId());

        assertThatThrownBy(() -> engine.transition(job.jobId(), JobAction.ACCEPT, creator, null))
                .isInstanceOf(TransitionGuardException.class).hasMessageContaining("delivery address");
        assertThatThrownBy(() -> addresses.confirm(creator, job.jobId(), HOME, false, false, false))
                .hasMessageContaining("consent");
        assertThatThrownBy(() -> addresses.confirm(creator, job.jobId(), null, true, false, true))
                .hasMessageContaining("no saved address");
        assertThatThrownBy(() -> addresses.confirm(Actor.creator(UUID.randomUUID()), job.jobId(), HOME, false, false,
                true)).as("another creator").isInstanceOf(JobNotFoundException.class);
        assertThatThrownBy(() -> addresses.confirm(admin(job), job.jobId(), HOME, false, false, true))
                .isInstanceOf(ActorNotAllowedException.class);

        AddressViews.CreatorJobAddress v = addresses.confirm(creator, job.jobId(), HOME, false, true, true);
        assertThat(v.confirmed()).isTrue();
        assertThat(v.address().phone()).isEqualTo("+919845012345");
        assertThat(v.consentText()).contains("will see this address to ship the product for this job");
        assertThat(v.saved().line1()).as("kept for next time").isEqualTo(HOME.line1());
        assertThat(audits(job, "DELIVERY_ADDRESS_CONSENTED")).isEqualTo(1);
        assertThat(jdbc.sql("SELECT consent_version FROM job_delivery_addresses WHERE job_id = ?").param(job.jobId())
                .query(String.class).single()).isEqualTo(AddressService.CONSENT_VERSION);

        engine.transition(job.jobId(), JobAction.ACCEPT, creator, null);
        assertThat(fixtures.status(job.jobId())).isEqualTo("CREATOR_ACCEPTED");

        // The next job pre-fills from the saved address.
        Seeded next = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        jdbc.sql("UPDATE assignments SET creator_id = ? WHERE job_id = ?").params(job.creatorId(), next.jobId()).update();
        assertThat(addresses.forJob(creator, next.jobId()).saved().pincode()).isEqualTo("560038");
        assertThat(addresses.confirm(creator, next.jobId(), null, true, false, true).address().line1())
                .isEqualTo(HOME.line1());
    }

    @Test
    void aDigitalJobNeedsNoAddress() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED, true, false);
        assertThatThrownBy(() -> addresses.confirm(Actor.creator(job.creatorId()), job.jobId(), HOME, false, false,
                true)).hasMessageContaining("no product to ship");
        engine.transition(job.jobId(), JobAction.ACCEPT, Actor.creator(job.creatorId()), null);
        assertThat(fixtures.status(job.jobId())).isEqualTo("IN_PRODUCTION");
    }

    @Test
    void theBrandSeesCityAndPinAlwaysAndTheFullAddressOnlyWhileItHasSomethingToShip() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        Actor creator = Actor.creator(job.creatorId());
        addresses.confirm(creator, job.jobId(), HOME, false, false, true);
        Actor member = Actor.brandMember(UUID.randomUUID(), job.brandOrgId());

        assertThatThrownBy(() -> addresses.reveal(member, job.jobId())).as("not accepted yet")
                .hasMessageContaining("waiting to be shipped");
        engine.transition(job.jobId(), JobAction.ACCEPT, creator, null);

        var screen = queries.delivery(member, job.jobId());
        assertThat(screen.deliveryTo()).isEqualTo(new DeliveryAddressGate.Masked("Bengaluru", "KA", "560038"));
        AddressViews.BrandAddress label = addresses.reveal(member, job.jobId());
        assertThat(label.address().line1()).isEqualTo(HOME.line1());
        assertThat(label.address().line2()).isEqualTo("2nd floor");
        addresses.reveal(admin(job), job.jobId());
        assertThat(audits(job, "ADDRESS_VIEWED")).as("every reveal").isEqualTo(2);
        assertThatThrownBy(() -> addresses.reveal(Actor.brandAdmin(UUID.randomUUID(), UUID.randomUUID()), job.jobId()))
                .isInstanceOf(JobNotFoundException.class);
        assertThatThrownBy(() -> addresses.reveal(creator, job.jobId())).isInstanceOf(ActorNotAllowedException.class);

        // She corrects it before shipping: the brand is told (no address in the notice).
        addresses.confirm(creator, job.jobId(), WORK, false, false, true);
        assertThat(notices(job, "DELIVERY_ADDRESS_CHANGED")).isEqualTo(1);
        assertThat(addresses.reveal(member, job.jobId()).address().line1()).isEqualTo(WORK.line1());

        engine.transition(TransitionCommand.of(job.jobId(), JobAction.MARK_SHIPPED, member, null)
                .with(TransitionDetails.shipVia("DELHIVERY", JobFixtures.trackingNumber())));
        assertThatThrownBy(() -> addresses.reveal(member, job.jobId())).as("shipped: masked")
                .hasMessageContaining("waiting to be shipped");
        assertThatThrownBy(() -> addresses.confirm(creator, job.jobId(), HOME, false, false, true))
                .hasMessageContaining("already on its way");
        assertThat(queries.delivery(member, job.jobId()).deliveryTo().pincode()).isEqualTo("560025");
    }

    @Test
    void aLostParcelWaitingForAReshipShowsTheAddressAgain() {
        Seeded job = fixtures.jobIn(JobStatus.DELIVERY_ISSUE);
        addresses.confirm(Actor.creator(job.creatorId()), job.jobId(), HOME, false, false, true);
        assertThat(addresses.reveal(admin(job), job.jobId()).address().line1()).isEqualTo(HOME.line1());
    }

    @Test
    void opsReadsItOnlyWithAReasonAndIsRecorded() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        addresses.confirm(Actor.creator(job.creatorId()), job.jobId(), HOME, false, false, true);
        assertThatThrownBy(() -> addresses.opsView(ops, job.jobId(), "why")).hasMessageContaining("reason");
        assertThatThrownBy(() -> addresses.opsView(admin(job), job.jobId(), "lost parcel claim"))
                .isInstanceOf(ActorNotAllowedException.class);
        assertThat(addresses.opsView(ops, job.jobId(), "lost parcel claim, checking the PIN")).singleElement()
                .satisfies(a -> assertThat(a.address().pincode()).isEqualTo("560038"));
        assertThat(audits(job, "ADDRESS_VIEWED_BY_OPS")).isEqualTo(1);
    }

    @Test
    void theAddressGoesWhenSheLeavesThirtyDaysAfterReceiptOrWhenTheJobEnds() {
        // She declines after giving it: gone at once.
        Seeded declined = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        addresses.confirm(Actor.creator(declined.creatorId()), declined.jobId(), HOME, false, false, true);
        engine.transition(declined.jobId(), JobAction.DECLINE, Actor.creator(declined.creatorId()), "busy this week");
        assertThat(wiped(declined)).isTrue();
        assertThat(gate.confirmed(declined.jobId(), declined.creatorId())).isFalse();

        // Received: kept 30 days, then the sweep wipes it.
        Seeded received = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        addresses.confirm(Actor.creator(received.creatorId()), received.jobId(), HOME, false, false, true);
        tx.executeWithoutResult(s -> gate.productReceived(received.jobId(), clock.instant()));
        // A job that ended without delivery: gone on the next sweep.
        Seeded ended = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        addresses.confirm(Actor.creator(ended.creatorId()), ended.jobId(), HOME, false, false, true);
        tx.executeWithoutResult(s -> gate.jobEnded(ended.jobId(), clock.instant()));

        clock.advance(Duration.ofMinutes(1));
        sweepAll();
        assertThat(wiped(ended)).isTrue();
        assertThat(wiped(received)).as("within 30 days").isFalse();
        clock.advance(Duration.ofDays(30));
        sweepAll();
        assertThat(wiped(received)).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM job_delivery_addresses WHERE job_id = ? AND (sealed IS NOT NULL OR "
                + "city IS NOT NULL OR pincode IS NOT NULL)").param(received.jobId()).query(Long.class).single())
                .as("nothing of it is left").isZero();
    }

    @Test
    void accountDeletionErasesTheSavedAddressAndEveryCopy() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        Actor creator = Actor.creator(job.creatorId());
        addresses.confirm(creator, job.jobId(), HOME, false, true, true);
        tx.executeWithoutResult(s -> erasure.erase(job.creatorId()));
        assertThat(wiped(job)).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM creator_saved_addresses WHERE creator_id = ?").param(job.creatorId())
                .query(Long.class).single()).isZero();
    }

    @Test
    void theStreetNameAndPhoneAreStoredSealedAndNeverLeaveTheirTable() {
        Seeded job = fixtures.jobIn(JobStatus.CREATOR_INVITED);
        Actor creator = Actor.creator(job.creatorId());
        addresses.confirm(creator, job.jobId(), HOME, false, true, true);
        engine.transition(job.jobId(), JobAction.ACCEPT, creator, null);
        addresses.reveal(admin(job), job.jobId());
        addresses.confirm(creator, job.jobId(), WORK, false, false, true);

        for (String table : java.util.List.of("job_delivery_addresses", "creator_saved_addresses", "notifications",
                "outbox", "job_events", "audit_log")) {
            assertThat(jdbc.sql("SELECT count(*) FROM " + table + " t WHERE t::text ~ 'Indiranagar|Residency Road|"
                    + "9845012345|Meera S'").query(Long.class).single()).as(table).isZero();
        }
    }

    // ------------------------------------------------------------------ helpers

    private void sweepAll() {
        while (sweep.runOnce() > 0) {
            // until nothing is due
        }
    }

    private static Actor admin(Seeded job) {
        return Actor.brandAdmin(UUID.nameUUIDFromBytes(job.brandOrgId().toString().getBytes()), job.brandOrgId());
    }

    private boolean wiped(Seeded job) {
        return jdbc.sql("SELECT wiped_at IS NOT NULL FROM job_delivery_addresses WHERE job_id = ? AND creator_id = ?")
                .params(job.jobId(), job.creatorId()).query(Boolean.class).single();
    }

    private long audits(Seeded job, String action) {
        return jdbc.sql("SELECT count(*) FROM audit_log WHERE action = ? AND details->>'jobId' = ?")
                .params(action, job.jobId().toString()).query(Long.class).single();
    }

    private long notices(Seeded job, String kind) {
        return jdbc.sql("SELECT count(*) FROM notifications WHERE job_id = ? AND kind = ?").params(job.jobId(), kind)
                .query(Long.class).single();
    }
}
