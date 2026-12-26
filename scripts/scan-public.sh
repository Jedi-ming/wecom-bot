#!/usr/bin/env bash
# Generic public-safety gate: blocks tracked local env files, developer machine paths and common secret formats.
# Never prints matched secret values, only file names and line numbers.
set -euo pipefail
cd "$(cd "$(dirname "$0")/.." && pwd)"

if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  files=$(git ls-files --cached --others --exclude-standard)
  tracked=$(git ls-files)
  for forbidden in local.env .env target; do
    if echo "$tracked" | grep -qE "(^|/)${forbidden}($|/)"; then
      echo "FORBIDDEN TRACKED PATH: $forbidden" >&2
      exit 1
    fi
  done
else
  files=$(find . -type f -not -path './target/*' -not -path './.git/*' | sed 's#^\./##')
fi

path_re='/Users/[A-Za-z0-9._-]+|/home/[A-Za-z0-9._-]+'
secret_re='sk-[A-Za-z0-9]{30,}|gho_[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{20,}|glpat-[A-Za-z0-9_-]{20,}|-----BEGIN ([A-Z]+ )?PRIVATE KEY-----|[A-Za-z0-9_]+://[^/[:space:]:]+:[^/@[:space:]]+@[^/[:space:]]+'

fail=0
while IFS= read -r f; do
  [ -z "$f" ] && continue
  case "$f" in scripts/scan-public.sh|target/*|.git/*) continue ;; esac
  [ -f "$f" ] || continue
  if grep -Iq . "$f" 2>/dev/null || [ ! -s "$f" ]; then
    if grep -nE "$path_re" "$f" >/dev/null 2>&1; then
      echo "DEVELOPER MACHINE PATH FOUND IN: $f (lines: $(grep -nE "$path_re" "$f" | cut -d: -f1 | tr '\n' ','))" >&2
      fail=1
    fi
    if grep -nE "$secret_re" "$f" >/dev/null 2>&1; then
      echo "POSSIBLE SECRET OR CREDENTIAL URL FOUND IN: $f (lines: $(grep -nE "$secret_re" "$f" | cut -d: -f1 | tr '\n' ','))" >&2
      fail=1
    fi
  fi
done <<< "$files"

if [ "$fail" -ne 0 ]; then
  exit 1
fi
echo "public-safety scan passed ($(echo "$files" | grep -c . || true) files checked)"
