#!/usr/bin/env bash
# Example wrapper for the second logical database slot ("finance").
set -euo pipefail
export MYSQL_DB="${MYSQL_DB:-demo_finance}"
exec "$(cd "$(dirname "$0")" && pwd)/mcp-mysql.sh" "$@"
