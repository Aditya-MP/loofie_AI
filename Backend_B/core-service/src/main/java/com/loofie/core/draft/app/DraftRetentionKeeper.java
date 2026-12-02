package com.loofie.core.draft.app;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.loofie.core.adrights.domain.VideoRetention;
import com.loofie.core.draft.infra.DraftRepository;

/** F13 extensions keep the delivered videos longer (D9: the ad-rights period plus 30 days). */
@Component
class DraftRetentionKeeper implements VideoRetention {

    private final DraftRepository drafts;

    DraftRetentionKeeper(DraftRepository drafts) {
        this.drafts = drafts;
    }

    @Override
    public void keepUntil(UUID jobId, Instant until) {
        drafts.keepUntil(jobId, until);
    }
}
