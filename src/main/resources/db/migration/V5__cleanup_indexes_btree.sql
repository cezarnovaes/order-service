-- V4 gave the nightly cleanups BRIN indexes, on the idea that these tables only grow at the end, in time order. The
-- cleanups themselves break that: once the oldest rows are deleted and vacuumed, new rows land in the freed pages at the
-- front, and a BRIN summary only ever widens. After some weeks most ranges cover old and new times alike, and the
-- delete reads nearly the whole table again (Benchmarks#cleanup_indexes measures it). A B-tree has no such blind spot.
--
-- Same rules as V4: built CONCURRENTLY, outside a transaction, without blocking writes. If it fails halfway, drop the
-- INVALID index it names and start the application again.
create index concurrently order_requests_created_idx on order_requests (created_at);
create index concurrently processed_events_processed_idx on processed_events (processed_at);
drop index concurrently if exists order_requests_created_brin;
drop index concurrently if exists processed_events_processed_brin;
