-- E-O2: semantics of "one aggregate write = one statement" (data-modifying CTEs, JSON parameters).
-- Every statement under test is PREPAREd and EXECUTEd, so its inputs are real bind parameters.
\set ON_ERROR_STOP 0
\pset pager off
\pset format aligned

\echo '=== T1: insert a new aggregate in ONE statement; child CTEs are listed BEFORE the parent CTE ==='
select uuidv7() as oid, uuidv7() as l0, uuidv7() as l1, uuidv7() as l2, uuidv7() as s0 \gset
select id as cid from customers order by id limit 1 \gset
select id as pid from products order by id limit 1 \gset
select jsonb_build_array(jsonb_build_object('id', :'oid', 'status', 'open', 'customer_id', :'cid', 'note', null))::text as root_json,
       jsonb_build_array(
         jsonb_build_object('id', :'l0', 'order_id', :'oid', 'position', 0, 'product_id', :'pid', 'quantity', 1),
         jsonb_build_object('id', :'l1', 'order_id', :'oid', 'position', 1, 'product_id', :'pid', 'quantity', 2),
         jsonb_build_object('id', :'l2', 'order_id', :'oid', 'position', 2, 'product_id', :'pid', 'quantity', 3))::text as lines_json,
       jsonb_build_array(jsonb_build_object('id', :'s0', 'order_id', :'oid', 'carrier', 'DHL', 'shipped_at', null))::text as ships_json \gset

prepare ins_aggregate as
with new_lines as (
  insert into order_lines (id, order_id, position, product_id, quantity)
  select x.id, x.order_id, x.position, x.product_id, x.quantity
  from jsonb_to_recordset($2::jsonb) as x(id uuid, order_id uuid, position int, product_id uuid, quantity int)
  returning 1
), new_ships as (
  insert into shipments (id, order_id, carrier, shipped_at)
  select x.id, x.order_id, x.carrier, x.shipped_at
  from jsonb_to_recordset($3::jsonb) as x(id uuid, order_id uuid, carrier text, shipped_at timestamptz)
  returning 1
), new_root as (
  insert into orders (id, version, status, customer_id, note)
  select x.id, 0, x.status, x.customer_id, x.note
  from jsonb_to_recordset($1::jsonb) as x(id uuid, status text, customer_id uuid, note text)
  returning id, version, created_at
)
select (select count(*) from new_lines) as lines, (select count(*) from new_ships) as ships,
       (select json_agg(json_build_array(id, version, created_at)) from new_root) as roots_with_db_defaults;
execute ins_aggregate(:'root_json', :'lines_json', :'ships_json');

\echo '=== T1b: same shape, but the parent row is missing -> the whole statement must fail (FK), nothing inserted ==='
select uuidv7() as ghost, uuidv7() as gl \gset
select jsonb_build_array(jsonb_build_object('id', :'gl', 'order_id', :'ghost', 'position', 0, 'product_id', :'pid', 'quantity', 1))::text as ghost_lines \gset
execute ins_aggregate('[]', :'ghost_lines', '[]');
select count(*) as ghost_lines_left from order_lines where id = :'gl';

\echo '=== T2: update the aggregate with the CORRECT version: status change, delete pos 0, move pos 1 -> 0 and pos 2 -> 1, insert new pos 2 ==='
select uuidv7() as l3 \gset
prepare save_aggregate as
with guard as (
  update orders o set version = o.version + 1, status = x.status
  from jsonb_to_recordset($1::jsonb) as x(id uuid, expected int, status text)
  where o.id = x.id and o.version = x.expected
  returning o.id, o.version
), del as (
  delete from order_lines l using guard g, jsonb_array_elements_text($2::jsonb) d(id)
  where l.order_id = g.id and l.id = d.id::uuid
  returning 1
), upd as (
  update order_lines l set position = x.position, quantity = x.quantity
  from guard g, jsonb_to_recordset($3::jsonb) as x(id uuid, position int, quantity int)
  where l.order_id = g.id and l.id = x.id
  returning 1
), ins as (
  insert into order_lines (id, order_id, position, product_id, quantity)
  select x.id, g.id, x.position, x.product_id, x.quantity
  from guard g, jsonb_to_recordset($4::jsonb) as x(id uuid, position int, product_id uuid, quantity int)
  returning 1
)
select (select json_agg(json_build_array(id, version)) from guard) as guard,
       (select count(*) from del) as del, (select count(*) from upd) as upd, (select count(*) from ins) as ins;

select jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', 0, 'status', 'paid'))::text as g_json,
       jsonb_build_array(:'l0')::text as d_json,
       jsonb_build_array(jsonb_build_object('id', :'l1', 'position', 0, 'quantity', 20),
                         jsonb_build_object('id', :'l2', 'position', 1, 'quantity', 30))::text as u_json,
       jsonb_build_array(jsonb_build_object('id', :'l3', 'position', 2, 'product_id', :'pid', 'quantity', 40))::text as i_json \gset
execute save_aggregate(:'g_json', :'d_json', :'u_json', :'i_json');
select o.version, o.status, (select json_agg(json_build_array(position, quantity) order by position) from order_lines where order_id = o.id) as lines
from orders o where o.id = :'oid';

\echo '=== T3: the SAME statement with a STALE expected version (0, row is at 1) -> guard empty, no child DML ==='
select uuidv7() as l4 \gset
select jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', 0, 'status', 'cancelled'))::text as g_json,
       jsonb_build_array(:'l1')::text as d_json,
       jsonb_build_array(jsonb_build_object('id', :'l2', 'position', 7, 'quantity', 99))::text as u_json,
       jsonb_build_array(jsonb_build_object('id', :'l4', 'position', 3, 'product_id', :'pid', 'quantity', 50))::text as i_json \gset
