package com.loofie.core.draft.app;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.loofie.core.adrights.app.AdRightsService;
import com.loofie.core.draft.infra.BriefRepository;
import com.loofie.core.draft.infra.DraftRepository;
import com.loofie.core.job.domain.DraftGate;

/** Answers the engine's questions about videos (the job package never reads draft tables). */
@Component
class DraftGateAdapter implements DraftGate {

    private final DraftRepository drafts;
    private final BriefRepository briefs;
    private final AdRightsService adRights;

    DraftGateAdapter(DraftRepository drafts, BriefRepository briefs, AdRightsService adRights) {
        this.drafts = drafts;
        this.briefs = briefs;
        this.adRights = adRights;
    }

    @Override
    public Optional<Instant> deliverable(UUID jobId, UUID draftId) {
        return drafts.deliverable(jobId, draftId);
    }

    @Override
    public boolean inFlightSince(UUID jobId, Instant deadline) {
        return drafts.inFlightSince(jobId, deadline);
    }

    /**
     * D9: the delivered videos are kept for the ad-rights period plus 30 days. F13: when the brief includes ad rights,
     * the licence starts now and the creator is asked for the partnership ad code.
     */
    @Override
    public void approved(UUID jobId, Instant at) {
        Integer adRightsDays = adRightsDays(jobId);
        int days = adRightsDays == null ? DraftRules.DEFAULT_AD_RIGHTS_DAYS : adRightsDays;
        drafts.approved(jobId, at, at.plus(java.time.Duration.ofDays(days)).plus(DraftRules.AFTER_AD_RIGHTS));
        UUID creatorId = drafts.current(jobId).filter(d -> d.approvedAt() != null).map(DraftRepository.Draft::creatorId)
                .orElse(null);
        adRights.startOnApproval(jobId, creatorId, adRightsDays, at);
    }

    @Override
    public boolean briefIncludesAdRights(UUID jobId) {
        return adRightsDays(jobId) != null;
    }

    private Integer adRightsDays(UUID jobId) {
        return briefs.find(jobId).map(s -> s.brief().adRightsDays()).orElse(null);
    }
}
