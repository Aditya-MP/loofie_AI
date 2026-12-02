package com.loofie.core.adrights.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * What F13 needs from F7 videos (implemented by the draft package, so ad rights never read draft tables): when the
 * licence is extended, the delivered videos are kept for the new period plus 30 days (F7 D9).
 */
public interface VideoRetention {

    /** Keep the job's delivered videos at least until {@code until}. Runs in the caller's transaction. */
    void keepUntil(UUID jobId, Instant until);
}
