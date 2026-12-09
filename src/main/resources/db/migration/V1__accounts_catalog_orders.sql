create table accounts (
    id            bigint generated always as identity primary key,
    email         text        not null unique check (email = lower(email)),
    password_hash text        not null,
    role          text        not null check (role in ('CUSTOMER', 'ADMIN')),
    created_at    timestamptz not null default now()
);

create table products (
    id         bigint generated always as identity primary key,
    sku        text           not null unique,
    name       text           not null,
    price      numeric(12, 2) not null check (price > 0),
    -- Last line of defence: whatever the application does, stock can never go negative.
    stock      integer        not null check (stock >= 0),
    active     boolean        not null default true,
    version    integer        not null default 0,
    created_at timestamptz    not null default now()
);

-- Trigrams make "contains" searches indexable; a B-tree only helps with prefixes.
create extension if not exists pg_trgm;
create index products_name_idx on products using gin (upper(name) gin_trgm_ops);

create table orders (
    id          uuid primary key,
    customer_id bigint         not null references accounts (id),
    status      text           not null check (status in ('PENDING_PAYMENT', 'PAID', 'SHIPPED', 'CANCELLED')),
    total       numeric(14, 2) not null check (total > 0),
    created_at  timestamptz    not null,
    expires_at  timestamptz    not null,
    paid_at     timestamptz,
    closed_at   timestamptz,
    version     integer        not null default 0
);

-- Keyset pagination: both the customer's own list and the back-office list walk an index.
create index orders_customer_keyset_idx on orders (customer_id, created_at desc, id desc);
create index orders_keyset_idx on orders (created_at desc, id desc);
-- Partial: the expiry job only ever looks at the small unpaid slice of the table.
create index orders_unpaid_idx on orders (expires_at) where status = 'PENDING_PAYMENT';

-- A sequence (not identity) so Hibernate can batch the inserts.
create sequence order_items_seq increment by 50;

create table order_items (
    id         bigint primary key default nextval('order_items_seq'),
    order_id   uuid           not null references orders (id),
    product_id bigint         not null references products (id),
    sku        text           not null,
    name       text           not null,
    unit_price numeric(12, 2) not null check (unit_price > 0),
    quantity   integer        not null check (quantity > 0),
    unique (order_id, product_id)
);
create index order_items_product_idx on order_items (product_id);

-- One row per Idempotency-Key. Written first in the same transaction that creates the order, so a
-- rollback (say, out of stock) frees the key again. The FK is deferred because the order comes later.
create table order_requests (
    customer_id     bigint      not null references accounts (id),
    idempotency_key text        not null,
    fingerprint     text        not null,
    order_id        uuid        not null references orders (id) deferrable initially deferred,
    created_at      timestamptz not null default now(),
    primary key (customer_id, idempotency_key)
);
