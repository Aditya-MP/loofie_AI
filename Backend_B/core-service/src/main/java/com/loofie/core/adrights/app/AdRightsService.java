package com.loofie.core.adrights.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.loofie.core.adrights.app.AdRightsViews.BrandRights;
import com.loofie.core.adrights.app.AdRightsViews.Code;
import com.loofie.core.adrights.app.AdRightsViews.CreatorLicence;
import com.loofie.core.adrights.app.AdRightsViews.CreatorPage;
import com.loofie.core.adrights.app.AdRightsViews.ExtensionView;
import com.loofie.core.adrights.app.AdRightsViews.MissingCode;
import com.loofie.core.adrights.app.AdRightsViews.MissingPage;
import com.loofie.core.adrights.app.AdRightsViews.OpsRights;
import com.loofie.core.adrights.app.AdRightsViews.Status;
import com.loofie.core.adrights.domain.AdRightsRules;
import com.loofie.core.adrights.domain.VideoRetention;
import com.loofie.core.adrights.infra.AdRightsRepository;
import com.loofie.core.adrights.infra.AdRightsRepository.Extension;
import com.loofie.core.adrights.infra.AdRightsRepository.Period;
import com.loofie.core.adrights.infra.AdRightsRepository.Rights;
import com.loofie.core.common.Ids;
import com.loofie.core.common.ScreenReadFence;
import com.loofie.core.identity.app.AuditLog;
import com.loofie.core.identity.app.BrandDirectory;
import com.loofie.core.job.app.JobFacts;
import com.loofie.core.job.domain.Actor;
import com.loofie.core.job.domain.ActorRole;
import com.loofie.core.job.domain.JobExceptions.ActorNotAllowedException;
import com.loofie.core.job.domain.JobExceptions.JobNotFoundException;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;
import com.loofie.core.job.domain.WorkingCalendar;
import com.loofie.core.messaging.EventEnvelope;
import com.loofie.core.messaging.Outbox;
import com.loofie.core.notification.app.NotificationService;

/**
 * F13 partnership ad code and ad rights (docs/features/f13-partnership-ad-code-plan.md).
 *
 * <p>When a job whose brief includes ad rights is approved, its licence starts (decision 1): the creator is asked for
 * the partnership ad code, the brand sees the dates and reveals the code (each reveal audited), ops can enter a code
 * the creator sent another way, and the brand admin can ask to extend the licence (G-B10). Backend A's checkout
 * invoices an extension (F4); once paid, {@link #extensionPaid} adds the period and records the creator's share for F8.
 * Reminders run in {@link AdRightsSweep}.
 *
 * <p>Scope comes from the rights row itself, not the job's current assignment: the licence outlives the job (it closes
 * when the creator is paid), and the creator keeps seeing where her video is licensed (G-C9). Anyone outside it gets
 * "not found", the same answer as a job without ad rights.
 */
@Service
@EnableConfigurationProperties(AdRightsProperties.class)
public class AdRightsService {

    /** Outbox event types. Backend A does not take them yet (plan decision 6): the relay skips them until the contract
     * has them. */
    static final String CODE_SAVED_EVENT = "AdCodeSaved";
    static final String EXTENSION_REQUESTED_EVENT = "AdRightsExtensionRequested";
    static final String EXTENDED_EVENT = "AdRightsExtended";

    /** Notice kinds (inbox). */
    static final String NOTICE_CODE_REQUESTED = "AD_CODE_REQUESTED";
    static final String NOTICE_CODE_OVERDUE = "AD_CODE_OVERDUE";
    static final String NOTICE_CODE_MISSING = "AD_CODE_MISSING";
    static final String NOTICE_CODE_SAVED = "AD_CODE_SAVED";
    static final String NOTICE_EXPIRING = "AD_RIGHTS_EXPIRING";
    static final String NOTICE_ENDED = "AD_RIGHTS_ENDED";
    static final String NOTICE_EXTENSION_REQUESTED = "AD_RIGHTS_EXTENSION_REQUESTED";
    static final String NOTICE_EXTENDED = "AD_RIGHTS_EXTENDED";
    static final String NOTICE_NO_CREATOR = "AD_RIGHTS_NO_CREATOR";

