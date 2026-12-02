package com.loofie.core.adrights.app;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.loofie.core.adrights.infra.AdRightsRepository;
import com.loofie.core.adrights.infra.AdRightsRepository.Due;
import com.loofie.core.common.LeaderLease;
import com.loofie.core.notification.app.NotificationService;

/**
 * F13 reminders, in four steps per run. Each step marks a batch and sends its notices in one transaction, so a notice
 * is sent exactly once even across restarts and several instances:
 * <ol>
 *   <li>the code is still missing 2 working days after approval: the creator is reminded, ops is told (plan G5);</li>
 *   <li>the licence ends in 7 days: brand and creator are told (Foundation correction 8: both sides);</li>
 *   <li>the licence ended: the brand is told to stop new ads with the video, the creator that she may turn the code
 *       off (Instagram keeps running ads already made: plan G3); an unpaid extension request expires;</li>
 *   <li>30 days after the end the code is removed, with the videos (F7 D9).</li>
 * </ol>
 */
@Component
public class AdRightsSweep {

    public record Result(int chased, int expiring, int ended, int wiped) {
        public boolean didWork() {
            return chased + expiring + ended + wiped > 0;
        }
    }

    private final AdRightsRepository repo;
    private final NotificationService notifications;
    private final TransactionTemplate tx;
    private final AdRightsProperties props;
    private final Clock clock;

    AdRightsSweep(AdRightsRepository repo, NotificationService notifications, TransactionTemplate tx,
                  AdRightsProperties props, Clock clock) {
        this.repo = repo;
        this.notifications = notifications;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** One batch of each step. */
    public Result runOnce() {
        Instant now = clock.instant();
        int n = props.batchSize();
        Integer chased = tx.execute(s -> {
            List<Due> due = repo.chase(now, n);
            for (Due d : due) {
                if (!d.creatorDeleted()) {
                    notifications.toCreator(d.creatorId(), AdRightsService.NOTICE_CODE_OVERDUE, d.jobId(),
                            Map.of("endsAt", d.endsAt().toString()), now);
                }
                notifications.toOps(AdRightsService.NOTICE_CODE_MISSING, d.jobId(), payload(d), now);
            }
            return due.size();
        });
        Integer expiring = tx.execute(s -> {
            List<Due> due = repo.expiring(now, now.plus(props.expiryNotice()), n);
            for (Due d : due) {
                Map<String, Object> p = Map.of("endsAt", d.endsAt().toString(), "canExtend", !d.creatorDeleted());
                notifications.toBrand(d.brandOrgId(), AdRightsService.NOTICE_EXPIRING, d.jobId(), p, now);
                if (!d.creatorDeleted()) {
                    notifications.toCreator(d.creatorId(), AdRightsService.NOTICE_EXPIRING, d.jobId(),
                            Map.of("endsAt", d.endsAt().toString()), now);
                }
            }
            return due.size();
        });
        Integer ended = tx.execute(s -> {
            List<Due> due = repo.ended(now, n);
            for (Due d : due) {
                notifications.toBrand(d.brandOrgId(), AdRightsService.NOTICE_ENDED, d.jobId(),
                        Map.of("endedAt", d.endsAt().toString()), now);
                if (!d.creatorDeleted()) {
                    notifications.toCreator(d.creatorId(), AdRightsService.NOTICE_ENDED, d.jobId(),
                            Map.of("endedAt", d.endsAt().toString()), now);
                }
            }
            return due.size();
        });
        Integer wiped = tx.execute(s -> repo.wipe(now, n));
        return new Result(chased == null ? 0 : chased, expiring == null ? 0 : expiring, ended == null ? 0 : ended,
                wiped == null ? 0 : wiped);
    }

    private static Map<String, Object> payload(Due d) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("creatorId", d.creatorId().toString());
        p.put("endsAt", d.endsAt().toString());
        return p;
    }

    /** On the instance holding the "ad-rights" lease; off with the other clocks ({@code loofie.timers.enabled=false}). */
    @Component
    @ConditionalOnProperty(name = "loofie.timers.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduler {

        private static final Logger log = LoggerFactory.getLogger(AdRightsSweep.class);
        private static final int MAX_ROUNDS = 20;

        private final AdRightsSweep sweep;
        private final LeaderLease lease;

        Scheduler(AdRightsSweep sweep, LeaderLease lease) {
            this.sweep = sweep;
            this.lease = lease;
        }

        @Scheduled(fixedDelayString = "${loofie.ad-rights.interval:10m}", initialDelayString = "2m")
        void run() {
            try {
                for (int round = 0; round < MAX_ROUNDS && !Thread.currentThread().isInterrupted(); round++) {
                    if (!lease.tryAcquire("ad-rights", Duration.ofMinutes(5))) {
                        return;
                    }
                    Result r = sweep.runOnce();
                    if (!r.didWork()) {
                        return;
                    }
                    log.info("Ad rights: {} codes chased, {} ending soon, {} ended, {} codes removed", r.chased(),
                            r.expiring(), r.ended(), r.wiped());
                }
            } catch (RuntimeException e) {
                log.warn("Ad rights sweep failed: {}", e.toString());
            }
        }
    }
}
