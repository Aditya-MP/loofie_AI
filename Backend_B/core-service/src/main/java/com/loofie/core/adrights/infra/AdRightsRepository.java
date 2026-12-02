package com.loofie.core.adrights.infra;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** F13 tables: {@code job_ad_rights}, {@code ad_rights_periods}, {@code ad_rights_extensions}. */
@Repository
public class AdRightsRepository {

    public record Rights(UUID jobId, UUID creatorId, UUID brandOrgId, long creatorFeePaise, Instant startsAt,
                         Instant endsAt, String code, Instant codeSavedAt, UUID codeSavedBy, String codeSavedRole,
                         Instant codeDueAt, Instant codeChasedAt, Instant expiryNoticeAt, Instant endedNoticeAt,
                         Instant wipeAfter, Instant codeWipedAt, Instant creatorDeletedAt) {
    }

    public record Period(UUID jobId, int seq, Instant startsAt, Instant endsAt, int days, String source,
                         UUID extensionId) {
    }

    public record Extension(UUID id, UUID jobId, int days, long creatorSharePaise, long loofieFeePaise,
                            int percentPer30Days, String status, UUID requestedBy, Instant requestedAt,
                            Instant closedAt) {
    }

    /** One row a sweep step just marked: who to tell. */
    public record Due(UUID jobId, UUID creatorId, UUID brandOrgId, Instant endsAt, boolean creatorDeleted) {
    }

    private static final String RIGHTS = "SELECT job_id, creator_id, brand_org_id, creator_fee_paise, starts_at, ends_at, "
            + "code, code_saved_at, code_saved_by, code_saved_role, code_due_at, code_chased_at, expiry_notice_at, "
            + "ended_notice_at, wipe_after, code_wiped_at, creator_deleted_at FROM job_ad_rights";
    private static final String EXTENSION = "SELECT id, job_id, days, creator_share_paise, loofie_fee_paise, "
            + "percent_per_30_days, status, requested_by, requested_at, closed_at FROM ad_rights_extensions";
    private static final String DUE = " RETURNING r.job_id, r.creator_id, r.brand_org_id, r.ends_at, "
            + "r.creator_deleted_at";

    private final JdbcClient jdbc;

    public AdRightsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** False when the job already has its rights row (approval called twice). */
    public boolean insert(Rights r, Period first) {
        int n = jdbc.sql("""
                INSERT INTO job_ad_rights (job_id, creator_id, brand_org_id, creator_fee_paise, starts_at, ends_at,
                                           code_due_at, wipe_after, created_at, updated_at)
                VALUES (:job, :creator, :brand, :fee, :starts, :ends, :due, :wipe, :starts, :starts)
                ON CONFLICT (job_id) DO NOTHING""")
                .param("job", r.jobId()).param("creator", r.creatorId()).param("brand", r.brandOrgId())
                .param("fee", r.creatorFeePaise()).param("starts", ts(r.startsAt())).param("ends", ts(r.endsAt()))
                .param("due", ts(r.codeDueAt())).param("wipe", ts(r.wipeAfter())).update();
        if (n == 1) {
            addPeriod(first, r.startsAt());
        }
        return n == 1;
    }

    public Optional<Rights> find(UUID jobId) {
        return jdbc.sql(RIGHTS + " WHERE job_id = :job").param("job", jobId).query(AdRightsRepository::rights)
                .optional();
    }

    public Optional<Rights> findForUpdate(UUID jobId) {
        return jdbc.sql(RIGHTS + " WHERE job_id = :job FOR UPDATE").param("job", jobId)
                .query(AdRightsRepository::rights).optional();
    }

    /** A creator's licences, latest end first; keyset on (ends_at, job_id). */
    public List<Rights> forCreator(UUID creatorId, Instant beforeEnd, UUID beforeJob, int limit) {
        String after = beforeEnd == null ? "" : " AND (ends_at, job_id) < (:end, :job)";
        var spec = jdbc.sql(RIGHTS + " WHERE creator_id = :creator" + after + " ORDER BY ends_at DESC, job_id DESC "
                + "LIMIT :limit").param("creator", creatorId).param("limit", limit);
        if (beforeEnd != null) {
            spec = spec.param("end", ts(beforeEnd)).param("job", beforeJob);
        }
        return spec.query(AdRightsRepository::rights).list();
    }

