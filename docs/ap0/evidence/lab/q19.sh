#!/usr/bin/env bash
# The laboratory wrapper of docs/evidence/lab/q.sh, for PostgreSQL 19's client tools (AP0): the throwaway cluster on
# port 54329, user postgres, trust. PGBIN overrides the directory.
PGBIN="${PGBIN:-/c/Program Files/PostgreSQL/19/bin}"
tool="$1"; shift
exec "$PGBIN/$tool.exe" -h 127.0.0.1 -p 54329 -U postgres "$@"
