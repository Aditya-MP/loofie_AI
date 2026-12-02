package com.loofie.core.adrights.app;

import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.loofie.core.adrights.infra.AdRightsRepository;
import com.loofie.core.identity.app.PersonalDataHolder;

/**
 * Account deletion (plan decision 5). The licence is a contract Loofie sold, so a running one keeps its code until it
 * ends; then the code goes at once instead of 30 days later. Codes of licences that already ended go now, and no
 * extension can be asked for or paid any more.
 */
@Component
class AdRightsErasure implements PersonalDataHolder {

    private final AdRightsRepository repo;
    private final Clock clock;

    AdRightsErasure(AdRightsRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Override
    public void erase(UUID userId) {
        repo.creatorDeleted(userId, clock.instant());
    }
}
