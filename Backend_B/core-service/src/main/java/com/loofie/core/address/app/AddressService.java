package com.loofie.core.address.app;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.loofie.core.address.app.AddressViews.AddressForm;
import com.loofie.core.address.app.AddressViews.BrandAddress;
import com.loofie.core.address.app.AddressViews.CreatorJobAddress;
import com.loofie.core.address.app.AddressViews.OpsAddress;
import com.loofie.core.address.domain.DeliveryAddress;
import com.loofie.core.address.infra.AddressRepository;
import com.loofie.core.address.infra.AddressRepository.JobCopy;
import com.loofie.core.common.ScreenReadFence;
import com.loofie.core.identity.app.AuditLog;
import com.loofie.core.identity.app.BrandDirectory;
import com.loofie.core.job.app.JobFacts;
import com.loofie.core.job.domain.Actor;
import com.loofie.core.job.domain.ActorRole;
import com.loofie.core.job.domain.JobExceptions.ActorNotAllowedException;
import com.loofie.core.job.domain.JobExceptions.JobNotFoundException;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;
import com.loofie.core.job.domain.JobStatus;
import com.loofie.core.notification.app.NotificationService;

import tools.jackson.databind.json.JsonMapper;

/**
 * G-X1 creator delivery address (docs/features/g-x1-creator-address-plan.md).
 *
 * <p>The creator confirms where the product goes, with a consent line naming the brand, before she accepts a physical
 * job (the engine refuses ACCEPT until then). The brand always sees city, state and PIN on the delivery screen; the
 * full address only in an audited reveal while it has something to ship (decision 2). Ops reads it with a reason. The
 * copy is wiped when she leaves the job, 30 days after the product arrives, or when the job ends without delivery.
 * The address never goes into a notice, an event, the audit log or the app log.
 */
@Service
@EnableConfigurationProperties(AddressProperties.class)
public class AddressService {

    /** The consent shown and stored with each job copy. Draft wording until the lawyer signs it off (plan §7). */
    static final String CONSENT_VERSION = "gx1-share-with-brand-draft-1";
    static final String NOTICE_CHANGED = "DELIVERY_ADDRESS_CHANGED";

    /** The creator may give or correct her address before anything is shipped, or while a reship is pending. */
    static final Set<JobStatus> CREATOR_MAY_CHANGE = Set.of(JobStatus.CREATOR_INVITED, JobStatus.CREATOR_ACCEPTED,
            JobStatus.DELIVERY_ISSUE);
    /** Decision 2: the brand sees the full address only while it has something to ship. */
    static final Set<JobStatus> BRAND_MAY_REVEAL = Set.of(JobStatus.CREATOR_ACCEPTED, JobStatus.DELIVERY_ISSUE);

    private final AddressRepository repo;
    private final AddressCrypto crypto;
    private final JobFacts jobs;
    private final BrandDirectory brands;
    private final NotificationService notifications;
    private final AuditLog audit;
    private final ScreenReadFence fence;
    private final JsonMapper json;
    private final Clock clock;