    /** Stores or replaces the code; false once the code has been wiped. */
    public boolean saveCode(UUID jobId, String code, UUID by, String role, Instant at) {
        return jdbc.sql("UPDATE job_ad_rights SET code = :code, code_saved_at = :at, code_saved_by = :by, "
                        + "code_saved_role = :role, updated_at = :at WHERE job_id = :job AND code_wiped_at IS NULL")
                .param("code", code).param("at", ts(at)).param("by", by).param("role", role).param("job", jobId)
                .update() == 1;
    }

    public List<Period> periods(UUID jobId) {
        return jdbc.sql("SELECT job_id, seq, starts_at, ends_at, days, source, extension_id FROM ad_rights_periods "
                        + "WHERE job_id = :job ORDER BY seq")
                .param("job", jobId).query((rs, n) -> new Period(rs.getObject("job_id", UUID.class), rs.getInt("seq"),
                        instant(rs, "starts_at"), instant(rs, "ends_at"), rs.getInt("days"), rs.getString("source"),
                        rs.getObject("extension_id", UUID.class))).list();
    }

    public void addPeriod(Period p, Instant at) {
        jdbc.sql("INSERT INTO ad_rights_periods (job_id, seq, starts_at, ends_at, days, source, extension_id, created_at) "
                        + "VALUES (:job, :seq, :starts, :ends, :days, :source, :ext, :at)")
                .param("job", p.jobId()).param("seq", p.seq()).param("starts", ts(p.startsAt()))
                .param("ends", ts(p.endsAt())).param("days", p.days()).param("source", p.source())
                .param("ext", p.extensionId()).param("at", ts(at)).update();
    }

    /** Moves the licence end after a paid extension; the "ends in 7 days" notice is due again. */
    public void extend(UUID jobId, Instant newEnd, Instant wipeAfter, Instant at) {
        jdbc.sql("UPDATE job_ad_rights SET ends_at = :ends, wipe_after = :wipe, expiry_notice_at = NULL, "
                        + "updated_at = :at WHERE job_id = :job")
                .param("ends", ts(newEnd)).param("wipe", ts(wipeAfter)).param("at", ts(at)).param("job", jobId)
                .update();
    }

    // ---- extensions

    /** False when the job already has an open request. */
    public boolean insertExtension(Extension e) {
        return jdbc.sql("""
                INSERT INTO ad_rights_extensions (id, job_id, days, creator_share_paise, loofie_fee_paise,
                                                  percent_per_30_days, status, requested_by, requested_at)
                VALUES (:id, :job, :days, :share, :fee, :pct, 'REQUESTED', :by, :at)
                ON CONFLICT (job_id) WHERE status = 'REQUESTED' DO NOTHING""")
                .param("id", e.id()).param("job", e.jobId()).param("days", e.days())
                .param("share", e.creatorSharePaise()).param("fee", e.loofieFeePaise())
                .param("pct", e.percentPer30Days()).param("by", e.requestedBy()).param("at", ts(e.requestedAt()))
                .update() == 1;
    }

    public Optional<Extension> extension(UUID id) {
        return jdbc.sql(EXTENSION + " WHERE id = :id").param("id", id).query(AdRightsRepository::extension).optional();
    }

    public Optional<Extension> openExtension(UUID jobId) {
        return jdbc.sql(EXTENSION + " WHERE job_id = :job AND status = 'REQUESTED'").param("job", jobId)
                .query(AdRightsRepository::extension).optional();
    }

    public List<Extension> extensions(UUID jobId) {
        return jdbc.sql(EXTENSION + " WHERE job_id = :job ORDER BY requested_at").param("job", jobId)
                .query(AdRightsRepository::extension).list();
    }

