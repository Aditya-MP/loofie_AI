-- G-X1 query plans on address-seed.sql (~1M job copies). Writes run in rolled-back transactions.
SET search_path = core_test;
\timing on

\echo '== X1 one job copy (reveal, delivery screen, creator screen)'
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM job_delivery_addresses
WHERE (job_id, creator_id) = (SELECT job_id, creator_id FROM job_delivery_addresses WHERE wiped_at IS NULL LIMIT 1);

\echo '== X2 accept guard: confirmed?'
EXPLAIN (ANALYZE, BUFFERS) SELECT EXISTS (SELECT 1 FROM job_delivery_addresses
WHERE job_id = (SELECT job_id FROM job_delivery_addresses LIMIT 1)
  AND creator_id = (SELECT creator_id FROM job_delivery_addresses LIMIT 1) AND wiped_at IS NULL);

BEGIN;
\echo '== X3 wipe sweep, batch of 500'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_delivery_addresses SET sealed = NULL, key_id = NULL, city = NULL,
    state_code = NULL, pincode = NULL, wiped_at = now(), updated_at = now()
WHERE (job_id, creator_id) IN (SELECT job_id, creator_id FROM job_delivery_addresses WHERE wiped_at IS NULL
    AND wipe_after IS NOT NULL AND wipe_after <= now() ORDER BY wipe_after LIMIT 500 FOR UPDATE SKIP LOCKED);
\echo '== X4 idle sweep (nothing due)'
EXPLAIN (ANALYZE, BUFFERS) SELECT job_id FROM job_delivery_addresses WHERE wiped_at IS NULL
    AND wipe_after IS NOT NULL AND wipe_after <= now() ORDER BY wipe_after LIMIT 500;
\echo '== X5 receipt: time the copies of one job'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_delivery_addresses SET wipe_after = now() + interval '30 days'
WHERE job_id = (SELECT job_id FROM job_delivery_addresses WHERE wiped_at IS NULL LIMIT 1) AND wiped_at IS NULL;
\echo '== X6 account deletion: one creator'
EXPLAIN (ANALYZE, BUFFERS) UPDATE job_delivery_addresses SET sealed = NULL, key_id = NULL, city = NULL,
    state_code = NULL, pincode = NULL, wiped_at = now(), updated_at = now()
WHERE creator_id = (SELECT creator_id FROM job_delivery_addresses WHERE wiped_at IS NULL LIMIT 1) AND wiped_at IS NULL;
ROLLBACK;
