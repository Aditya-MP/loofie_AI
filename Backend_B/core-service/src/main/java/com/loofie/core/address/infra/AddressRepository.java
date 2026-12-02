package com.loofie.core.address.infra;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** G-X1 tables: {@code creator_saved_addresses}, {@code job_delivery_addresses}. Sealed values only; no plain lines. */
@Repository
public class AddressRepository {

    public record Saved(UUID creatorId, byte[] sealed, String keyId, Instant updatedAt) {
    }

    /** A job copy; {@code sealed} is null once wiped. */
    public record JobCopy(UUID jobId, UUID creatorId, UUID brandOrgId, byte[] sealed, String keyId, String city,
                          String stateCode, String pincode, String consentVersion, Instant consentedAt,
                          Instant updatedAt, Instant wipeAfter, Instant wipedAt) {
    }

    private static final String COPY = "SELECT job_id, creator_id, brand_org_id, sealed, key_id, city, state_code, pincode, "
            + "consent_version, consented_at, updated_at, wipe_after, wiped_at FROM job_delivery_addresses";

    private final JdbcClient jdbc;

    public AddressRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---- saved (pre-fill)

    public Optional<Saved> saved(UUID creatorId) {
        return jdbc.sql("SELECT creator_id, sealed, key_id, updated_at FROM creator_saved_addresses WHERE creator_id = :c")
                .param("c", creatorId).query((rs, n) -> new Saved(rs.getObject("creator_id", UUID.class),
                        rs.getBytes("sealed"), rs.getString("key_id"), instant(rs, "updated_at"))).optional();
    }

    public void save(UUID creatorId, byte[] sealed, String keyId, Instant at) {
        jdbc.sql("""
                INSERT INTO creator_saved_addresses (creator_id, sealed, key_id, updated_at) VALUES (:c, :s, :k, :at)
                ON CONFLICT (creator_id) DO UPDATE SET sealed = :s, key_id = :k, updated_at = :at""")
                .param("c", creatorId).param("s", sealed).param("k", keyId).param("at", ts(at)).update();
    }

    public int deleteSaved(UUID creatorId) {
        return jdbc.sql("DELETE FROM creator_saved_addresses WHERE creator_id = :c").param("c", creatorId).update();
    }

    // ---- job copies

    public Optional<JobCopy> copy(UUID jobId, UUID creatorId) {
        return jdbc.sql(COPY + " WHERE job_id = :j AND creator_id = :c").param("j", jobId).param("c", creatorId)
                .query(AddressRepository::copy).optional();
    }

    /** Insert or replace this creator's copy for the job (a confirmation again after a wipe starts it afresh). */
    public void upsertCopy(JobCopy c) {
        jdbc.sql("""
                INSERT INTO job_delivery_addresses (job_id, creator_id, brand_org_id, sealed, key_id, city, state_code,
                    pincode, consent_version, consented_at, updated_at)
                VALUES (:j, :c, :b, :s, :k, :city, :st, :pin, :cv, :at, :at)
                ON CONFLICT (job_id, creator_id) DO UPDATE SET brand_org_id = :b, sealed = :s, key_id = :k,
                    city = :city, state_code = :st, pincode = :pin, consent_version = :cv, consented_at = :at,
                    updated_at = :at, wipe_after = NULL, wiped_at = NULL""")
                .param("j", c.jobId()).param("c", c.creatorId()).param("b", c.brandOrgId()).param("s", c.sealed())
                .param("k", c.keyId()).param("city", c.city()).param("st", c.stateCode()).param("pin", c.pincode())
                .param("cv", c.consentVersion()).param("at", ts(c.consentedAt())).update();
    }

    public boolean confirmed(UUID jobId, UUID creatorId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM job_delivery_addresses WHERE job_id = :j AND creator_id = :c "
                        + "AND wiped_at IS NULL)")
                .param("j", jobId).param("c", creatorId).query(Boolean.class).single();
    }

    /** Clears one creator's copy now (she left the job). */
    public int wipe(UUID jobId, UUID creatorId, Instant at) {
        return jdbc.sql(WIPE + " WHERE job_id = :j AND creator_id = :c AND wiped_at IS NULL")
                .param("j", jobId).param("c", creatorId).param("at", ts(at)).update();
    }

    /** Receipt: the live copies of the job go at {@code wipeAfter} (a later receipt, after a reship, moves it on). */
    public int wipeAfter(UUID jobId, Instant wipeAfter) {
        return jdbc.sql("UPDATE job_delivery_addresses SET wipe_after = GREATEST(COALESCE(wipe_after, :w), :w) "
                        + "WHERE job_id = :j AND wiped_at IS NULL")
                .param("w", ts(wipeAfter)).param("j", jobId).update();
    }

    /** The job ended: copies without a time yet go at {@code at} (next sweep). */
    public int ended(UUID jobId, Instant at) {
        return jdbc.sql("UPDATE job_delivery_addresses SET wipe_after = :at WHERE job_id = :j AND wiped_at IS NULL "
                        + "AND wipe_after IS NULL")
                .param("at", ts(at)).param("j", jobId).update();
    }

    /** Sweep: copies whose time has come, oldest first, in small batches. */
    public int wipeDue(Instant now, int limit) {
        return jdbc.sql(WIPE + " WHERE (job_id, creator_id) IN (SELECT job_id, creator_id FROM job_delivery_addresses "
                        + "WHERE wiped_at IS NULL AND wipe_after IS NOT NULL AND wipe_after <= :at "
                        + "ORDER BY wipe_after LIMIT :limit FOR UPDATE SKIP LOCKED)")
                .param("at", ts(now)).param("limit", limit).update();
    }

    /** Account deletion: every copy of hers goes now. */
    public int wipeCreator(UUID creatorId, Instant at) {
        return jdbc.sql(WIPE + " WHERE creator_id = :c AND wiped_at IS NULL").param("c", creatorId)
                .param("at", ts(at)).update();
    }

    private static final String WIPE = "UPDATE job_delivery_addresses SET sealed = NULL, key_id = NULL, city = NULL, "
            + "state_code = NULL, pincode = NULL, wiped_at = :at, updated_at = :at";

    private static JobCopy copy(ResultSet rs, int n) throws SQLException {
        return new JobCopy(rs.getObject("job_id", UUID.class), rs.getObject("creator_id", UUID.class),
                rs.getObject("brand_org_id", UUID.class), rs.getBytes("sealed"), rs.getString("key_id"),
                rs.getString("city"), rs.getString("state_code"), rs.getString("pincode"),
                rs.getString("consent_version"), instant(rs, "consented_at"), instant(rs, "updated_at"),
                instant(rs, "wipe_after"), instant(rs, "wiped_at"));
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
