-- Every restock, once: repeating a request with the same key adds the units a single time.
create table restocks (
    product_id      bigint      not null references products (id),
    idempotency_key text        not null,
    quantity        integer     not null check (quantity > 0),
    created_at      timestamptz not null default now(),
    primary key (product_id, idempotency_key)
);

-- "How many unpaid orders does this customer have?" is asked by every new order.
create index orders_unpaid_by_customer_idx on orders (customer_id) where status = 'PENDING_PAYMENT';

-- Discrepancies are read in pages by id, never by kind.
drop index settlement_discrepancies_run_idx;
create index settlement_discrepancies_run_idx on settlement_discrepancies (run_id, id);
