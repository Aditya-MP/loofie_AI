package com.loofie.core.address.app;

import java.time.Clock;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.loofie.core.address.infra.AddressRepository;
import com.loofie.core.identity.app.PersonalDataHolder;

/** Account deletion: her saved address goes, and every job copy is wiped (deletion is refused while jobs are active). */
@Component
class AddressErasure implements PersonalDataHolder {

    private final AddressRepository repo;
    private final Clock clock;

    AddressErasure(AddressRepository repo, Clock clock) {
        this.repo = repo;
        this.clock = clock;
    }

    @Override
    public void erase(UUID userId) {
        repo.deleteSaved(userId);
        repo.wipeCreator(userId, clock.instant());
    }
}
