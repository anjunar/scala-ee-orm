# Evidence for `docs/ARCHITECTURE.md` (draft 0.2)

Raw output of the experiments E-O2 to E-O7 and notes on the sources E-O1, E-O8 and E-O9. The register is section 16
of the architecture document.

## Environment

* PostgreSQL 18.6 for Windows, a throwaway cluster on port 54329, `trust` authentication, `shared_buffers = 256MB`,
  everything else default. **Not PostgreSQL 19**: it is not installed on the machine this was written on.
* Windows 11, loopback, a development machine that was not quiet. Timings vary by a factor of two between runs.
* JDK 25.0.4 (GraalVM 25.3.4.1), pgJDBC 42.7.13, Scala 3.9.0, sbt 2.1.2.

## Running it again

```bash
# a cluster for the laboratory (any PostgreSQL 18 or 19 will do; q.sh assumes port 54329 and user postgres)
initdb -D data -U postgres -A trust -E UTF8 --locale=C
pg_ctl -D data -o "-p 54329 -c listen_addresses=127.0.0.1 -c shared_buffers=256MB" -w start
bash lab/q.sh createdb lab
bash lab/q.sh psql -X -q -d lab -f lab/01-schema.sql          # 100,000 orders, 800,000 lines, 200,000 shipments

bash lab/q.sh psql -X -q -d lab -f lab/02-write-semantics.sql # E-O2
bash lab/03-concurrency.sh                                    # E-O3
bash lab/04-lock-read.sh                                      # E-O3, locking read
bash lab/q.sh pgbench -n -M prepared -T 8 -c 1 -f lab/bench/read-N.sql lab   # E-O4, likewise read-B, read-T, read-U
java -cp postgresql-42.7.13.jar lab/bench/WriteBench.java     # E-O5
java -cp postgresql-42.7.13.jar lab/bench/WriteBench2.java    # E-O5 detail
bash lab/q.sh psql -X -q -d lab -f lab/05-masked-update.sql   # E-O6
bash lab/q.sh psql -X -q -d lab -f lab/06-hot-and-plan.sql    # E-O6, heap-only updates and the plan
```

E-O7, the query DSL prototype in `lab/dsl`: copy the scalar sources of the Property core
(`scala-ee-property/core/src/main/scala/com`, without `internal/ListNode.scala`, `internal/SetMapNodes.scala` and
`internal/CollectionNode.scala`, which did not compile on 3 December 2026 because the collection types they name were
not in the tree yet) into `lab/dsl/src/main/scala/`, then `sbt --server -batch run` in `lab/dsl`.

The write experiments change the laboratory data (versions, statuses, lines of the orders they touch); the schema
script restores it.