    public AddressService(AddressRepository repo, AddressCrypto crypto, JobFacts jobs, BrandDirectory brands,
                          NotificationService notifications, AuditLog audit, ScreenReadFence fence, JsonMapper json,
                          Clock clock) {
        this.repo = repo;
        this.crypto = crypto;
        this.jobs = jobs;
        this.brands = brands;
        this.notifications = notifications;
        this.audit = audit;
        this.fence = fence;
        this.json = json;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ creator

    /** Her saved address (pre-fill), or null. */
    public AddressForm saved(Actor actor) {
        actor.requireRole(ActorRole.CREATOR, "Creators only");
        return fence.read("address", () -> savedOf(actor.userId()));
    }

    @Transactional
    public AddressForm save(Actor actor, AddressForm form) {
        actor.requireRole(ActorRole.CREATOR, "Creators only");
        DeliveryAddress a = require(form).valid();
        repo.save(actor.userId(), crypto.seal(bytes(whole(a))), crypto.keyId(), clock.instant());
        return AddressForm.of(a);
    }

    /** The job's address screen: consent line, her address for this job, her saved address to pre-fill. */
    public CreatorJobAddress forJob(Actor actor, UUID jobId) {
        actor.requireRole(ActorRole.CREATOR, "Creators only");
        JobFacts.Facts f = physicalJobOf(actor, jobId);
        return fence.read("address", () -> creatorView(actor.userId(), f));
    }

    /**
     * Gives or corrects the address for this job, with her consent to share it with this brand. {@code useSaved} takes
     * her saved address; {@code saveForNext} keeps this one for next time. A change after she accepted tells the brand.
     */
    @Transactional
    public CreatorJobAddress confirm(Actor actor, UUID jobId, AddressForm form, boolean useSaved, boolean saveForNext,
                                     Boolean consent) {
        actor.requireRole(ActorRole.CREATOR, "The creator gives her own address");
        JobFacts.Facts f = physicalJobOf(actor, jobId);
        if (!Boolean.TRUE.equals(consent)) {
            throw new TransitionGuardException("Agree to share this address with the brand for this job (consent)");
        }
        if (!CREATOR_MAY_CHANGE.contains(f.status())) {
            throw new TransitionGuardException("The product is already on its way; ask ops if the address is wrong");
        }
        DeliveryAddress a;
        if (useSaved) {
            AddressForm saved = savedOf(actor.userId());
            if (saved == null) {
                throw new TransitionGuardException("You have no saved address yet; enter one");
            }
            a = saved.valid();
        } else {
            a = require(form).valid();
        }
        Instant now = clock.instant();
        boolean hadOne = repo.confirmed(jobId, actor.userId());
        repo.upsertCopy(new JobCopy(jobId, actor.userId(), f.brandOrgId(), crypto.seal(bytes(label(a))),
                crypto.keyId(), a.city(), a.stateCode(), a.pincode(), CONSENT_VERSION, now, now, null, null));
        if (saveForNext) {
            repo.save(actor.userId(), crypto.seal(bytes(whole(a))), crypto.keyId(), now);
        }
        audit.record(actor, AuditLog.DELIVERY_ADDRESS_CONSENTED, actor.userId(), f.brandOrgId(), null,
                Map.of("jobId", jobId.toString(), "consentVersion", CONSENT_VERSION, "changed", hadOne));
        if (hadOne && f.status() != JobStatus.CREATOR_INVITED) {
            notifications.toBrand(f.brandOrgId(), NOTICE_CHANGED, jobId, Map.of("jobId", jobId.toString()), now);
        }
        return creatorView(actor.userId(), f);
    }

    // ------------------------------------------------------------------ brand

    /** The full address for the courier label: only while the brand has something to ship. Audited every time. */
    @Transactional
    public BrandAddress reveal(Actor actor, UUID jobId) {
        if (!actor.role().isBrand()) {
            throw new ActorNotAllowedException("Brands only");
        }
        JobFacts.Facts f = jobs.forActor(actor, jobId);
        if (f.activeCreatorId() == null || !BRAND_MAY_REVEAL.contains(f.status())) {
            throw new TransitionGuardException("The full address is shown only while the product is waiting to be "
                    + "shipped; the delivery screen shows city and PIN");
        }
        JobCopy c = repo.copy(jobId, f.activeCreatorId()).filter(x -> x.wipedAt() == null)
                .orElseThrow(() -> new TransitionGuardException("The creator has not given an address for this job"));
        audit.record(actor, AuditLog.ADDRESS_VIEWED, c.creatorId(), f.brandOrgId(), null,
                Map.of("jobId", jobId.toString()));
        return new BrandAddress(jobId, open(c), c.updatedAt());
    }

    // ------------------------------------------------------------------ ops

    /** Ops, with a reason (a lost-parcel dispute): the live copies of the job. Audited. */
    @Transactional
    public List<OpsAddress> opsView(Actor actor, UUID jobId, String reason) {
        actor.requireRole(ActorRole.OPS, "Ops only");
        String why = reason == null ? "" : reason.strip();
        if (why.length() < 5) {
            throw new TransitionGuardException("Say why you need the address (reason, at least 5 characters)");
        }
        JobFacts.Facts f = jobs.find(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
        List<OpsAddress> out = new java.util.ArrayList<>();
        UUID creator = f.activeCreatorId();
        if (creator != null) {
            repo.copy(jobId, creator).filter(c -> c.wipedAt() == null).ifPresent(c -> out.add(
                    new OpsAddress(jobId, c.creatorId(), open(c), c.consentedAt(), c.wipeAfter())));
        }
        audit.record(actor, AuditLog.ADDRESS_VIEWED_BY_OPS, creator, f.brandOrgId(),
                why.length() > 500 ? why.substring(0, 500) : why, Map.of("jobId", jobId.toString(),
                        "found", out.size()));
        return out;
    }

    // ------------------------------------------------------------------ internals

    private JobFacts.Facts physicalJobOf(Actor actor, UUID jobId) {
        JobFacts.Facts f = jobs.forActor(actor, jobId); // a creator sees only the job she is on
        if (f.digitalOnly()) {
            throw new TransitionGuardException("This job has no product to ship; no address is needed");
        }
        return f;
    }

    private CreatorJobAddress creatorView(UUID creatorId, JobFacts.Facts f) {
        String brand = brands.companyName(f.brandOrgId()).orElse("The brand");
        String consent = brand + " will see this address to ship the product for this job. Loofie removes it 30 days "
                + "after the product arrives.";
        JobCopy c = repo.copy(f.jobId(), creatorId).filter(x -> x.wipedAt() == null).orElse(null);
        return new CreatorJobAddress(f.jobId(), brand, consent, CONSENT_VERSION, c != null, c == null ? null : open(c),
                c == null ? null : c.consentedAt(), CREATOR_MAY_CHANGE.contains(f.status()), savedOf(creatorId));
    }

    private AddressForm savedOf(UUID creatorId) {
        return repo.saved(creatorId).map(s -> json.readValue(new String(crypto.open(s.sealed(), s.keyId()),
                StandardCharsets.UTF_8), AddressForm.class)).orElse(null);
    }

    /** A job copy: the sealed label part plus the plain city, state and PIN. */
    @SuppressWarnings("unchecked")
    private AddressForm open(JobCopy c) {
        Map<String, String> l = json.readValue(new String(crypto.open(c.sealed(), c.keyId()), StandardCharsets.UTF_8),
                Map.class);
        return new AddressForm(l.get("recipientName"), l.get("phone"), l.get("line1"), l.get("line2"), c.city(),
                c.stateCode(), c.pincode());
    }

    private String whole(DeliveryAddress a) {
        return json.writeValueAsString(AddressForm.of(a));
    }

    private String label(DeliveryAddress a) {
        Map<String, String> l = new LinkedHashMap<>();
        l.put("recipientName", a.recipientName());
        l.put("phone", a.phone());
        l.put("line1", a.line1());
        l.put("line2", a.line2());
        return json.writeValueAsString(l);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static AddressForm require(AddressForm form) {
        if (form == null) {
            throw new TransitionGuardException("Enter the delivery address");
        }
        return form;
    }
}
