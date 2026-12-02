package com.loofie.core.address.app;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.loofie.core.address.infra.AddressRepository;
import com.loofie.core.job.domain.DeliveryAddressGate;

/** Answers the job engine about delivery addresses (the engine never reads address tables). */
@Component
class AddressGateAdapter implements DeliveryAddressGate {

    private final AddressRepository repo;
    private final AddressProperties props;

    AddressGateAdapter(AddressRepository repo, AddressProperties props) {
        this.repo = repo;
        this.props = props;
    }

    @Override
    public boolean confirmed(UUID jobId, UUID creatorId) {
        return repo.confirmed(jobId, creatorId);
    }

    @Override
    public void creatorLeft(UUID jobId, UUID creatorId, Instant at) {
        repo.wipe(jobId, creatorId, at);
    }

    @Override
    public void productReceived(UUID jobId, Instant at) {
        repo.wipeAfter(jobId, at.plus(props.keepAfterReceipt()));
    }

    @Override
    public void jobEnded(UUID jobId, Instant at) {
        repo.ended(jobId, at);
    }

    @Override
    public Optional<Masked> masked(UUID jobId, UUID creatorId) {
        if (creatorId == null) {
            return Optional.empty();
        }
        return repo.copy(jobId, creatorId).filter(c -> c.wipedAt() == null)
                .map(c -> new Masked(c.city(), c.stateCode(), c.pincode()));
    }
}
