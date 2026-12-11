-- Turns the three staged CSV files into accounts, products, orders, payments and sales totals.

insert into products (sku, name, price, stock)
select sku, name, price, 50 + abs(hashtext(sku)) % 450 from stage_products;

-- The two best customers become the demo logins. Nobody knows the password of the others.
insert into accounts (email, password_hash, role)
select case row_number() over (order by count(*) desc, customer)
           when 1 then 'ana@example.com'
           when 2 then 'bruno@example.com'
           else 'customer-' || customer || '@example.com' end,
       case when row_number() over (order by count(*) desc, customer) <= 2 then (select hash from stage_password)
            else (select unknown from stage_password) end,
       'CUSTOMER'
from stage_orders group by customer;

insert into accounts (email, password_hash, role) select 'admin@example.com', hash, 'ADMIN' from stage_password;

create temporary table stage_accounts on commit drop as
select customer, a.id
from (select customer, row_number() over (order by count(*) desc, customer) as place from stage_orders group by customer) c
join accounts a on a.email = case place when 1 then 'ana@example.com' when 2 then 'bruno@example.com'
                                        else 'customer-' || customer || '@example.com' end;

-- Whole days, so the hours of the day stay realistic; the last sale in the file happened "yesterday".
create temporary table stage_ids on commit drop as
select invoice, customer, cancelled, at, uuidv7(at - now()) as id
from (select invoice, customer, cancelled,
             (at + make_interval(days => (current_date - 1) - (select max(at)::date from stage_orders))) at time zone 'UTC' as at
      from stage_orders) shifted;

create temporary table stage_totals on commit drop as
select invoice, sum(quantity * price) as total from stage_items group by invoice;

insert into orders (id, customer_id, status, total, created_at, expires_at, paid_at, closed_at)
select o.id, a.id,
       case when o.cancelled = 1 then 'CANCELLED' when o.at > now() - interval '3 days' then 'PAID' else 'SHIPPED' end,
       t.total, o.at, o.at + interval '30 minutes',
       case when o.cancelled = 0 then o.at + interval '4 minutes' end,
       case when o.cancelled = 1 then o.at + interval '30 minutes'
            when o.at <= now() - interval '3 days' then o.at + interval '1 day' end
from stage_ids o join stage_accounts a using (customer) join stage_totals t using (invoice);

insert into order_items (order_id, product_id, sku, name, unit_price, quantity)
select o.id, p.id, p.sku, p.name, i.price, i.quantity
from stage_items i join stage_ids o using (invoice) join products p using (sku);

insert into payments (event_id, gateway_reference, order_id, amount, status, occurred_at, received_at)
select 'evt_' || id, 'ch_' || id, id, total, 'APPLIED', paid_at, paid_at from orders where paid_at is not null;

-- A few customers were charged twice. The older ones were refunded the next day; the three newest still wait in the
-- review list. Left alone, they set off the PaymentsAwaitingReview alert once they are three days old.
with paid as (select id, total, paid_at, row_number() over (order by paid_at desc) as newest from orders where paid_at is not null)
insert into payments (event_id, gateway_reference, order_id, amount, status, review_reason, occurred_at, received_at,
                      resolved_at, resolution)
select 'evt_again_' || id, 'ch_again_' || id, id, total, 'REVIEW', 'ALREADY_PAID', paid_at + interval '1 minute', paid_at + interval '1 minute',
       case when newest > 3 then paid_at + interval '1 day' end, case when newest > 3 then 'Refunded to the card' end
from paid where newest <= 3 or abs(hashtext(id::text)) % 500 = 0;

insert into daily_product_sales (day, product_id, units, revenue)
select (o.paid_at at time zone 'UTC')::date, i.product_id, sum(i.quantity), sum(i.quantity * i.unit_price)
from orders o join order_items i on i.order_id = o.id
where o.paid_at is not null
group by 1, 2;

analyze;
