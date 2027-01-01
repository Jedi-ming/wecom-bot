#!/usr/bin/env bash
# Start the offline demo on http://127.0.0.1:18099/admin (default login: admin / demo-admin).
# Uses H2 in-memory DB and DemoGateway. Even ambient WECOM_* variables cannot open a WeCom connection.
set -euo pipefail
cd "$(cd "$(dirname "$0")/.." && pwd)"

# Strip any real WeCom credentials from this process's environment just to be extra safe.
unset WECOM_BOT_ID WECOM_BOT_SECRET WECOM_CORP_ID WECOM_SECRET WECOM_CALLBACK_TOKEN WECOM_CALLBACK_AES_KEY

export SPRING_PROFILES_ACTIVE=demo
export SERVER_ADDRESS=127.0.0.1
if [ -f ./mvnw ]; then
  exec ./mvnw spring-boot:run -Dspring-boot.run.profiles=demo "$@"
else
  exec mvn spring-boot:run -Dspring-boot.run.profiles=demo "$@"
fi