execute save_aggregate(:'g_json', :'d_json', :'u_json', :'i_json');
select o.version, o.status, (select json_agg(json_build_array(position, quantity) order by position) from order_lines where order_id = o.id) as lines
from orders o where o.id = :'oid';

\echo '=== T3b: forged child id of ANOTHER order in the delete list -> not deleted, because child DML joins the guarded root ==='
select l.id as foreign_line from order_lines l where l.order_id <> :'oid' limit 1 \gset
select jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', 1, 'status', 'paid'))::text as g_json,
       jsonb_build_array(:'foreign_line')::text as d_json \gset
execute save_aggregate(:'g_json', :'d_json', '[]', '[]');
select count(*) as foreign_line_still_there from order_lines where id = :'foreign_line';

\echo '=== T4: position swap with a NON-deferrable unique constraint fails; with DEFERRABLE INITIALLY IMMEDIATE it works ==='
create temp table pos_strict (id int primary key, owner int, position int, unique (owner, position));
create temp table pos_defer  (id int primary key, owner int, position int, unique (owner, position) deferrable initially immediate);
insert into pos_strict values (1, 1, 0), (2, 1, 1);
insert into pos_defer  values (1, 1, 0), (2, 1, 1);
update pos_strict set position = 1 - position where owner = 1;
update pos_defer  set position = 1 - position where owner = 1;
select 'pos_defer' as t, json_agg(json_build_array(id, position) order by id) from pos_defer;

\echo '=== T5: mutually dependent NOT NULL foreign keys, both rows inserted in one statement ==='
create temp table cyc_a (id int primary key, b_id int not null);
create temp table cyc_b (id int primary key, a_id int not null references cyc_a);
alter table cyc_a add foreign key (b_id) references cyc_b;
with ia as (insert into cyc_a values (1, 10) returning 1), ib as (insert into cyc_b values (10, 1) returning 1)
select (select count(*) from ia) as a_rows, (select count(*) from ib) as b_rows;

\echo '=== T6: the same row modified by two CTEs of one statement (documented PostgreSQL limitation) ==='
with u1 as (update orders set note = 'first'  where id = :'oid' returning 1),
     u2 as (update orders set note = 'second' where id = :'oid' returning 1)
select (select count(*) from u1) as u1_rows, (select count(*) from u2) as u2_rows;
select note from orders where id = :'oid';

\echo '=== T7: two aggregates, all-or-nothing, PostgreSQL 18 form: lock + count gate; one expected version is stale ==='
select id as oid2 from orders where id <> :'oid' order by id limit 1 \gset
prepare save_many as
with input as (
  select * from jsonb_to_recordset($1::jsonb) as x(id uuid, expected int, status text)
), locked as materialized (
  select o.id from orders o join input i on i.id = o.id and o.version = i.expected
  for no key update of o
), gate as (
  select (select count(*) from locked) = (select count(*) from input) as ok
), upd as (
  update orders o set version = o.version + 1, status = i.status
  from input i, gate
  where o.id = i.id and gate.ok
  returning o.id, o.version
)
select (select ok from gate) as all_guards_ok, (select json_agg(json_build_array(id, version)) from upd) as updated;

select version as v1 from orders where id = :'oid' \gset
select jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v1, 'status', 'x1'),
                         jsonb_build_object('id', :'oid2', 'expected', 99, 'status', 'x2'))::text as m_json \gset
execute save_many(:'m_json');
select json_agg(json_build_array(version, status) order by id) as both_unchanged from orders where id in (:'oid', :'oid2');
select jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v1, 'status', 'x1'),
                         jsonb_build_object('id', :'oid2', 'expected', 0, 'status', 'x2'))::text as m_json \gset
\echo '--- now both expected versions are right ---'
execute save_many(:'m_json');

\echo '=== T8: JSON wire fidelity for values a JavaScript number cannot hold ==='
\pset format unaligned
select json_build_array(
  9007199254740993::bigint, 9007199254740993::bigint::text,
  12345678901234567890.123456789::numeric, (12345678901234567890.123456789::numeric)::text,
  timestamptz '2026-12-03 22:44:01.123456+01', date '2026-12-03', time '10:11:12.123456',
  interval '1 day 2 hours', '\xdeadbeef'::bytea, encode('\xdeadbeef'::bytea, 'base64'),
  array[1, 2, null]::int[], '{"a":[1,null]}'::jsonb, null::text, true, 'NaN'::float8, 'Infinity'::float8,
  int4range(1, 5), 'a"b\c'::text) as wire;
set intervalstyle = 'iso_8601'; set timezone = 'UTC';
select json_build_array(timestamptz '2026-12-03 22:44:01.123456+01', interval '1 day 2 hours') as wire_utc_iso;
reset intervalstyle; reset timezone;
\pset format aligned

\echo '=== T8b: typed decode of JSON input incl. NULL, numeric, timestamptz, text[] and jsonb ==='
select * from jsonb_to_recordset('[{"id":"0193a1b2-0000-7000-8000-000000000001","n":"12345678901234567890.5","t":"2026-12-03T22:44:01.123456+01:00","tags":["a","b"],"doc":{"k":[1,2]},"missing_is_null":null}]'::jsonb)
  as x(id uuid, n numeric, t timestamptz, tags text[], doc jsonb, missing_is_null int, not_in_json text);
