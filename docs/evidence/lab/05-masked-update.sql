-- E-O6: one statement shape per table for updates of ANY subset of columns (a "dirty mask" per row),
-- and what it costs for large values: is an untouched TOASTed value rewritten?
\set ON_ERROR_STOP 1
\pset pager off
drop table if exists toast_t;
create table toast_t (id int primary key, title text not null, n int not null, body text not null);
alter table toast_t alter column body set storage external;   -- out of line, uncompressed: 100 kB really is 100 kB
insert into toast_t select g, 'title ' || g, g, repeat('x', 100000) from generate_series(1, 200) g;
checkpoint;

prepare masked as
update toast_t t set
  title = case when x.m ? 'title' then x.title else t.title end,
  n     = case when x.m ? 'n'     then x.n     else t.n     end,
  body  = case when x.m ? 'body'  then x.body  else t.body  end
from jsonb_to_recordset($1::jsonb) as x(id int, m jsonb, title text, n int, body text)
where t.id = x.id;

\echo '=== A: masked update of title only, for all 200 rows (the row carries a 100 kB body) ==='
select pg_column_toast_chunk_id(body) as chunk_before from toast_t where id = 1 \gset
select pg_current_wal_insert_lsn() as lsn0 \gset
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('title'), 'title', 'new ' || g))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_current_wal_insert_lsn() as lsn1 \gset
select pg_column_toast_chunk_id(body) as chunk_after from toast_t where id = 1 \gset
select :'chunk_before' = :'chunk_after' as toast_value_reused,
       pg_size_pretty(pg_wal_lsn_diff(:'lsn1', :'lsn0')) as wal_for_200_rows,
       (select title from toast_t where id = 1) as title, (select n from toast_t where id = 1) as n_untouched;

\echo '=== B: the same change as a full-row update that sends every column, body included ==='
select pg_current_wal_insert_lsn() as lsn0 \gset
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('title', 'n', 'body'), 'title', 'newer ' || g, 'n', g, 'body', repeat('x', 100000)))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_current_wal_insert_lsn() as lsn1 \gset
select pg_column_toast_chunk_id(body) as chunk_full from toast_t where id = 1 \gset
select :'chunk_after' = :'chunk_full' as toast_value_reused,
       pg_size_pretty(pg_wal_lsn_diff(:'lsn1', :'lsn0')) as wal_for_200_rows;

\echo '=== C: an explicit NULL in the mask really sets NULL (nullable column), a missing key leaves the value ==='
alter table toast_t add column note text;
update toast_t set note = 'keep me';
prepare masked2 as
update toast_t t set note = case when x.m ? 'note' then x.note else t.note end
from jsonb_to_recordset($1::jsonb) as x(id int, m jsonb, note text) where t.id = x.id;
execute masked2('[{"id":1,"m":["note"],"note":null},{"id":2,"m":[]}]');
select id, note is null as note_is_null from toast_t where id in (1, 2) order by id;

\echo '=== D: HOT - a masked update that leaves the indexed column untouched stays a heap-only update ==='
create index on toast_t (n);
vacuum toast_t;
select pg_stat_reset_single_table_counters('toast_t'::regclass);
select jsonb_agg(jsonb_build_object('id', g, 'm', jsonb_build_array('title'), 'title', 'hot ' || g))::text as j from generate_series(1, 200) g \gset
execute masked(:'j');
select pg_stat_force_next_flush();
select pg_sleep(0.6);
select n_tup_upd, n_tup_hot_upd from pg_stat_user_tables where relname = 'toast_t';
drop table toast_t;
