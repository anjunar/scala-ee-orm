#!/usr/bin/env bash
# Thin wrapper around the PostgreSQL 18 client tools for the throwaway lab cluster on port 54329.
PGBIN="/c/Program Files/PostgreSQL/18/bin"
tool="$1"; shift
exec "$PGBIN/$tool.exe" -h 127.0.0.1 -p 54329 -U postgres "$@"
