#!/usr/bin/env bash
# E-O3: two real connections. Writer A takes the root's version guard and deletes a line, then stays open for
# 3 s. Writer B starts while A is uncommitted, with the same (soon stale) version, and wants to change the
# quantity of the very line A deletes. Server-side timestamps show the overlap.
cd "$(dirname "$0")"
PSQL=(bash q.sh psql -X -q -d lab)

SAVE="with guard as (
  update orders o set version = o.version + 1, status = x.status
  from jsonb_to_recordset(\$1::jsonb) as x(id uuid, expected int, status text)
  where o.id = x.id and o.version = x.expected
  returning o.id, o.version
), del as (
  delete from order_lines l using guard g, jsonb_array_elements_text(\$2::jsonb) d(id)
  where l.order_id = g.id and l.id = d.id::uuid returning 1
), upd as (
  update order_lines l set quantity = x.quantity
  from guard g, jsonb_to_recordset(\$3::jsonb) as x(id uuid, quantity int)
  where l.order_id = g.id and l.id = x.id returning 1
)
select coalesce((select json_agg(json_build_array(id, version)) from guard)::text, 'GUARD EMPTY') as guard,
       (select count(*) from del) as del, (select count(*) from upd) as upd"

run_case () {   # $1 = isolation level of writer B, $2 = row offset to pick a fresh order
  local iso="$1"
  local oid=$("${PSQL[@]}" -Atc "select id from orders order by id offset $2 limit 1")
  local v=$("${PSQL[@]}" -Atc "select version from orders where id = '$oid'")
  local line=$("${PSQL[@]}" -Atc "select id from order_lines where order_id = '$oid' order by position limit 1")
  echo
  echo "=== writer B at $iso; order $oid, both writers read version $v ==="
  "${PSQL[@]}" <<SQL > a.out 2>&1 &
prepare save as $SAVE;
begin;
select 'A statement at ' || clock_timestamp()::time as t;
execute save('[{"id":"$oid","expected":$v,"status":"A"}]', '["$line"]', '[]');
select pg_sleep(3);
commit;
select 'A committed at ' || clock_timestamp()::time as t;
SQL
  sleep 1.5
  "${PSQL[@]}" <<SQL > b.out 2>&1
prepare save as $SAVE;
begin isolation level $iso;
select 'B statement at ' || clock_timestamp()::time as t;
execute save('[{"id":"$oid","expected":$v,"status":"B"}]', '[]', '[{"id":"$line","quantity":777}]');
select 'B returned at  ' || clock_timestamp()::time as t;
commit;
SQL
  wait
  echo "A:"; grep -v -E "^\s*$|^-+$|Zeile|pg_sleep|^\s+t\s*$" a.out | sed 's/^/   /'
  echo "B:"; grep -v -E "^\s*$|^-+$|Zeile|^\s+t\s*$" b.out | sed 's/^/   /'
  echo "final state: $("${PSQL[@]}" -Atc "select 'version=' || version || ' status=' || status || ' lines=' || (select count(*) from order_lines where order_id = o.id) || ' lines_with_qty_777=' || (select count(*) from order_lines where order_id = o.id and quantity = 777) from orders o where id = '$oid'")"
}

run_case "read committed" 900
run_case "repeatable read" 901
