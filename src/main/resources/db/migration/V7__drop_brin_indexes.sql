-- V5 and V6 replaced them. Dropped CONCURRENTLY, so no write waits, and with IF EXISTS, so a second run does nothing.
set lock_timeout = 0;
drop index concurrently if exists order_requests_created_brin;
drop index concurrently if exists processed_events_processed_brin;
set lock_timeout = '${migration_lock_timeout}';
