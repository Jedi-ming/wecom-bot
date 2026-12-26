#!/usr/bin/env bash
# Example wrapper for the first logical database slot ("erp").
# Set MYSQL_DB / MYSQL_HOST / MYSQL_USER / MYSQL_PASS in your environment or local.env launch environment.
set -euo pipefail
export MYSQL_DB="${MYSQL_DB:-demo_erp}"
exec "$(cd "$(dirname "$0")" && pwd)/mcp-mysql.sh" "$@"