    /** Closes an open request as PAID, WITHDRAWN or EXPIRED; false when it was not open any more. */
    public boolean closeExtension(UUID id, String status, Instant at) {
        return jdbc.sql("UPDATE ad_rights_extensions SET status = :status, closed_at = :at "
                        + "WHERE id = :id AND status = 'REQUESTED'")
                .param("status", status).param("at", ts(at)).param("id", id).update() == 1;
    }

    // ---- sweep steps: each marks a batch and returns it, in the caller's transaction (FOR UPDATE SKIP LOCKED, so
    // two instances never take the same row and a marked row is never sent again)

    /** (a) Code still missing after its due time, not chased yet, licence still running. */
    public List<Due> chase(Instant now, int limit) {
        return jdbc.sql("UPDATE job_ad_rights r SET code_chased_at = :now, updated_at = :now FROM ("
                        + "SELECT job_id FROM job_ad_rights WHERE code IS NULL AND code_chased_at IS NULL "
                        + "AND code_wiped_at IS NULL AND code_due_at <= :now AND ends_at > :now "
                        + "ORDER BY code_due_at LIMIT :limit FOR UPDATE SKIP LOCKED) d WHERE r.job_id = d.job_id" + DUE)
                .param("now", ts(now)).param("limit", limit).query(AdRightsRepository::due).list();
    }

    /** (b) The licence ends within {@code horizon} and nobody was told yet. */
    public List<Due> expiring(Instant now, Instant horizon, int limit) {
        return jdbc.sql("UPDATE job_ad_rights r SET expiry_notice_at = :now, updated_at = :now FROM ("
                        + "SELECT job_id FROM job_ad_rights WHERE expiry_notice_at IS NULL AND ended_notice_at IS NULL "
                        + "AND ends_at <= :horizon AND ends_at > :now ORDER BY ends_at LIMIT :limit "
                        + "FOR UPDATE SKIP LOCKED) d WHERE r.job_id = d.job_id" + DUE)
                .param("now", ts(now)).param("horizon", ts(horizon)).param("limit", limit)
                .query(AdRightsRepository::due).list();
    }

    /** (c) The licence ended: mark it and close any unpaid extension request. */
    public List<Due> ended(Instant now, int limit) {
        List<Due> due = jdbc.sql("UPDATE job_ad_rights r SET ended_notice_at = :now, "
                        + "expiry_notice_at = COALESCE(r.expiry_notice_at, :now), updated_at = :now FROM ("
                        + "SELECT job_id FROM job_ad_rights WHERE ended_notice_at IS NULL AND ends_at <= :now "
                        + "ORDER BY ends_at LIMIT :limit FOR UPDATE SKIP LOCKED) d WHERE r.job_id = d.job_id" + DUE)
                .param("now", ts(now)).param("limit", limit).query(AdRightsRepository::due).list();
        if (!due.isEmpty()) {
            jdbc.sql("UPDATE ad_rights_extensions SET status = 'EXPIRED', closed_at = :now "
                            + "WHERE status = 'REQUESTED' AND job_id IN (:jobs)")
                    .param("now", ts(now)).param("jobs", due.stream().map(Due::jobId).toList()).update();
        }
        return due;
    }

    /** (d) 30 days after the end (or at the end, after account deletion) the code is removed. */
    public int wipe(Instant now, int limit) {
        return jdbc.sql("UPDATE job_ad_rights r SET code = NULL, code_wiped_at = :now, updated_at = :now FROM ("
                        + "SELECT job_id FROM job_ad_rights WHERE code_wiped_at IS NULL AND wipe_after <= :now "
                        + "ORDER BY wipe_after LIMIT :limit FOR UPDATE SKIP LOCKED) d WHERE r.job_id = d.job_id")
                .param("now", ts(now)).param("limit", limit).update();
    }

    // ---- ops

