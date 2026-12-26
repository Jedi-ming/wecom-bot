# Contributing

Thanks for considering a contribution to wecom-bot.

## Prerequisites

- JDK 8 or newer (the build targets Java 8 bytecode)
- Maven 3.6+

## Development workflow

1. Fork and branch from `main`.
2. Make focused changes and add offline unit tests. Tests must not require real WeCom, DeepSeek, MySQL, SLS or MCP credentials — use H2 in MySQL mode and local fake executables like the existing suite.
3. Run checks before opening a pull request:

   ```bash
   mvn -B test
   bash scripts/scan-public.sh
   ```

4. Never commit `local.env` or real internal table names, userids, order IDs, domains, or tokens. Custom business handbook chapters belong in your deployment, while the default repository handbook stays generic and fictional.

## Reporting issues

Include reproduction steps, expected vs. actual behavior, Java version (`java -version`) and relevant log lines with secrets and customer data redacted.
