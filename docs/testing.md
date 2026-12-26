# Testing

Current suite: **383 automated tests** (0 external network dependencies).

All automated tests run **offline**: H2 in MySQL mode, in-process JDK HTTP servers, fake WebSocket frames and temporary fake MCP/CLI scripts. No WeCom connection, MySQL server, DeepSeek API key or Aliyun credentials are needed.

## Run the suite

```bash
mvn -B test
# JDK 8 explicitly:
JAVA_HOME=/path/to/jdk8 mvn -B test
# Single test class / method:
mvn -B test -Dtest=DemoModeTest
mvn -B test -Dtest=DataQueryTest#C3_rejectUnsafeSqlBeforeStart
```

## Test groups

| Area | Test classes | What they cover |
|---|---|---|
| Channel: WeChat customer service (kf) | `ChatTest`, `WxJavaGatewayTest`, `WiringTest` | Signature/AES callback validation, cursor sync, message recall, handoff rules, lease takeover, outbox retry and crash recovery, context isolation |
| Channel: WeCom AI bot (WebSocket) | `BotGatewayTest` | Long-connection protocol, streaming progress frames (`<think>`), 10-minute stream deadline, group/single chat keys, connection replacement and fallback push |
| Agent engine & tools | `DataQueryTest`, `DeepSeekClientTest`, `RedactorTest` | Read-only SQL parser and `EXPLAIN` guards, schema/index metadata tools, MCP process-group supervision and timeouts, code grep/read path jail, SLS compaction, token budget, reversible redaction, reasoning payload rules |
| Meetings & workflow | `MeetingWorkflowTest`, `WecomCliTest` | Contact disambiguation, freebusy cards, strict confirmation matching, state machine `WAITING → RUNNING → DONE/FAILED/UNKNOWN`, token refresh `853004`, permission-expiry re-auth, crash replay without duplicate meetings |
| FAQ & admin | `FaqKnowledgeBaseTest`, `AdminTest` | Bigram scoring, FAQ CRUD, stats/conversation endpoints, Basic auth |
| Offline demo profile | `DemoModeTest` | Proves `demo` profile never builds WeCom beans even when ambient `wecom.bot-id` / `wecom.bot-secret` are set, seeds H2 data and serves authenticated stats |

## CI checks

GitHub Actions runs:
1. `bash scripts/scan-public.sh` — blocks tracked local env files, developer machine paths and common secret patterns.
2. `mvn -B test` on Temurin JDK 8 and JDK 17 on clean GitHub-hosted runners (no `WECOM_*` or model credentials present; channel tests pin their properties explicitly).
3. `docker build` plus a live smoke check of `/admin/api/stats` inside the offline demo container.
