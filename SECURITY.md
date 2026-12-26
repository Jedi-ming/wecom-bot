# Security Policy

## Supported versions

Security fixes target the `main` branch and the latest tagged release.

## Reporting a vulnerability

Please **do not** open a public issue for security vulnerabilities, leaked credentials, prompt-injection escapes of SQL guards, or authorization bypasses.

Use GitHub's private vulnerability reporting on this repository (**Security → Report a vulnerability**) or contact the maintainer privately through GitHub. Include a minimal reproduction and the affected commit hash. We aim to acknowledge reports within 72 hours.

## Deployment security checklist

- **Never commit `local.env`, `.env`, database dumps, or screenshots with real IDs.** Both are ignored by `.gitignore`; CI also runs `scripts/scan-public.sh`.
- **One Bot, one long connection.** Two processes using the same `WECOM_BOT_ID` kick each other offline. Use separate Bot credentials for development.
- **Admin console.** `/admin` uses HTTP Basic (`admin` / `ADMIN_PASSWORD`) and returns `403` when no password is configured. Set a strong password and place it behind HTTPS or a VPN in shared environments.
- **Read-only databases.** Use dedicated MySQL accounts granted only `SELECT`. The bot also validates single-statement `SELECT` SQL, blocks sensitive columns, checks `EXPLAIN` plans for large scans (>200,000 rows), applies `LIMIT 100` and `MAX_EXECUTION_TIME(10000)`, and launches MCP scripts with write flags disabled.
- **Allowlist tools.** Only userids listed in `BOT_ALLOWED_USERS` receive data, log, code or meeting tools.
- **Never share production Bot credentials with demo or test runs.** Demo mode (`SPRING_PROFILES_ACTIVE=demo`) explicitly ignores `WECOM_*` credentials and uses an in-memory database.
