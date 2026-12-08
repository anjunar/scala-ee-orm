\set k random(2000, 100000)
with roots as materialized (
  select o.id, o.version, o.status, o.customer_id, o.created_at, o.note,
         row_number() over (order by o.created_at desc, o.id desc) as ord
  from orders o
  where o.status = 'open' and o.created_at < timestamptz '2026-01-01' + make_interval(secs => :k)
  order by o.created_at desc, o.id desc
  limit 50
), l as materialized (
  select l.id, l.order_id, l.position, l.product_id, l.quantity from order_lines l where l.order_id in (select id from roots)
), s as (
  select s.id, s.order_id, s.carrier, s.shipped_at from shipments s where s.order_id in (select id from roots)
), c as (
  select c.id, c.version, c.name from customers c where c.id in (select customer_id from roots)
), p as (
  select p.id, p.version, p.name, p.price from products p where p.id in (select product_id from l)
)
select 0 as t, json_build_array(ord, id, version, status, customer_id, created_at, note)::text as d from roots
union all select 1, json_build_array(id, order_id, position, product_id, quantity)::text from l
union all select 2, json_build_array(id, order_id, carrier, shipped_at)::text from s
union all select 3, json_build_array(id, version, name)::text from c
union all select 4, json_build_array(id, version, name, price::text)::text from p;
