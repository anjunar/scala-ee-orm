begin isolation level repeatable read;
\set k random(2000, 100000)
select array_agg(r.id)::text as ids,
       json_agg(json_build_array(r.id, r.version, r.status, r.created_at, r.note, r.cid, r.cversion, r.cname))::text as root_rows
from (select o.id, o.version, o.status, o.created_at, o.note, c.id as cid, c.version as cversion, c.name as cname
      from orders o join customers c on c.id = o.customer_id
      where o.status = 'open' and o.created_at < timestamptz '2026-01-01' + make_interval(secs => :k)
      order by o.created_at desc, o.id desc limit 50) r \gset
select l.id, l.order_id, l.position, l.quantity, p.id, p.version, p.name, p.price
from order_lines l join products p on p.id = l.product_id where l.order_id = any(:ids::uuid[]);
select s.id, s.order_id, s.carrier, s.shipped_at from shipments s where s.order_id = any(:ids::uuid[]);
commit;
