-- F13 query plans on adrights-seed.sql (500k licences). Each sweep step runs inside a rolled-back transaction, so the
-- seed stays reusable. Look for: index scans on the partial indexes, no Seq Scan on job_ad_rights.
SET search_path = core_test;
\timing on

\echo '== A1 licence by job (every screen)'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM job_ad_rights
WHERE job_id = (SELECT job_id FROM job_ad_rights ORDER BY job_id OFFSET 250000 LIMIT 1);

\echo '== A2 creator licence list (first page, 20)'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM job_ad_rights
WHERE creator_id = '00000000-0000-4000-9000-000000000042' ORDER BY ends_at DESC, job_id DESC LIMIT 20;

\echo '== A3 periods + extensions of one job'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM ad_rights_periods WHERE job_id =
    (SELECT job_id FROM ad_rights_extensions LIMIT 1) ORDER BY seq;
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM ad_rights_extensions WHERE job_id =
    (SELECT job_id FROM ad_rights_extensions LIMIT 1) ORDER BY requested_at;

\echo '== A4 ops missing-code queue (page of 50)'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM job_ad_rights
WHERE code IS NULL AND code_wiped_at IS NULL AND ends_at > now() ORDER BY code_due_at, job_id LIMIT 50;

\echo '== A5 ops overview: overdue codes count'
EXPLAIN (ANALYZE, BUFFERS) SELECT count(*) FROM job_ad_rights
WHERE code IS NULL AND code_wiped_at IS NULL AND code_due_at <= now() AND ends_at > now();

BEGIN;
\echo '== S1 sweep (a) chase, batch 200'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_ad_rights r SET code_chased_at = now(), updated_at = now() FROM (
    SELECT job_id FROM job_ad_rights WHERE code IS NULL AND code_chased_at IS NULL AND code_wiped_at IS NULL
    AND code_due_at <= now() AND ends_at > now() ORDER BY code_due_at LIMIT 200 FOR UPDATE SKIP LOCKED) d
WHERE r.job_id = d.job_id RETURNING r.job_id;
\echo '== S2 sweep (b) ending in 7 days, batch 200'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_ad_rights r SET expiry_notice_at = now(), updated_at = now() FROM (
    SELECT job_id FROM job_ad_rights WHERE expiry_notice_at IS NULL AND ended_notice_at IS NULL
    AND ends_at <= now() + interval '7 days' AND ends_at > now() ORDER BY ends_at LIMIT 200 FOR UPDATE SKIP LOCKED) d
WHERE r.job_id = d.job_id RETURNING r.job_id;
\echo '== S3 sweep (c) ended, batch 200'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_ad_rights r SET ended_notice_at = now(),
    expiry_notice_at = COALESCE(r.expiry_notice_at, now()), updated_at = now() FROM (
    SELECT job_id FROM job_ad_rights WHERE ended_notice_at IS NULL AND ends_at <= now()
    ORDER BY ends_at LIMIT 200 FOR UPDATE SKIP LOCKED) d
WHERE r.job_id = d.job_id RETURNING r.job_id;
\echo '== S4 sweep (d) wipe, batch 200'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_ad_rights r SET code = NULL, code_wiped_at = now(), updated_at = now() FROM (
    SELECT job_id FROM job_ad_rights WHERE code_wiped_at IS NULL AND wipe_after <= now()
    ORDER BY wipe_after LIMIT 200 FOR UPDATE SKIP LOCKED) d
WHERE r.job_id = d.job_id;
\echo '== S5 an idle sweep step (nothing due): must cost next to nothing'
EXPLAIN (ANALYZE, BUFFERS) SELECT job_id FROM job_ad_rights WHERE ended_notice_at IS NULL
    AND ends_at <= now() - interval '400 days' ORDER BY ends_at LIMIT 200;
ROLLBACK;

\echo '== D1 account deletion: one creator''s licences'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_ad_rights SET creator_deleted_at = now(), wipe_after = LEAST(wipe_after, ends_at)
WHERE creator_id = '00000000-0000-4000-9000-000000000042' AND code_wiped_at IS NULL;
ROLLBACK;
