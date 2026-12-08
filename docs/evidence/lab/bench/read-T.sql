\set k random(2000, 100000)
with roots as materialized (
  select o.id, o.version, o.status, o.customer_id, o.created_at, o.note
  from orders o
  where o.status = 'open' and o.created_at < timestamptz '2026-01-01' + make_interval(secs => :k)
  order by o.created_at desc, o.id desc
  limit 50
), l as materialized (
  select l.id, l.order_id, l.position, l.product_id, l.quantity from order_lines l where l.order_id in (select id from roots)
)
select
  (select json_agg(json_build_array(id, version, status, customer_id, created_at, note) order by created_at desc, id desc) from roots)::text as orders,
  (select json_agg(json_build_array(id, order_id, position, product_id, quantity)) from l)::text as lines,
  (select json_agg(json_build_array(s.id, s.order_id, s.carrier, s.shipped_at)) from shipments s where s.order_id in (select id from roots))::text as shipments,
  (select json_agg(json_build_array(c.id, c.version, c.name)) from customers c where c.id in (select customer_id from roots))::text as customers,
  (select json_agg(json_build_array(p.id, p.version, p.name, p.price::text)) from products p where p.id in (select product_id from l))::text as products;
