#!/usr/bin/env bash
# E-O3b: may a locking load be ONE statement? Writer A bumps the root's version and deletes a line, then stays open
# for 3 s. Reader B starts meanwhile and reads the graph (version, number of lines) with a row lock on the root.
#   case 1: lock and graph in one statement (SELECT ... FOR NO KEY UPDATE OF the root, children in a subquery)
#   case 2: lock the root first, read the graph with a second statement
cd "$(dirname "$0")"
PSQL=(bash q.sh psql -X -q -d lab)
EXPR="json_build_array(o.version, (select count(*) from order_lines l where l.order_id = o.id))::text"

run_case () {   # $1 = label, $2 = row offset, $3 = B's statements (OID is replaced)
  local oid=$("${PSQL[@]}" -Atc "select id from orders order by id offset $2 limit 1")
  echo
  echo "=== $1"
  echo "    order $oid; [version, lines] before: $("${PSQL[@]}" -Atc "select $EXPR from orders o where o.id = '$oid'")"
  "${PSQL[@]}" <<SQL > a.out 2>&1 &
begin;
update orders set version = version + 1 where id = '$oid';
delete from order_lines where order_id = '$oid' and position = 0;
select pg_sleep(3);
commit;
SQL
  sleep 1.5
  "${PSQL[@]}" -At <<SQL 2>&1 | sed 's/^/    B: /'
begin;
${3//OID/$oid}
commit;
SQL
  wait
  echo "    committed state [version, lines]: $("${PSQL[@]}" -Atc "select $EXPR from orders o where o.id = '$oid'")"
}

run_case "case 1: lock and graph in ONE statement, read committed" 910 \
  "select 'locked read, one statement : ' || $EXPR from orders o where o.id = 'OID' for no key update of o;
select 'plain read, next statement : ' || $EXPR from orders o where o.id = 'OID';"

run_case "case 2: lock FIRST, then read the graph, read committed" 911 \
  "select 'lock on the root taken     : ' || o.version from orders o where o.id = 'OID' for no key update of o;
select 'graph read, next statement : ' || $EXPR from orders o where o.id = 'OID';"
