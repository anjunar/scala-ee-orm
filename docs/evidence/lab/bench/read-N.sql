\set k random(2000, 100000)
select json_build_array(o.id, o.version, o.status, o.created_at, o.note,
         json_build_array(c.id, c.version, c.name),
         (select coalesce(json_agg(json_build_array(l.id, l.position, l.quantity,
                   json_build_array(p.id, p.version, p.name, p.price::text)) order by l.position), '[]'::json)
            from order_lines l join products p on p.id = l.product_id where l.order_id = o.id),
         (select coalesce(json_agg(json_build_array(s.id, s.carrier, s.shipped_at)), '[]'::json)
            from shipments s where s.order_id = o.id))::text as d
from orders o join customers c on c.id = o.customer_id
where o.status = 'open' and o.created_at < timestamptz '2026-01-01' + make_interval(secs => :k)
order by o.created_at desc, o.id desc
limit 50;
