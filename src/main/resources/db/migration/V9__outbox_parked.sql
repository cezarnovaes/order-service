-- An event that can never be sent (too big for Kafka, say) is set aside by hand, so that its order's later events go on
-- and the lag alert can clear; the runbook is in docs/cases.md. Kept, not deleted: it can be sent again once fixed.
alter table outbox add column parked_at timestamptz;
