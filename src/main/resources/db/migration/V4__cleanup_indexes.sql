-- The nightly cleanups delete rows by age, and without an index each one reads the whole table.
-- These tables only grow at the end, in time order, which is what BRIN suits: it stores the time range of each block
-- of rows, weighs a few kilobytes and costs an insert almost nothing. A B-tree would do too, at a hundred times the size.
--
-- CONCURRENTLY builds an index without blocking writes, so it is safe on a large live table. It cannot run inside a
-- transaction: Flyway notices and runs this file without one (see spring.flyway.postgresql.transactional-lock).
-- If a build fails halfway it leaves an INVALID index behind: drop it and start the application again.
create index concurrently order_requests_created_brin on order_requests using brin (created_at);
create index concurrently processed_events_processed_brin on processed_events using brin (processed_at);
