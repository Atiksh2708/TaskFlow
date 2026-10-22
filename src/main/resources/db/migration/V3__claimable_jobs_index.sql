-- V3: an index the claim query can actually use.
--
-- The claim query filters status IN ('QUEUED', 'SCHEDULED', 'RETRY_WAIT') and
-- takes the oldest row by created_at (LIMIT 1 ... FOR UPDATE SKIP LOCKED).
-- idx_jobs_ready covered neither SCHEDULED nor that ordering, so Postgres
-- scanned the whole table and sorted it. Measured with 200k queued and 200k
-- finished jobs: 115 ms per claim (seq scan + 25 MB on-disk sort) before,
-- 0.05 ms after (index scan stopping at the first unlocked row).
--
-- On a large live table this would be created CONCURRENTLY outside a
-- transaction to avoid blocking writes; Flyway runs this in a transaction.

DROP INDEX idx_jobs_ready;

CREATE INDEX idx_jobs_claimable
    ON jobs (created_at)
    WHERE status IN ('QUEUED', 'SCHEDULED', 'RETRY_WAIT');