    /** Codes still missing on running licences, most overdue first; keyset on (code_due_at, job_id). */
    public List<Rights> missingCodes(Instant now, Instant afterDue, UUID afterJob, int limit) {
        String after = afterDue == null ? "" : " AND (code_due_at, job_id) > (:due, :job)";
        var spec = jdbc.sql(RIGHTS + " WHERE code IS NULL AND code_wiped_at IS NULL AND ends_at > :now" + after
                + " ORDER BY code_due_at, job_id LIMIT :limit").param("now", ts(now)).param("limit", limit);
        if (afterDue != null) {
            spec = spec.param("due", ts(afterDue)).param("job", afterJob);
        }
        return spec.query(AdRightsRepository::rights).list();
    }

    /** Running licences whose code is overdue (the ops overview queue size). */
    public long overdueCodes(Instant now) {
        return jdbc.sql("SELECT count(*) FROM job_ad_rights WHERE code IS NULL AND code_wiped_at IS NULL "
                        + "AND code_due_at <= :now AND ends_at > :now")
                .param("now", ts(now)).query(Long.class).single();
    }

    // ---- account deletion (decision 5)

    /**
     * The creator's account is deleted: no more extensions, and each code is removed when its licence ends instead of
     * 30 days later. Codes of licences that already ended go now. Returns how many licences were touched.
     */
    public int creatorDeleted(UUID creatorId, Instant now) {
        jdbc.sql("UPDATE ad_rights_extensions SET status = 'EXPIRED', closed_at = :now WHERE status = 'REQUESTED' "
                        + "AND job_id IN (SELECT job_id FROM job_ad_rights WHERE creator_id = :creator)")
                .param("now", ts(now)).param("creator", creatorId).update();
        jdbc.sql("UPDATE job_ad_rights SET code = NULL, code_wiped_at = :now, creator_deleted_at = :now, "
                        + "updated_at = :now WHERE creator_id = :creator AND code_wiped_at IS NULL AND ends_at <= :now")
                .param("now", ts(now)).param("creator", creatorId).update();
        return jdbc.sql("UPDATE job_ad_rights SET creator_deleted_at = COALESCE(creator_deleted_at, :now), "
                        + "wipe_after = LEAST(wipe_after, ends_at), updated_at = :now "
                        + "WHERE creator_id = :creator AND code_wiped_at IS NULL")
                .param("now", ts(now)).param("creator", creatorId).update();
    }

    // ---- mapping

    private static Rights rights(ResultSet rs, int n) throws SQLException {
        return new Rights(rs.getObject("job_id", UUID.class), rs.getObject("creator_id", UUID.class),
                rs.getObject("brand_org_id", UUID.class), rs.getLong("creator_fee_paise"), instant(rs, "starts_at"),
                instant(rs, "ends_at"), rs.getString("code"), instant(rs, "code_saved_at"),
                rs.getObject("code_saved_by", UUID.class), rs.getString("code_saved_role"), instant(rs, "code_due_at"),
                instant(rs, "code_chased_at"), instant(rs, "expiry_notice_at"), instant(rs, "ended_notice_at"),
                instant(rs, "wipe_after"), instant(rs, "code_wiped_at"), instant(rs, "creator_deleted_at"));
    }

    private static Extension extension(ResultSet rs, int n) throws SQLException {
        return new Extension(rs.getObject("id", UUID.class), rs.getObject("job_id", UUID.class), rs.getInt("days"),
                rs.getLong("creator_share_paise"), rs.getLong("loofie_fee_paise"), rs.getInt("percent_per_30_days"),
                rs.getString("status"), rs.getObject("requested_by", UUID.class), instant(rs, "requested_at"),
                instant(rs, "closed_at"));
    }

    private static Due due(ResultSet rs, int n) throws SQLException {
        return new Due(rs.getObject("job_id", UUID.class), rs.getObject("creator_id", UUID.class),
                rs.getObject("brand_org_id", UUID.class), instant(rs, "ends_at"),
                rs.getObject("creator_deleted_at") != null);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
