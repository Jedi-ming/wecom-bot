#!/usr/bin/env bash
# Generic launcher for a public MySQL MCP server speaking MCP 2024-11-05 with mysql_query(sql).
# Required env: MYSQL_USER, MYSQL_DB. Optional env: MYSQL_HOST (127.0.0.1), MYSQL_PORT (3306), MYSQL_PASS.
# Write operations are forced off by default; the bot also enforces read-only SQL independently.
set -euo pipefail

export MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
export MYSQL_PORT="${MYSQL_PORT:-3306}"
: "${MYSQL_USER:?Set MYSQL_USER to a dedicated read-only MySQL account}"
: "${MYSQL_DB:?Set MYSQL_DB to the database name (used by DATABASE() in schema tools)}"
export MYSQL_PASS="${MYSQL_PASS:-${MYSQL_PASSWORD:-}}"

export ALLOW_INSERT_OPERATION=false
export ALLOW_UPDATE_OPERATION=false
export ALLOW_DELETE_OPERATION=false
export ALLOW_DDL_OPERATION=false
export npm_config_prefer_offline=true

MCP_SERVER_VERSION="${MCP_MYSQL_VERSION:-2.0.9}"
exec npx -y "@benborla29/mcp-server-mysql@${MCP_SERVER_VERSION}"
