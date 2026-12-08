-- E-O16 (A-O1, 5.4): PostgreSQL 19's error_on_null as the assertion inside a save. Needs 01-schema.sql.
\set ON_ERROR_STOP 0
\set VERBOSITY verbose
\pset pager off

\echo '=== A1: error_on_null(NULL) raises; a non-NULL argument passes through ==='
select error_on_null(1) as passes;
select error_on_null(null::int);

\echo '=== A2: the save statement of 5.2 with the assertion: counts must equal the array lengths ==='
prepare save_checked as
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
  update order_lines l set quantity = x.quantity
  from guard g, jsonb_to_recordset($3::jsonb) as x(id uuid, quantity int)
  where l.order_id = g.id and l.id = x.id
  returning 1
), counts as (
  select (select count(*) from guard) as g, (select count(*) from del) as d, (select count(*) from upd) as u
)
-- stale: no guard row -> plain answer (StaleAggregate); guard matched but children differ -> NULL -> error, all undone
select c.g as guard,
       case when c.g = 0 then 'stale'
            else error_on_null(case when c.d = jsonb_array_length($2::jsonb) and c.u = jsonb_array_length($3::jsonb)
                                    then 'ok' end) end as outcome
from counts c;

select o.id as oid, o.version as v from orders o order by o.id limit 1 \gset
select l.id as own_line from order_lines l where l.order_id = :'oid' order by position limit 1 \gset
select l.id as foreign_line from order_lines l where l.order_id <> :'oid' limit 1 \gset

\echo '--- A2a: correct version, own line updated -> ok, version bumped ---'
execute save_checked(jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v, 'status', 'paid')),
                     '[]', jsonb_build_array(jsonb_build_object('id', :'own_line', 'quantity', 5)));
select version, status from orders where id = :'oid';

\echo '--- A2b: correct version, FORGED child id (a line of another order) in the delete list -> error, nothing changed ---'
select version as v from orders where id = :'oid' \gset
execute save_checked(jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v, 'status', 'forged')),
                     jsonb_build_array(:'foreign_line'), '[]');
select version, status, (select count(*) from order_lines where id = :'foreign_line') as foreign_line_still_there
from orders where id = :'oid';

\echo '--- A2c: stale version -> guard 0, outcome stale, nothing changed ---'
execute save_checked(jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', 0, 'status', 'stale')), '[]', '[]');
select version, status from orders where id = :'oid';

\echo '=== A3: saveAll, all or nothing with error_on_null (5.4): one stale version of two -> error, neither written ==='
select id as oid2, version as v2 from orders where id <> :'oid' order by id limit 1 \gset
prepare save_all as
with input as (
  select * from jsonb_to_recordset($1::jsonb) as x(id uuid, expected int, status text)
), upd as (
  update orders o set version = o.version + 1, status = i.status
  from input i where o.id = i.id and o.version = i.expected
  returning o.id, o.version
)
select error_on_null(case when (select count(*) from upd) = (select count(*) from input) then
         (select json_agg(json_build_array(id, version)) from upd) end) as saved;
execute save_all(jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v, 'status', 'all-1'),
                                   jsonb_build_object('id', :'oid2', 'expected', 99, 'status', 'all-2')));
select json_agg(json_build_array(version, status) order by id) as both_unchanged from orders where id in (:'oid', :'oid2');
\echo '--- now both expected versions are right ---'
execute save_all(jsonb_build_array(jsonb_build_object('id', :'oid', 'expected', :v, 'status', 'all-1'),
                                   jsonb_build_object('id', :'oid2', 'expected', :v2, 'status', 'all-2')));