    /** F7 D9: the delivered videos are kept 30 days after the licence ends. */
    static final Duration VIDEOS_AFTER_END = Duration.ofDays(30);
    static final int MAX_PAGE = 100;

    private static final Logger log = LoggerFactory.getLogger(AdRightsService.class);

    private final AdRightsRepository repo;
    private final JobFacts jobs;
    private final BrandDirectory brands;
    private final WorkingCalendar calendar;
    private final VideoRetention videos;
    private final NotificationService notifications;
    private final AuditLog audit;
    private final Outbox outbox;
    private final ScreenReadFence fence;
    private final AdRightsProperties props;
    private final Clock clock;

    public AdRightsService(AdRightsRepository repo, JobFacts jobs, BrandDirectory brands, WorkingCalendar calendar,
                           VideoRetention videos, NotificationService notifications, AuditLog audit, Outbox outbox,
                           ScreenReadFence fence, AdRightsProperties props, Clock clock) {
        this.repo = repo;
        this.jobs = jobs;
        this.brands = brands;
        this.calendar = calendar;
        this.videos = videos;
        this.notifications = notifications;
        this.audit = audit;
        this.outbox = outbox;
        this.fence = fence;
        this.props = props;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ approval

    /**
     * Called on every approval path (brand approves, auto-approval, ops resolves a dispute as approved), in the
     * approval transaction. Nothing happens when the brief has no ad rights, or when the job already has its licence.
     *
     * @param creatorId    the creator whose video was approved; null to use the job's current creator
     * @param adRightsDays from the job's brief copy; null = the brief did not include ad rights
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void startOnApproval(UUID jobId, UUID creatorId, Integer adRightsDays, Instant at) {
        if (adRightsDays == null) {
            return;
        }
        JobFacts.Facts f = jobs.find(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
        UUID creator = creatorId != null ? creatorId : f.activeCreatorId();
        if (creator == null) {
            // Never block an approval over this; ops sets it right by hand.
            log.warn("F13: job {} approved with ad rights but no creator to license from", jobId);
            notifications.toOps(NOTICE_NO_CREATOR, jobId, Map.of("jobId", jobId.toString()), at);
            return;
        }
        Instant ends = AdRightsRules.end(at, adRightsDays);
        Instant due = calendar.endOfWorkingDays(at, props.codeDueWorkingDays(), null); // national holidays only
        Rights r = new Rights(jobId, creator, f.brandOrgId(), f.creatorFeePaise(), at, ends, null, null, null, null, due,
                null, null, null, ends.plus(props.keepCodeAfterEnd()), null, null);
        if (repo.insert(r, new Period(jobId, 1, at, ends, adRightsDays, "ORIGINAL", null))) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("codeDueAt", due.toString());
            payload.put("endsAt", ends.toString());
            notifications.toCreator(creator, NOTICE_CODE_REQUESTED, jobId, payload, at);
        }
    }

    // ------------------------------------------------------------------ creator (G-C9 + the code)

    public CreatorLicence creatorView(Actor actor, UUID jobId) {
        actor.requireRole(ActorRole.CREATOR, "Creators only");
        return fence.read("adrights", () -> {
            Rights r = mine(actor, jobId);
            return licence(r, clock.instant());
        });
    }

    /** Every licence on the creator's videos, latest end first; {@code after} is the previous page's {@code next}. */
    public CreatorPage creatorList(Actor actor, String after, int size) {
        actor.requireRole(ActorRole.CREATOR, "Creators only");
        int n = Math.max(1, Math.min(size <= 0 ? 20 : size, MAX_PAGE));
        Instant beforeEnd = null;
        UUID beforeJob = null;
        if (after != null && !after.isBlank()) {
            String[] p = after.split("_", 2);
            try {
                beforeEnd = Instant.parse(p[0]);
                beforeJob = UUID.fromString(p[1]);
            } catch (RuntimeException e) {
                throw new TransitionGuardException("after must be the next value of the previous page");
            }
        }
        Instant be = beforeEnd;
        UUID bj = beforeJob;
        return fence.read("adrights", () -> {
            Instant now = clock.instant();
            List<CreatorLicence> items = repo.forCreator(actor.userId(), be, bj, n).stream()
                    .map(r -> licence(r, now)).toList();
            String next = items.size() < n ? null : items.getLast().endsAt() + "_" + items.getLast().jobId();
            return new CreatorPage(items, next);
        });
    }

    /** The creator pastes (or corrects) the code while the licence runs. */
    @Transactional
    public CreatorLicence saveCode(Actor actor, UUID jobId, String rawCode) {
        actor.requireRole(ActorRole.CREATOR, "The creator pastes her code");
        String code = AdRightsRules.code(rawCode);
        Instant now = clock.instant();
        Rights r = repo.findForUpdate(jobId).filter(x -> x.creatorId().equals(actor.userId()))
                .orElseThrow(() -> new JobNotFoundException(jobId));
        store(actor, r, code, null, now);
        return licence(repo.find(jobId).orElseThrow(), now);
    }

    // ------------------------------------------------------------------ brand

    public BrandRights brandView(Actor actor, UUID jobId) {
        requireBrand(actor);
        return fence.read("adrights", () -> brandRights(ours(actor, jobId), clock.instant()));
    }

    /** The code, for the brand's Ads Manager. Recorded in the audit log every time (G7). */
    @Transactional
    public Code reveal(Actor actor, UUID jobId) {
        requireBrand(actor);
        Rights r = ours(actor, jobId);
        Instant now = clock.instant();
        if (!now.isBefore(r.endsAt())) {
            throw new TransitionGuardException("The licence for this video ended on " + r.endsAt()
                    + "; the code is no longer available");
        }
        if (r.code() == null) {
            throw new TransitionGuardException("The creator has not pasted the code yet; we have reminded her");
        }
        audit.record(actor, AuditLog.AD_CODE_REVEALED, r.creatorId(), r.brandOrgId(), null,
                Map.of("jobId", jobId.toString()));
        return new Code(r.code(), r.codeSavedAt(), r.endsAt());
    }

    /** G-B10: the brand admin asks for more days; Backend A's checkout invoices it. One open request per job. */
    @Transactional
    public ExtensionView requestExtension(Actor actor, UUID jobId, Integer days) {
        actor.requireRole(ActorRole.BRAND_ADMIN, "Only the brand admin extends ad rights (it is a new payment)");
        int d = AdRightsRules.extensionDays(days);
        Rights r = repo.findForUpdate(jobId).filter(x -> x.brandOrgId().equals(actor.orgId()))
                .orElseThrow(() -> new JobNotFoundException(jobId));
        Instant now = clock.instant();
        requireExtendable(r, now);
        Extension e = quote(r, d, actor.userId(), now);
        if (!repo.insertExtension(e)) {
            throw new TransitionGuardException("An extension is already waiting for payment; pay or withdraw it first");
        }
        audit.record(actor, AuditLog.AD_RIGHTS_EXTENSION_REQUESTED, r.creatorId(), r.brandOrgId(), null,
                Map.of("jobId", jobId.toString(), "extensionId", e.id().toString(), "days", d));
        Map<String, Object> payload = extensionPayload(r, e);
        notifications.toOps(NOTICE_EXTENSION_REQUESTED, jobId, payload, now); // the pilot invoices it by hand
        event(r, EXTENSION_REQUESTED_EVENT, payload, now);
        return ExtensionView.of(e);
    }

    @Transactional
    public ExtensionView withdrawExtension(Actor actor, UUID jobId, UUID extensionId) {
        actor.requireRole(ActorRole.BRAND_ADMIN, "Only the brand admin withdraws an extension");
        Rights r = repo.findForUpdate(jobId).filter(x -> x.brandOrgId().equals(actor.orgId()))
                .orElseThrow(() -> new JobNotFoundException(jobId));
        Extension e = repo.extension(extensionId).filter(x -> x.jobId().equals(jobId))
                .orElseThrow(() -> new JobNotFoundException(jobId));
        Instant now = clock.instant();
        if (!repo.closeExtension(e.id(), "WITHDRAWN", now)) {
            throw new TransitionGuardException("This extension is " + e.status() + "; only a waiting one can be "
                    + "withdrawn");
        }
        audit.record(actor, AuditLog.AD_RIGHTS_EXTENSION_WITHDRAWN, r.creatorId(), r.brandOrgId(), null,
                Map.of("jobId", jobId.toString(), "extensionId", e.id().toString()));
        return ExtensionView.of(repo.extension(e.id()).orElseThrow());
    }

    /**
     * The payment for an extension is confirmed (a fact from checkout, F4; no HTTP route, like order payment). The new
     * period starts when the current one ends; the creator's share is recorded on the extension for F8 to pay.
     * Calling it again for the same paid extension changes nothing.
     */
    @Transactional
    public ExtensionView extensionPaid(Actor actor, UUID extensionId) {
        if (actor.role() != ActorRole.SYSTEM) {
            throw new ActorNotAllowedException("Payment facts come from checkout");
        }
        UUID jobId = repo.extension(extensionId).map(Extension::jobId)
                .orElseThrow(() -> new TransitionGuardException("Unknown extension " + extensionId));
        Rights r = repo.findForUpdate(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
        Extension e = repo.extension(extensionId).orElseThrow(); // read again under the lock
        if ("PAID".equals(e.status())) {
            return ExtensionView.of(e);
        }
        if (!"REQUESTED".equals(e.status())) {
            throw new TransitionGuardException("This extension is " + e.status() + ": the payment must be refunded");
        }
        Instant now = clock.instant();
        if (!now.isBefore(r.endsAt())) {
            throw new TransitionGuardException("The licence already ended: the payment must be refunded");
        }
        Instant start = r.endsAt();
        Instant end = AdRightsRules.end(start, e.days());
        int seq = repo.periods(jobId).size() + 1;
        repo.closeExtension(e.id(), "PAID", now);
        repo.addPeriod(new Period(jobId, seq, start, end, e.days(), "EXTENSION", e.id()), now);
        repo.extend(jobId, end, end.plus(props.keepCodeAfterEnd()), now);
        videos.keepUntil(jobId, end.plus(VIDEOS_AFTER_END));
        audit.record(actor, AuditLog.AD_RIGHTS_EXTENDED, r.creatorId(), r.brandOrgId(), null,
                Map.of("jobId", jobId.toString(), "extensionId", e.id().toString(), "endsAt", end.toString()));
        Map<String, Object> creatorPayload = new LinkedHashMap<>();
        creatorPayload.put("endsAt", end.toString());
        creatorPayload.put("creatorSharePaise", e.creatorSharePaise());
        notifications.toCreator(r.creatorId(), NOTICE_EXTENDED, jobId, creatorPayload, now);
        notifications.toBrand(r.brandOrgId(), NOTICE_EXTENDED, jobId, Map.of("endsAt", end.toString()), now);
        Map<String, Object> payload = extensionPayload(r, e);
        payload.put("endsAt", end.toString());
        event(r, EXTENDED_EVENT, payload, now);
        return ExtensionView.of(repo.extension(e.id()).orElseThrow());
    }

    // ------------------------------------------------------------------ ops

    public OpsRights opsView(Actor actor, UUID jobId) {
        actor.requireRole(ActorRole.OPS, "Ops only");
        return fence.read("adrights", () -> {
            Rights r = repo.find(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
            List<Extension> ext = repo.extensions(jobId);
            return new OpsRights(r.jobId(), r.creatorId(), r.brandOrgId(), status(r, clock.instant()), r.startsAt(),
                    r.endsAt(), r.code() != null, r.codeSavedAt(), r.codeSavedRole(), r.codeDueAt(), r.codeChasedAt(),
                    r.expiryNoticeAt(), r.endedNoticeAt(), r.codeWipedAt(), r.creatorDeletedAt(),
                    AdRightsViews.periods(repo.periods(jobId), ext), ext.stream().map(ExtensionView::of).toList());
        });
    }

    /** The creator sent the code another way (pilot: WhatsApp): ops enters it, with a reason. */
    @Transactional
    public OpsRights opsSetCode(Actor actor, UUID jobId, String rawCode, String reason) {
        actor.requireRole(ActorRole.OPS, "Ops only");
        String why = reason == null ? "" : reason.strip();
        if (why.length() < 5) {
            throw new TransitionGuardException("Say where the code came from (reason, at least 5 characters)");
        }
        String code = AdRightsRules.code(rawCode);
        Rights r = repo.findForUpdate(jobId).orElseThrow(() -> new JobNotFoundException(jobId));
        store(actor, r, code, why.length() > 500 ? why.substring(0, 500) : why, clock.instant());
        return opsView(actor, jobId);
    }

    /** Running licences still missing their code, most overdue first. */
    public MissingPage missingCodes(Actor actor, String after, int size) {
        actor.requireRole(ActorRole.OPS, "Ops only");
        int n = Math.max(1, Math.min(size <= 0 ? 50 : size, MAX_PAGE));
        Instant afterDue = null;
        UUID afterJob = null;
        if (after != null && !after.isBlank()) {
            String[] p = after.split("_", 2);
            try {
                afterDue = Instant.parse(p[0]);
                afterJob = UUID.fromString(p[1]);
            } catch (RuntimeException e) {
                throw new TransitionGuardException("after must be the next value of the previous page");
            }
        }
        Instant ad = afterDue;
        UUID aj = afterJob;
        return fence.read("adrights", () -> {
            Instant now = clock.instant();
            List<MissingCode> items = repo.missingCodes(now, ad, aj, n).stream()
                    .map(r -> new MissingCode(r.jobId(), r.creatorId(), r.brandOrgId(), r.codeDueAt(), r.endsAt(),
                            !now.isBefore(r.codeDueAt()), r.codeChasedAt() != null)).toList();
            String next = items.size() < n ? null : items.getLast().codeDueAt() + "_" + items.getLast().jobId();
            return new MissingPage(items, next);
        });
    }

    /** For the F10 overview: running licences whose code is overdue. */
    public long overdueCodes() {
        return repo.overdueCodes(clock.instant());
    }

    // ------------------------------------------------------------------ internals

    private void store(Actor actor, Rights r, String code, String opsReason, Instant now) {
        if (r.codeWipedAt() != null || !now.isBefore(r.endsAt())) {
            throw new TransitionGuardException("The licence for this video has ended; no code is needed any more");
        }
        if (code.equals(r.code())) {
            return; // the same code again (a retry): nothing changes, nobody is told twice
        }
        boolean replaced = r.code() != null;
        repo.saveCode(r.jobId(), code, actor.userId(), actor.role().name(), now);
        String action = opsReason != null ? AuditLog.AD_CODE_SET_BY_OPS
                : replaced ? AuditLog.AD_CODE_REPLACED : AuditLog.AD_CODE_SAVED;
        audit.record(actor, action, r.creatorId(), r.brandOrgId(), opsReason, Map.of("jobId", r.jobId().toString()));
        notifications.toBrand(r.brandOrgId(), NOTICE_CODE_SAVED, r.jobId(), Map.of("replaced", replaced), now);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", r.jobId().toString());
        payload.put("creatorId", r.creatorId().toString());
        payload.put("replaced", replaced);
        payload.put("onTime", !now.isAfter(r.codeDueAt()));
        payload.put("byOps", opsReason != null);
        event(r, CODE_SAVED_EVENT, payload, now);
    }

    private Rights mine(Actor actor, UUID jobId) {
        return repo.find(jobId).filter(x -> x.creatorId().equals(actor.userId()))
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }

    private Rights ours(Actor actor, UUID jobId) {
        return repo.find(jobId).filter(x -> x.brandOrgId().equals(actor.orgId()))
                .orElseThrow(() -> new JobNotFoundException(jobId));
    }

    private static void requireBrand(Actor actor) {
        if (!actor.role().isBrand()) {
            throw new ActorNotAllowedException("Brands only");
        }
    }

    private static void requireExtendable(Rights r, Instant now) {
        if (!now.isBefore(r.endsAt())) {
            throw new TransitionGuardException("The licence already ended; it can be extended only while it runs");
        }
        if (r.creatorDeletedAt() != null) {
            throw new TransitionGuardException("The creator has left Loofie; this licence cannot be extended");
        }
    }

    private Extension quote(Rights r, int days, UUID by, Instant now) {
        long share = AdRightsRules.creatorShare(r.creatorFeePaise(), props.extensionPercentPer30Days(), days);
        long fee = AdRightsRules.loofieFee(share, props.loofieFeePercent());
        return new Extension(Ids.newId(), r.jobId(), days, share, fee, props.extensionPercentPer30Days(), "REQUESTED",
                by, now, null);
    }

    private CreatorLicence licence(Rights r, Instant now) {
        List<Extension> ext = repo.extensions(r.jobId());
        boolean running = now.isBefore(r.endsAt());
        return new CreatorLicence(r.jobId(), brands.companyName(r.brandOrgId()).orElse(null), "PAID_ADS",
                status(r, now), r.startsAt(), r.endsAt(), r.code() != null, r.codeSavedAt(), r.codeDueAt(),
                running && r.codeWipedAt() == null, AdRightsViews.periods(repo.periods(r.jobId()), ext));
    }

    private BrandRights brandRights(Rights r, Instant now) {
        List<Extension> ext = repo.extensions(r.jobId());
        Extension open = ext.stream().filter(e -> "REQUESTED".equals(e.status())).findFirst().orElse(null);
        boolean extendable = now.isBefore(r.endsAt()) && r.creatorDeletedAt() == null && open == null;
        List<ExtensionView> quotes = new ArrayList<>();
        if (extendable) {
            for (int d : List.of(30, 60, 90)) {
                quotes.add(ExtensionView.of(quote(r, d, null, now)));
            }
        }
        return new BrandRights(r.jobId(), status(r, now), r.startsAt(), r.endsAt(), r.code() != null,
                r.codeSavedAt(), r.codeWipedAt() != null, AdRightsViews.periods(repo.periods(r.jobId()), ext),
                open == null ? null : ExtensionView.of(open), extendable, quotes);
    }

    private static Status status(Rights r, Instant now) {
        return now.isBefore(r.endsAt()) ? Status.RUNNING : Status.ENDED;
    }

    private static Map<String, Object> extensionPayload(Rights r, Extension e) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", r.jobId().toString());
        payload.put("creatorId", r.creatorId().toString());
        payload.put("extensionId", e.id().toString());
        payload.put("days", e.days());
        payload.put("creatorSharePaise", e.creatorSharePaise());
        payload.put("loofieFeePaise", e.loofieFeePaise());
        return payload;
    }

    private void event(Rights r, String type, Map<String, Object> payload, Instant now) {
        long version = jobs.find(r.jobId()).map(JobFacts.Facts::version).orElse(0L);
        outbox.enqueue(Outbox.JOB_STREAM, r.jobId().toString(), new EventEnvelope(Ids.newId(), type, 1, now,
                EventEnvelope.PRODUCER, r.jobId(), version, Ids.newId(), null, payload));
    }
}
