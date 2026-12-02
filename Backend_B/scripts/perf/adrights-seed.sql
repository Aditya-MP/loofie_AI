-- F13 ad rights on top of load-data.sql: 500,000 licences (half the jobs), 20,000 creators, approvals spread over
-- the last 300 days with 30/60/90-day licences (measured: ~100k running, ~350k past the 30-day tail with the code
-- removed); 85% with a code, the rest missing (most chased already); 5% extended once. Plus 1,000 rows due for each reminder step right now, so the
-- sweep's batch time can be measured. About 1-2 minutes.
SET search_path = core_test;
SET statement_timeout = 0;
\timing on

ALTER TABLE ad_rights_periods DISABLE TRIGGER ad_rights_periods_no_truncate;
TRUNCATE ad_rights_periods, ad_rights_extensions, job_ad_rights;
ALTER TABLE ad_rights_periods ENABLE TRIGGER ad_rights_periods_no_truncate;

CREATE TEMP TABLE seed AS
SELECT j.id AS job_id, j.brand_org_id, j.creator_fee_paise, row_number() OVER () AS n,
       now() - (random() * interval '300 days') AS starts_at,
       (ARRAY[30, 60, 90])[1 + floor(random() * 3)::int] AS days
FROM (SELECT id, brand_org_id, creator_fee_paise FROM jobs ORDER BY id LIMIT 500000) j;

INSERT INTO job_ad_rights (job_id, creator_id, brand_org_id, creator_fee_paise, starts_at, ends_at, code,
                           code_saved_at, code_saved_by, code_saved_role, code_due_at, code_chased_at,
                           expiry_notice_at, ended_notice_at, wipe_after, code_wiped_at, created_at, updated_at)
SELECT s.job_id,
       ('00000000-0000-4000-9000-' || lpad((s.n % 20000)::text, 12, '0'))::uuid,
       s.brand_org_id, s.creator_fee_paise, s.starts_at, e.ends_at,
       CASE WHEN has_code AND NOT wiped THEN 'PAC-' || substr(md5(s.job_id::text), 1, 20) END,
       CASE WHEN has_code THEN s.starts_at + interval '1 day' END,
       CASE WHEN has_code THEN ('00000000-0000-4000-9000-' || lpad((s.n % 20000)::text, 12, '0'))::uuid END,
       CASE WHEN has_code THEN 'CREATOR' END,
       s.starts_at + interval '2 days',
       CASE WHEN NOT has_code AND s.starts_at + interval '2 days' < now() THEN s.starts_at + interval '2 days' END,
       CASE WHEN e.ends_at - interval '7 days' < now() THEN e.ends_at - interval '7 days' END,
       CASE WHEN e.ends_at < now() THEN e.ends_at END,
       e.ends_at + interval '30 days',
       CASE WHEN wiped THEN e.ends_at + interval '30 days' END,
       s.starts_at, now()
FROM seed s
CROSS JOIN LATERAL (SELECT s.starts_at + make_interval(days => s.days) AS ends_at) e
CROSS JOIN LATERAL (SELECT (s.n % 100) < 85 AS has_code,
                           e.ends_at + interval '30 days' < now() AS wiped) f;
ANALYZE job_ad_rights;

INSERT INTO ad_rights_periods (job_id, seq, starts_at, ends_at, days, source, created_at)
SELECT job_id, 1, starts_at, ends_at, (extract(epoch FROM ends_at - starts_at) / 86400)::int, 'ORIGINAL', starts_at
FROM job_ad_rights;

-- 5% extended once (the period table is append-only; the row's end is already the original end, fine for plans).
INSERT INTO ad_rights_extensions (id, job_id, days, creator_share_paise, loofie_fee_paise, percent_per_30_days,
                                  status, requested_by, requested_at, closed_at)
SELECT gen_random_uuid(), job_id, 30, 150000, 22500, 30, 'PAID', brand_org_id, ends_at - interval '5 days',
       ends_at - interval '4 days'
FROM job_ad_rights WHERE (abs(hashtext(job_id::text)) % 100) < 5;
ANALYZE ad_rights_periods;
ANALYZE ad_rights_extensions;

-- 1,000 rows due for each sweep step now.
UPDATE job_ad_rights SET code = NULL, code_saved_at = NULL, code_saved_by = NULL, code_saved_role = NULL,
       code_chased_at = NULL, code_due_at = now() - interval '1 hour', ends_at = now() + interval '20 days',
       expiry_notice_at = NULL, ended_notice_at = NULL, wipe_after = now() + interval '50 days', code_wiped_at = NULL
WHERE job_id IN (SELECT job_id FROM job_ad_rights ORDER BY job_id OFFSET 0 LIMIT 1000);
UPDATE job_ad_rights SET ends_at = now() + interval '3 days', expiry_notice_at = NULL, ended_notice_at = NULL,
       wipe_after = now() + interval '33 days', code_wiped_at = NULL
WHERE job_id IN (SELECT job_id FROM job_ad_rights ORDER BY job_id OFFSET 1000 LIMIT 1000);
UPDATE job_ad_rights SET starts_at = now() - interval '31 days', ends_at = now() - interval '1 hour', ended_notice_at = NULL,
       wipe_after = now() + interval '29 days', code_wiped_at = NULL
WHERE job_id IN (SELECT job_id FROM job_ad_rights ORDER BY job_id OFFSET 2000 LIMIT 1000);
UPDATE job_ad_rights SET starts_at = now() - interval '61 days', ends_at = now() - interval '31 days', ended_notice_at = now() - interval '31 days',
       expiry_notice_at = now() - interval '38 days', wipe_after = now() - interval '1 hour', code_wiped_at = NULL
WHERE job_id IN (SELECT job_id FROM job_ad_rights ORDER BY job_id OFFSET 3000 LIMIT 1000);
ANALYZE job_ad_rights;

SELECT count(*) AS licences, count(*) FILTER (WHERE ends_at > now()) AS running,
       count(*) FILTER (WHERE code IS NULL AND code_wiped_at IS NULL AND ends_at > now()) AS missing_running,
       count(*) FILTER (WHERE code_wiped_at IS NOT NULL) AS wiped
FROM job_ad_rights;
