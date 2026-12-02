package com.loofie.core.adrights.app;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code loofie.ad-rights}: F13 settings. The extension price is a setting, not code (plan decision 10): the pilot
 * tests it ([TEST] in Loofie_User_Journeys G-B10).
 *
 * @param extensionPercentPer30Days the creator's share of an extension, as % of her job fee per 30 days (docs: 30)
 * @param loofieFeePercent          Loofie's fee on top of the creator's share, as for jobs (15)
 * @param codeDueWorkingDays        the creator pastes the code within this many working days of approval (2)
 * @param expiryNotice              brand and creator are told this long before the licence ends (7 days)
 * @param keepCodeAfterEnd          the code is removed this long after the licence ends, with the videos (30 days)
 * @param batchSize                 rows per sweep step and run
 */
@ConfigurationProperties("loofie.ad-rights")
public record AdRightsProperties(Integer extensionPercentPer30Days, Integer loofieFeePercent, Integer codeDueWorkingDays,
                                 Duration expiryNotice, Duration keepCodeAfterEnd, Integer batchSize) {

    public AdRightsProperties {
        extensionPercentPer30Days = extensionPercentPer30Days == null ? 30 : extensionPercentPer30Days;
        loofieFeePercent = loofieFeePercent == null ? 15 : loofieFeePercent;
        codeDueWorkingDays = codeDueWorkingDays == null ? 2 : codeDueWorkingDays;
        expiryNotice = expiryNotice == null ? Duration.ofDays(7) : expiryNotice;
        keepCodeAfterEnd = keepCodeAfterEnd == null ? Duration.ofDays(30) : keepCodeAfterEnd;
        batchSize = batchSize == null ? 200 : batchSize;
        if (extensionPercentPer30Days < 1 || extensionPercentPer30Days > 200) {
            throw new IllegalArgumentException("loofie.ad-rights.extension-percent-per-30-days must be 1-200");
        }
        if (loofieFeePercent < 0 || loofieFeePercent > 100) {
            throw new IllegalArgumentException("loofie.ad-rights.loofie-fee-percent must be 0-100");
        }
        if (codeDueWorkingDays < 1 || codeDueWorkingDays > 20) {
            throw new IllegalArgumentException("loofie.ad-rights.code-due-working-days must be 1-20");
        }
        if (batchSize < 1 || batchSize > 5000) {
            throw new IllegalArgumentException("loofie.ad-rights.batch-size must be 1-5000");
        }
    }
}
