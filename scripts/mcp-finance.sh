#!/usr/bin/env bash
# Wrapper template for the second logical database slot ("finance").
# Copy to scripts/db2.local.sh (git-ignored via *.local.sh) and export MYSQL_HOST, MYSQL_PORT,
# MYSQL_USER, MYSQL_PASS, MYSQL_DB locally before the exec line, or set them in the parent OS environment.
set -euo pipefail
exec "$(cd "$(dirname "$0")" && pwd)/mcp-mysql.sh" "$@"
