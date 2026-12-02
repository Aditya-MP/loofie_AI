package com.loofie.core.adrights.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;

class AdRightsRulesTest {

    @Test
    void theCodeIsTakenAsInstagramShowsItWithoutSpacesAroundIt() {
        assertThat(AdRightsRules.code("  AbC123xyz\n")).isEqualTo("AbC123xyz");
        assertThat(AdRightsRules.code("a".repeat(256))).hasSize(256);
        assertThatThrownBy(() -> AdRightsRules.code(null)).isInstanceOf(TransitionGuardException.class);
        assertThatThrownBy(() -> AdRightsRules.code("abc12")).as("too short").isInstanceOf(
                TransitionGuardException.class);
        assertThatThrownBy(() -> AdRightsRules.code("a".repeat(257))).isInstanceOf(TransitionGuardException.class);
        assertThatThrownBy(() -> AdRightsRules.code("abc 123 xyz")).as("a sentence, not a code")
                .isInstanceOf(TransitionGuardException.class);
        assertThatThrownBy(() -> AdRightsRules.code("कोड१२३४५६")).isInstanceOf(TransitionGuardException.class);
    }

    @Test
    void aLicenceRunsWholeDaysFromItsStart() {
        Instant start = Instant.parse("2026-12-02T10:15:00Z");
        assertThat(AdRightsRules.end(start, 60)).isEqualTo(Instant.parse("2027-01-31T10:15:00Z"));
        assertThatThrownBy(() -> AdRightsRules.end(start, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void extensionsAre30_60or90Days() {
        assertThat(AdRightsRules.extensionDays(30)).isEqualTo(30);
        assertThat(AdRightsRules.extensionDays(90)).isEqualTo(90);
        assertThatThrownBy(() -> AdRightsRules.extensionDays(45)).hasMessageContaining("30, 60 or 90");
        assertThatThrownBy(() -> AdRightsRules.extensionDays(null)).hasMessageContaining("30, 60 or 90");
    }

    @Test
    void theCreatorsShareIsAPercentOfHerFeePer30DaysRoundedToThePaisa() {
        // Rs 5,000 fee, 30% per 30 days (the docs' suggestion): Rs 1,500 for 30 days, Rs 4,500 for 90.
        assertThat(AdRightsRules.creatorShare(500_000, 30, 30)).isEqualTo(150_000);
        assertThat(AdRightsRules.creatorShare(500_000, 30, 90)).isEqualTo(450_000);
        // Rs 3,333.33 fee: 999.999 -> 1000.00 (half up).
        assertThat(AdRightsRules.creatorShare(333_333, 30, 30)).isEqualTo(100_000);
        // Large fees do not overflow silently.
        assertThatThrownBy(() -> AdRightsRules.creatorShare(Long.MAX_VALUE / 2, 30, 90))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void loofiesFeeIsOnTopOfTheShare() {
        assertThat(AdRightsRules.loofieFee(150_000, 15)).isEqualTo(22_500);
        assertThat(AdRightsRules.loofieFee(3, 15)).as("0.45 paise rounds to 0").isZero();
        assertThat(AdRightsRules.loofieFee(150_000, 0)).isZero();
    }
}
