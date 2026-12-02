package com.loofie.core.address.app;

import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.loofie.core.address.infra.AddressRepository;
import com.loofie.core.common.LeaderLease;

/** Wipes job delivery addresses whose time has come: 30 days after receipt, or when the job ended (G-X1 decision 4). */
@Component
public class AddressSweep {

    private final AddressRepository repo;
    private final TransactionTemplate tx;
    private final AddressProperties props;
    private final Clock clock;

    AddressSweep(AddressRepository repo, TransactionTemplate tx, AddressProperties props, Clock clock) {
        this.repo = repo;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** One batch; returns how many copies were wiped. */
    public int runOnce() {
        Integer n = tx.execute(s -> repo.wipeDue(clock.instant(), props.batchSize()));
        return n == null ? 0 : n;
    }

    /** On the instance holding the "address-wipe" lease; off with the other clocks. */
    @Component
    @ConditionalOnProperty(name = "loofie.timers.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduler {

        private static final Logger log = LoggerFactory.getLogger(AddressSweep.class);

        private final AddressSweep sweep;
        private final LeaderLease lease;

        Scheduler(AddressSweep sweep, LeaderLease lease) {
            this.sweep = sweep;
            this.lease = lease;
        }

        @Scheduled(fixedDelayString = "${loofie.privacy.interval:30m}", initialDelayString = "3m")
        void run() {
            try {
                for (int round = 0; round < 20 && !Thread.currentThread().isInterrupted(); round++) {
                    if (!lease.tryAcquire("address-wipe", Duration.ofMinutes(5))) {
                        return;
                    }
                    int n = sweep.runOnce();
                    if (n == 0) {
                        return;
                    }
                    log.info("Delivery addresses: {} wiped", n);
                }
            } catch (RuntimeException e) {
                log.warn("Delivery address sweep failed: {}", e.toString());
            }
        }
    }
}
