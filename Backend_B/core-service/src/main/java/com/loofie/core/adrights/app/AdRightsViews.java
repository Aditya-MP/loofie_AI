package com.loofie.core.adrights.app;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.loofie.core.adrights.infra.AdRightsRepository.Extension;
import com.loofie.core.adrights.infra.AdRightsRepository.Period;

/** What F13 screens receive. The code itself appears only in {@link Code}, after an audited reveal. */
public final class AdRightsViews {

    private AdRightsViews() {
    }

    /** RUNNING until the licence ends, ENDED after. */
    public enum Status { RUNNING, ENDED }

    /** {@code creatorSharePaise} is null for the original period (paid with the job) and set for a paid extension. */
    public record PeriodView(int seq, Instant startsAt, Instant endsAt, int days, String source, Long creatorSharePaise) {
    }

    public record ExtensionView(UUID id, int days, long creatorSharePaise, long loofieFeePaise, String status,
                                Instant requestedAt, Instant closedAt) {
        static ExtensionView of(Extension e) {
            return new ExtensionView(e.id(), e.days(), e.creatorSharePaise(), e.loofieFeePaise(), e.status(),
                    e.requestedAt(), e.closedAt());
        }
    }

    /**
     * G-C9, the creator's licence: "Licensed to {brandName} for paid ads until {endsAt}".
     *
     * @param brandName    the company's name; null if unknown
     * @param canPasteCode the licence runs, so a code can be pasted or replaced
     */
    public record CreatorLicence(UUID jobId, String brandName, String use, Status status, Instant startsAt,
                                 Instant endsAt, boolean codeSaved, Instant codeSavedAt, Instant codeDueAt,
                                 boolean canPasteCode, List<PeriodView> periods) {
    }

    public record CreatorPage(List<CreatorLicence> items, String next) {
    }

    /**
     * The brand's view of a job's ad rights. {@code codeSaved} only: the code is fetched with the audited reveal.
     *
     * @param canExtend     the admin may ask for an extension now (running, creator active, none open)
     * @param extensionQuote what each length would cost (creator's share + Loofie's fee; GST on the invoice)
     */
    public record BrandRights(UUID jobId, Status status, Instant startsAt, Instant endsAt, boolean codeSaved,
                              Instant codeSavedAt, boolean codeRemoved, List<PeriodView> periods,
                              ExtensionView openExtension, boolean canExtend, List<ExtensionView> extensionQuote) {
    }

    public record Code(String code, Instant savedAt, Instant usableUntil) {
    }

    public record OpsRights(UUID jobId, UUID creatorId, UUID brandOrgId, Status status, Instant startsAt,
                            Instant endsAt, boolean codeSaved, Instant codeSavedAt, String codeSavedRole,
                            Instant codeDueAt, Instant codeChasedAt, Instant expiryNoticeAt, Instant endedNoticeAt,
                            Instant codeWipedAt, Instant creatorDeletedAt, List<PeriodView> periods,
                            List<ExtensionView> extensions) {
    }

    public record MissingCode(UUID jobId, UUID creatorId, UUID brandOrgId, Instant codeDueAt, Instant endsAt,
                              boolean overdue, boolean chased) {
    }

    public record MissingPage(List<MissingCode> items, String next) {
    }

    static List<PeriodView> periods(List<Period> periods, List<Extension> extensions) {
        return periods.stream().map(p -> new PeriodView(p.seq(), p.startsAt(), p.endsAt(), p.days(), p.source(),
                p.extensionId() == null ? null : extensions.stream().filter(e -> e.id().equals(p.extensionId()))
                        .map(Extension::creatorSharePaise).findFirst().orElse(null))).toList();
    }
}
