#!/usr/bin/env bash
#
# Read-only exporter for the offline decision-replay fixture.
#
# Wraps scripts/db-query.sh (which forces a read-only transaction), runs
# docs/ops/loop/sql/decision_replay_fixture.sql, and writes a LOCAL JSON fixture. It NEVER writes to the
# DB. The :app:decisionReplay harness reads only this file (never the prod DB) at compute time.
#
# Usage:
#   scripts/export-decision-replay-fixture.sh                 # -> app/build/decision-replay/fixture.json
#   scripts/export-decision-replay-fixture.sh /tmp/fix.json   # custom output path
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SQL_FILE="$ROOT/docs/ops/loop/sql/decision_replay_fixture.sql"
OUT="${1:-$ROOT/app/build/decision-replay/fixture.json}"

mkdir -p "$(dirname "$OUT")"

# The SQL sets unaligned/tuples-only so the value prints raw; `grep '^{'` isolates the single JSON line
# from psql command tags (e.g. the read-only SET echo). db-query.sh reads SQL from stdin.
bash "$HERE/db-query.sh" < "$SQL_FILE" | grep '^{' > "$OUT"

CASES=$(grep -o '"decision_id"' "$OUT" | wc -l | tr -d ' ')
echo "wrote $OUT ($CASES cases)"
