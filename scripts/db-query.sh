#!/usr/bin/env bash
#
# Read-only query against the marketdump PRODUCTION Postgres.
# Path: local -> ssh root@server -> docker exec <pg container> -> psql (unix socket, trust auth).
#
# No DB password is ever placed on a command line: psql connects over the container's
# local unix socket, and the session is forced read-only so an accidental write fails.
#
# Usage:
#   scripts/db-query.sh "select 1;"        # SQL as an argument
#   scripts/db-query.sh < query.sql        # SQL from a file / stdin
#
# NOTE: requires SSH access to the Coolify host from this machine (key-based).
set -euo pipefail

SERVER="root@<HOST_IP>"
DB_UUID="<DB_UUID>"   # marketdump-db: Coolify network alias / container-name prefix
PG_USER="marketdump"
PG_DB="marketdump"

SQL="${1:-$(cat)}"

# SSH_KEY overrides the identity; defaults to the Coolify server key saved locally.
SSH_KEY="${SSH_KEY:-$HOME/.ssh/coolify_md}"
SSH_OPTS=(-o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)
if [ -n "$SSH_KEY" ] && [ -f "$SSH_KEY" ]; then
  SSH_OPTS+=(-o IdentitiesOnly=yes -i "$SSH_KEY")
fi

ssh "${SSH_OPTS[@]}" "$SERVER" \
  "docker exec -i \$(docker ps -qf name=$DB_UUID | head -1) psql -U $PG_USER -d $PG_DB -P pager=off -v ON_ERROR_STOP=1" <<EOF
set default_transaction_read_only = on;
$SQL
EOF
