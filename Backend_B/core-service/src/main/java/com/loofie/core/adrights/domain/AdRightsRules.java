package com.loofie.core.adrights.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;

/**
 * F13 rules that need no database: the ad code's shape, the licence dates and the G-B10 extension price.
 *
 * <p>The code's real format is not documented by Meta (checked 2026-12-02); until one real code is tested (plan G1),
 * anything Instagram could plausibly produce is accepted: 6-256 printable characters without spaces.
 */
public final class AdRightsRules {

    private static final Pattern CODE = Pattern.compile("^[\\x21-\\x7E]{6,256}$");

    /** G-B10: the brand may extend by these many days at a time. */
    public static final Set<Integer> EXTENSION_DAYS = Set.of(30, 60, 90);

    private AdRightsRules() {
    }

    /** The code as stored, or a refusal the creator can act on. */
    public static String code(String raw) {
        String c = raw == null ? "" : raw.strip();
        if (!CODE.matcher(c).matches()) {
            throw new TransitionGuardException("Paste the partnership ad code exactly as Instagram shows it "
                    + "(6-256 characters, no spaces)");
        }
        return c;
    }

    /** End of a licence that starts at {@code start} and runs {@code days} days. */
    public static Instant end(Instant start, int days) {
        if (days < 1) {
            throw new IllegalArgumentException("days must be at least 1");
        }
        return start.plus(Duration.ofDays(days));
    }

    public static int extensionDays(Integer days) {
        if (days == null || !EXTENSION_DAYS.contains(days)) {
            throw new TransitionGuardException("Extend by 30, 60 or 90 days");
        }
        return days;
    }

    /** What the creator is paid for an extension: {@code percent}% of her job fee per 30 days, rounded to the paisa. */
    public static long creatorShare(long creatorFeePaise, int percentPer30Days, int days) {
        if (creatorFeePaise < 0 || percentPer30Days < 1 || days < 1) {
            throw new IllegalArgumentException("fee >= 0, percent >= 1, days >= 1");
        }
        // fee * percent * days / (100 * 30), rounded half up, in exact integer maths.
        long num = Math.multiplyExact(Math.multiplyExact(creatorFeePaise, percentPer30Days), days);
        long den = 100L * 30L;
        return (num + den / 2) / den;
    }

    /** Loofie's fee on top of the creator's share, as for jobs, rounded to the paisa. */
    public static long loofieFee(long creatorSharePaise, int feePercent) {
        if (creatorSharePaise < 0 || feePercent < 0) {
            throw new IllegalArgumentException("share and percent must not be negative");
        }
        return (Math.multiplyExact(creatorSharePaise, feePercent) + 50) / 100;
    }
}
