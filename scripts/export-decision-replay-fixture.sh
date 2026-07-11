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

# grep -o exits 1 on zero matches; guard each (|| true) so `set -o pipefail` doesn't abort a valid export
# that simply has no cases or no directional non_actions yet.
CASES=$( { grep -o '"decision_id"' "$OUT" || true; } | wc -l | tr -d ' ')
NONACT=$( { grep -o '"non_action_id"' "$OUT" || true; } | wc -l | tr -d ' ')
# candidate_points (schema v3): each carries exactly one "decision_ts_ms" key (unique to that section).
CANDPTS=$( { grep -o '"decision_ts_ms"' "$OUT" || true; } | wc -l | tr -d ' ')
# direction_evaluations (schema v4): each row carries exactly one "evaluated_at_ms" key (unique to that section).
DIREVALS=$( { grep -o '"evaluated_at_ms"' "$OUT" || true; } | wc -l | tr -d ' ')
DARKEVALS=$( { grep -o '"dark": *true' "$OUT" || true; } | wc -l | tr -d ' ')
echo "wrote $OUT ($CASES cases, $NONACT non_actions, $CANDPTS candidate_points, $DIREVALS direction_evaluations of which $DARKEVALS dark)"
