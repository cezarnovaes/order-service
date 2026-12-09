-- Everything the gateway tells us is kept, including money we cannot apply to an order.
-- order_id has no FK on purpose: a payment for an unknown order must still be recorded.
create table payments (
    id                bigint generated always as identity primary key,
    event_id          text           not null unique,
    gateway_reference text           not null unique,
    order_id          uuid           not null,
    amount            numeric(14, 2) not null,
    status            text           not null check (status in ('APPLIED', 'REVIEW')),
    review_reason     text check (review_reason in
                                  ('UNKNOWN_ORDER', 'AMOUNT_MISMATCH', 'ORDER_CANCELLED', 'ALREADY_PAID')),
    occurred_at       timestamptz    not null,
    received_at       timestamptz    not null default now(),
    -- How a REVIEW payment was settled: refunded, applied by hand...
    resolved_at       timestamptz,
    resolved_by       bigint references accounts (id),
    resolution        text,
    check ((status = 'REVIEW') = (review_reason is not null))
);
create index payments_occurred_idx on payments (occurred_at);
create index payments_review_idx on payments (id desc) where status = 'REVIEW' and resolved_at is null;
-- At most one payment can ever be applied to an order.
create unique index payments_one_applied_per_order on payments (order_id) where status = 'APPLIED';

create table outbox (
    id              bigint generated always as identity primary key,
    event_id        uuid        not null unique,
    aggregate_id    uuid        not null,
    type            text        not null,
    payload         text        not null,
    created_at      timestamptz not null default now(),
    attempts        integer     not null default 0,
    next_attempt_at timestamptz not null default now(),
    published_at    timestamptz
);
create index outbox_waiting_idx on outbox (aggregate_id) where published_at is null and attempts > 0;
create index outbox_unpublished_idx on outbox (id) where published_at is null;
create index outbox_published_idx on outbox (published_at) where published_at is not null;

-- Consumer side: which events the sales projection has already counted.
create table processed_events (
    event_id     uuid primary key,
    processed_at timestamptz not null default now()
);

create table daily_product_sales (
    day        date           not null,
    product_id bigint         not null references products (id),
    units      bigint         not null check (units > 0),
    revenue    numeric(16, 2) not null check (revenue > 0),
    primary key (day, product_id)
);

-- One per period: a corrected file replaces the one before it.
create table settlement_runs (
    id          bigint generated always as identity primary key,
    checksum    text        not null,
    period_from timestamptz not null,
    period_to   timestamptz not null,
    line_count  integer     not null,
    created_at  timestamptz not null default now(),
    check (period_from < period_to),
    unique (period_from, period_to)
);

create table settlement_lines (
    run_id            bigint         not null references settlement_runs (id) on delete cascade,
    gateway_reference text           not null,
    amount            numeric(14, 2) not null,
    primary key (run_id, gateway_reference)
);
create index settlement_lines_reference_idx on settlement_lines (gateway_reference);

create table settlement_discrepancies (
    id                bigint generated always as identity primary key,
    run_id            bigint not null references settlement_runs (id) on delete cascade,
    gateway_reference text   not null,
    order_id          uuid,
    kind              text   not null check (kind in
                                             ('MISSING_PAYMENT', 'MISSING_IN_SETTLEMENT', 'AMOUNT_MISMATCH', 'REFUND_DUE',
                                              'SETTLED_TWICE')),
    recorded_amount   numeric(14, 2),
    settled_amount    numeric(14, 2)
);
create index settlement_discrepancies_run_idx on settlement_discrepancies (run_id, kind);
