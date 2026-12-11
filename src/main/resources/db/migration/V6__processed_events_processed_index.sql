-- The nightly cleanup of handled events finds them by age. Replaces V4's BRIN index, as V5 does for the keys.
--
-- CONCURRENTLY builds without blocking writes, so it is safe on a large live table. It cannot run in a transaction (Flyway
-- notices) and waits for every transaction already using the table, however long they take: so no lock timeout here,
-- unlike the other migrations (spring.flyway.init-sqls). One index per file, dropped first: if a build is interrupted
-- or fails, it is simply built again (docs/decisions.md, "When a migration fails halfway").
set lock_timeout = 0;
drop index concurrently if exists processed_events_processed_idx;
create index concurrently processed_events_processed_idx on processed_events (processed_at);
set lock_timeout = '${migration_lock_timeout}';
