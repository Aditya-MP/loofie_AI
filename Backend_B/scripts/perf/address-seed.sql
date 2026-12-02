-- G-X1 delivery addresses on top of load-data.sql: one job copy per assignment (~1M) except on invited jobs (the load
-- test confirms those itself). Sealed parts are random bytes under key id 'seed' (nothing to decrypt: plans only).
-- Mix: 80% already wiped (old jobs), 15% received and waiting out their 30 days, 5% live with no wipe time yet; plus
-- 1,000 copies due for the wipe sweep now. About 1-3 minutes.
SET search_path = core_test;
SET statement_timeout = 0;
\timing on

TRUNCATE job_delivery_addresses, creator_saved_addresses;

INSERT INTO job_delivery_addresses (job_id, creator_id, brand_org_id, sealed, key_id, city, state_code, pincode,
                                    consent_version, consented_at, updated_at, wipe_after, wiped_at)
SELECT a.job_id, a.creator_id, j.brand_org_id,
       CASE WHEN w.kind = 'wiped' THEN NULL ELSE decode(md5(a.id::text) || md5(a.job_id::text), 'hex') END,
       CASE WHEN w.kind = 'wiped' THEN NULL ELSE 'seed' END,
       CASE WHEN w.kind = 'wiped' THEN NULL ELSE 'Pune' END,
       CASE WHEN w.kind = 'wiped' THEN NULL ELSE 'MH' END,
       CASE WHEN w.kind = 'wiped' THEN NULL ELSE '4110' || lpad((abs(hashtext(a.id::text)) % 100)::text, 2, '0') END,
       'seed', a.opened_at, a.opened_at,
       CASE WHEN w.kind = 'received' THEN now() + (random() * 30) * interval '1 day'
            WHEN w.kind = 'wiped' THEN a.opened_at + interval '40 days' END,
       CASE WHEN w.kind = 'wiped' THEN a.opened_at + interval '40 days' END
FROM assignments a
JOIN jobs j ON j.id = a.job_id
CROSS JOIN LATERAL (SELECT CASE WHEN abs(hashtext(a.job_id::text)) % 100 < 80 THEN 'wiped'
                                WHEN abs(hashtext(a.job_id::text)) % 100 < 95 THEN 'received'
                                ELSE 'live' END AS kind) w
WHERE j.status <> 'CREATOR_INVITED' AND NOT j.digital_only;
ANALYZE job_delivery_addresses;

-- 1,000 received copies due for the sweep now.
UPDATE job_delivery_addresses SET wipe_after = now() - interval '1 minute'
WHERE (job_id, creator_id) IN (SELECT job_id, creator_id FROM job_delivery_addresses WHERE wiped_at IS NULL
                               AND wipe_after IS NOT NULL ORDER BY job_id LIMIT 1000);
ANALYZE job_delivery_addresses;

SELECT count(*) AS copies, count(*) FILTER (WHERE wiped_at IS NULL) AS live,
       count(*) FILTER (WHERE wiped_at IS NULL AND wipe_after <= now()) AS due_now
FROM job_delivery_addresses;
