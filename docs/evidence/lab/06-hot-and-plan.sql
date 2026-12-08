-- E-O6 part D (redone, exact): are masked updates heap-only (HOT) updates? Counted inside the transaction.
\set ON_ERROR_STOP 1
\pset pager off
drop table if exists hot_t;
create table hot_t (id int primary key, title text not null, n int not null) with (fillfactor = 50);
create index on hot_t (n);
insert into hot_t select g, 'title ' || g, g from generate_series(1, 200) g;
prepare masked as
update hot_t t set
  title = case when x.m ? 'title' then x.title else t.title end,
  n     = case when x.m ? 'n'     then x.n     else t.n     end
from jsonb_to_recordset($1::jsonb) as x(id int, m jsonb, title text, n int)
where t.id = x.id;

\echo '=== D1: mask = [title]; the indexed column n goes through the CASE but keeps its value ==='
begin;
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('title'), 'title', 'a ' || g))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_stat_get_xact_tuples_updated('hot_t'::regclass) as updated, pg_stat_get_xact_tuples_hot_updated('hot_t'::regclass) as hot;
commit;
vacuum hot_t;
\echo '=== D2: mask = [title, n] with n sent but EQUAL to the stored value ==='
begin;
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('title', 'n'), 'title', 'b ' || g, 'n', g))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_stat_get_xact_tuples_updated('hot_t'::regclass) as updated, pg_stat_get_xact_tuples_hot_updated('hot_t'::regclass) as hot;
commit;
vacuum hot_t;
\echo '=== D3: mask = [n] with a CHANGED value of the indexed column ==='
begin;
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('n'), 'n', g + 1000))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_stat_get_xact_tuples_updated('hot_t'::regclass) as updated, pg_stat_get_xact_tuples_hot_updated('hot_t'::regclass) as hot;
commit;
drop table hot_t;

\echo '=== plan of the one-statement save after the plan cache settled (7th execution) ==='
prepare save_aggregate as
with guard as (
  update orders o set version = o.version + 1, status = x.status
  from jsonb_to_recordset($1::jsonb) as x(id uuid, expected int, status text)
  where o.id = x.id and o.version = x.expected
  returning o.id, o.version
), del as (
  delete from order_lines l using guard g, jsonb_array_elements_text($2::jsonb) d(id)
  where l.order_id = g.id and l.id = d.id::uuid returning 1
), upd as (
  update order_lines l set quantity = x.quantity
  from guard g, jsonb_to_recordset($3::jsonb) as x(id uuid, quantity int)
  where l.order_id = g.id and l.id = x.id returning 1
), ins as (
  insert into order_lines (id, order_id, position, product_id, quantity)
  select x.id, g.id, x.position, x.product_id, x.quantity
  from guard g, jsonb_to_recordset($4::jsonb) as x(id uuid, position int, product_id uuid, quantity int)
  returning 1
)
select (select count(*) from guard), (select count(*) from del), (select count(*) from upd), (select count(*) from ins);
select id as oid, version as v from orders order by id offset 50000 limit 1 \gset
select id as l1 from order_lines where order_id = :'oid' and position = 1 \gset
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v) as g0 \gset
select format('[{"id":"%s","quantity":5}]', :'l1') as u0 \gset
\o NUL
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 1) as g0 \gset
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 2) as g0 \gset
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 3) as g0 \gset
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 4) as g0 \gset
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 5) as g0 \gset
execute save_aggregate(:'g0', '[]', :'u0', '[]');
select format('[{"id":"%s","expected":%s,"status":"p"}]', :'oid', :v + 6) as g0 \gset
\o
explain (analyze, costs off, timing on, buffers off) execute save_aggregate(:'g0', '[]', :'u0', '[]');
