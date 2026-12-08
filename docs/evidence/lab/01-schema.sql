-- Lab schema: Order aggregate (root + owned lines + owned shipments), shared Customer and Product.
\set ON_ERROR_STOP 1
drop table if exists shipments, order_lines, orders, products, customers cascade;

create table customers (
  id      uuid primary key,
  version int  not null default 0,
  name    text not null
);

create table products (
  id      uuid primary key,
  version int  not null default 0,
  name    text not null,
  price   numeric(12,2) not null
);

create table orders (
  id          uuid primary key,
  version     int  not null,
  status      text not null,
  customer_id uuid not null references customers,
  created_at  timestamptz not null default now(),
  note        text
);

create table order_lines (
  id         uuid primary key,
  order_id   uuid not null references orders on delete cascade,
  position   int  not null,
  product_id uuid not null references products,
  quantity   int  not null check (quantity > 0),
  constraint order_lines_position unique (order_id, position) deferrable initially immediate
);

create table shipments (
  id         uuid primary key,
  order_id   uuid not null references orders on delete cascade,
  carrier    text not null,
  shipped_at timestamptz
);

-- data: 2,000 customers, 500 products, 100,000 orders, 8 lines and 2 shipments per order
insert into customers (id, name)
select uuidv7(), 'customer ' || g from generate_series(1, 2000) g;

insert into products (id, name, price)
select uuidv7(), 'product ' || g, (random() * 500)::numeric(12,2) from generate_series(1, 500) g;

create temp table c_ids as select id, row_number() over () as n from customers;
create temp table p_ids as select id, row_number() over () as n from products;

insert into orders (id, version, status, customer_id, created_at, note)
select uuidv7(), 0,
       case when g % 5 = 0 then 'open' else 'closed' end,
       (select id from c_ids where n = 1 + g % 2000),
       timestamptz '2026-01-01' + (g || ' seconds')::interval,
       case when g % 3 = 0 then 'note ' || g end
from generate_series(1, 100000) g;

insert into order_lines (id, order_id, position, product_id, quantity)
select uuidv7(), o.id, pos, (select id from p_ids where n = 1 + (o.rn * 7 + pos * 13) % 500), 1 + pos
from (select id, row_number() over () as rn from orders) o, generate_series(0, 7) pos;

insert into shipments (id, order_id, carrier, shipped_at)
select uuidv7(), o.id, case when s = 1 then 'DHL' else 'UPS' end, now()
from orders o, generate_series(1, 2) s;

create index on orders (customer_id);
create index on orders (status, created_at desc, id desc);
create index on shipments (order_id);
-- order_lines(order_id, position) is covered by the unique constraint's index
analyze;

select (select count(*) from orders) as orders, (select count(*) from order_lines) as lines,
       (select count(*) from shipments) as shipments;
