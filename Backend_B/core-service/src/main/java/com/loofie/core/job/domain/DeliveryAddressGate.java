package com.loofie.core.job.domain;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * What the job engine needs from G-X1 delivery addresses (implemented by the address package, so the engine never
 * reads its tables). All calls run in the engine's transaction.
 */
public interface DeliveryAddressGate {

    /** City, state code and PIN: what the delivery screen shows everyone in scope. */
    record Masked(String city, String stateCode, String pincode) {
    }

    /** This creator confirmed a delivery address (with consent) for this job: ACCEPT on a physical job needs it. */
    boolean confirmed(UUID jobId, UUID creatorId);

    /** She left the job (declined, replaced, withdrew, released, refunded, cancelled): her copy goes now. */
    void creatorLeft(UUID jobId, UUID creatorId, Instant at);

    /** The product arrived: the job's copy goes 30 days later (plan decision 4). */
    void productReceived(UUID jobId, Instant at);

    /** The job ended (closed, refunded, cancelled): a copy not already timed goes now. */
    void jobEnded(UUID jobId, Instant at);

    /** The current creator's address for this job, masked; empty when none. */
    Optional<Masked> masked(UUID jobId, UUID creatorId);
}
