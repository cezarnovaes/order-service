-- A charge made after the deadline, or delivered after the grace, is kept for a refund under its own reason. The order
-- is left to the expiry job, so recording the money never depends on cancelling the order working.
alter table payments
    drop constraint payments_review_reason_check,
    add constraint payments_review_reason_check check (review_reason in
        ('UNKNOWN_ORDER', 'AMOUNT_MISMATCH', 'ORDER_CANCELLED', 'ALREADY_PAID', 'TOO_LATE'));
