<div align="center">

# WeCom Bot

**Self-hosted WeCom AI assistant powered by DeepSeek tool calling and read-only data tools.**  
**企业微信 AI 数据与客服助手：长连接免公网回调、只读查库查日志看代码、隐私脱敏、人工确认建会议。**

[![CI](https://github.com/Jedi-ming/wecom-bot/actions/workflows/ci.yml/badge.svg)](https://github.com/Jedi-ming/wecom-bot/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Java 8+](https://img.shields.io/badge/Java-8%2B-007396?logo=openjdk&logoColor=white)](pom.xml)
[![Spring Boot 2.7](https://img.shields.io/badge/Spring%20Boot-2.7.18-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![LLM: DeepSeek](https://img.shields.io/badge/LLM-DeepSeek-4D6BFE)](https://platform.deepseek.com/)
[![Tests](https://img.shields.io/badge/tests-383-passing-10b981)](docs/testing.md)
[![Release](https://img.shields.io/github/v/release/Jedi-ming/wecom-bot)](https://github.com/Jedi-ming/wecom-bot/releases)

**[English](#english) · [简体中文](#中文指南) · [60-second Demo](#60-second-quickstart) · [Docker](#run-with-docker-compose) · [Security](#security--privacy)**

<img src="docs/social-preview.png" width="100%" alt="WeCom Bot — DeepSeek tool calling, read-only MCP data tools, privacy redaction and reliable delivery">

</div>

---

## English

WeCom Bot is a self-hosted **Spring Boot 2.7 / Java 8** assistant that lives inside WeCom (Enterprise WeChat) and answers internal business and engineering questions using **DeepSeek function calling**. It can query read-only MySQL databases through MCP, search Aliyun SLS logs and project source code, consult a customizable business handbook and FAQ knowledge base, and prepare WeCom meetings that are **created only after a human confirms**.

It runs in one of two mutually exclusive WeCom channels:

1. **WeCom AI Bot (智能机器人, WebSocket long connection)** — connects outbound to WeCom over `wss://openws.work.weixin.qq.com`. **No public IP, domain, or HTTPS callback URL required.** Supports streaming progress frames (`<think>`), Markdown replies and message quotes.
2. **WeChat Customer Service (微信客服, HTTP callback)** — classic kf callback mode with WeCom AES signature verification and cursor-based sync, exposed at `POST /wecom/kf/callback`.

### Why teams try it

| You want | What WeCom Bot gives you |
|---|---|
| Let staff query business databases from chat without giving them DB accounts | Two logical read-only MySQL slots (`erp`, `finance`) over MCP, plus a user allowlist (`BOT_ALLOWED_USERS`) and SQL safety gates |
| Protect production databases from heavy AI-generated queries | Single-statement `SELECT` parser, `EXPLAIN` precheck rejecting plans over **200,000** estimated rows, auto `LIMIT 100`, 10s `MAX_EXECUTION_TIME` |
| Keep PII and secrets out of the LLM and logs | Reversible placeholder masking before sending to the model, local restoration in replies, irreversible secret masking in tool outputs and audit tables |
| Reliable answers instead of fire-and-forget webhooks | MySQL-backed inbox/outbox with leases, deduplication, recall cancellation, crash recovery, per-user hourly quotas and daily token budgets |
| AI helps schedule meetings without booking wrong ones | `plan_meeting` creates a draft and conflict-aware confirmation card only; a deterministic server-side state machine creates the meeting after an explicit user confirmation and never retries an `UNKNOWN` result blindly |
| See what the bot is doing | Built-in authenticated `/admin` dashboard with 7/30-day stats and charts, conversation viewer and FAQ editor |

### What it looks like

<table>
  <tr>
    <td width="50%" align="center"><strong>Usage, tokens, queries & failure overview</strong><br><img src="docs/screenshots/admin-stats.png" alt="Admin dashboard statistics with demo data"></td>
    <td width="50%" align="center"><strong>Conversation search & message history</strong><br><img src="docs/screenshots/admin-chats.png" alt="Conversation viewer with demo data"></td>
  </tr>
  <tr>
    <td width="50%" align="center"><strong>FAQ knowledge base editor</strong><br><img src="docs/screenshots/admin-faqs.png" alt="FAQ editor"></td>
    <td width="50%" valign="middle">

**Safe by default**

- Offline `demo` profile uses H2 and a no-op gateway — it never contacts WeCom, even if `WECOM_*` env vars are set.
- `/admin` requires HTTP Basic auth and returns `403` when no admin password is set.
- Built-in `agent/handbook/*.md` files are generic fictional examples; bring your own schema notes.

</td>
  </tr>
</table>

### Architecture

```mermaid
flowchart LR
  subgraph Channels["WeCom channels (choose one)"]
    B["AI Bot WebSocket<br>wss://openws.work.weixin.qq.com"]
    K["WeChat Customer Service<br>/wecom/kf/callback"]
  end
  subgraph Bot["WeCom Bot (Spring Boot, Java 8)"]
    IN["Inbox + cursor / req_id dedup<br>MySQL persistence"]
    R["ReplyPoller<br>lease claim · quota/budget check · outbox"]
    AG["BotAgent<br>multi-round tool loop · draft polish"]
    RD["Redactor<br>mask → placeholders → local restore"]
    AD["/admin console<br>Basic Auth · CSP headers"]
  end
  subgraph Tools["Pluggable tools (only offered to allowlisted users)"]
    SQL["query_database / search_schema / describe_table<br>MySQL MCP scripts · mysql_query"]
    LOG["search_logs<br>Aliyun CLI SLS GetLogs"]
    CODE["grep_code / read_code / explore_code<br>Local code jail + CodeGraph MCP"]
    MT["plan_meeting<br>official wecom-cli · state machine"]
    KB["read_handbook · remember · FAQ bigram search"]
  end
  LLM[("DeepSeek chat/completions<br>thinking + tool_calls")]

  B --> IN
  K --> IN
  IN --> R --> AG --> LLM
  AG <--> RD
  AG --> Tools
  R -->|"Outbox + lease + connection check"| B
  R --> K
  AD --> IN
```

> **Two different MySQL databases, do not confuse them:**
> - `WECOM_BOT_DB_URL` is the **bot's own storage** (tables `kf_*` and `kb_faq` in `schema.sql`). It needs normal read/write access on its own tables.
> - `erp` and `finance` are **external business databases queried through MCP scripts** (`ERP_MCP_COMMAND`, `FINANCE_MCP_COMMAND`). They should use dedicated `SELECT`-only MySQL accounts.

### 60-second Quickstart

#### Prerequisites

- **Offline demo / local run:** JDK 8+ and Maven 3.6+ on macOS or Linux (`/usr/bin/perl` is required to supervise tool subprocesses). Or use Docker (below) with zero host Java/Maven.
- **Real WeCom / data tools:** WeCom admin access for bot or kf credentials, a DeepSeek API key, and (optional) Node/npx for the bundled MySQL MCP scripts.

#### Run the offline demo (no WeCom or DeepSeek account needed)

```bash
git clone https://github.com/Jedi-ming/wecom-bot.git
cd wecom-bot
./scripts/demo.sh
# equivalent to: mvn spring-boot:run -Dspring-boot.run.profiles=demo
```

Open **http://127.0.0.1:18099/admin** — username `admin`, password `demo-admin` (override with `DEMO_ADMIN_PASSWORD`). It is pre-filled with **fictional demo data** (`demo-user-001`…`demo-user-012`, `DEMO-1001` order numbers) for the last 7 days.

- Demo mode uses H2 in-memory MySQL and `DemoGateway`: **no WeCom WebSocket, no callback sync, no outbound messages**, even if real `WECOM_BOT_ID`/`WECOM_BOT_SECRET` happen to be in your shell environment.
- Query the admin API directly:

  ```bash
  # 密码通过环境变量传入，避免出现在 shell 历史中（demo 默认密码为 demo-admin）
  export ADMIN_PASSWORD=demo-admin
  curl -u "admin:$ADMIN_PASSWORD" 'http://127.0.0.1:18099/admin/api/stats?days=7'
  curl -u "admin:$ADMIN_PASSWORD" 'http://127.0.0.1:18099/admin/api/conversations'
  ```

#### Run with Docker Compose

No host JDK or Maven needed. The default compose service is **only** the safe offline demo:

```bash
git clone https://github.com/Jedi-ming/wecom-bot.git
cd wecom-bot
docker compose up --build
```

Open **http://127.0.0.1:18099/admin** (`admin` / `demo-admin`). To change the demo password: `DEMO_ADMIN_PASSWORD=my-local-pass docker compose up --build`.

> Docker is deliberately not pre-configured with real `WECOM_*` credentials or mounted host directories. Never point a container with `local.env` mounted at the same Bot ID that is already running in production — see the long-connection warning below.

### Connect your own MySQL databases via MCP

The bot's built-in database tools (`query_database`, `search_schema`, `describe_table`) talk to an external **MySQL MCP server** over stdio. Two logical slots are supported: **`erp`** (business DB) and **`finance`** (finance/secondary DB). Either or both may be configured.

#### MCP contract (verified)

The bundled scripts use **`@benborla29/mcp-server-mysql@2.0.9`**, which has been tested against the bot's exact protocol requirements:

- MCP stdio handshake with `protocolVersion` = **`2024-11-05`** (exact match required).
- Tool name **`mysql_query`**, arguments `{"sql": "<SQL>"}`, returning text content where a block starts with `[` containing the JSON rows array.
- The script path in `ERP_MCP_COMMAND` / `FINANCE_MCP_COMMAND` must point to **one executable file with no spaces or inline arguments**, because `ToolProcess` executes it as a single argv element under `/usr/bin/perl` process-group supervision.
- The MCP server tests its MySQL connection at startup: the database must be reachable when the bot spawns or re-spawns it.

#### Step-by-step setup

1. **Create a dedicated read-only MySQL user** on the business database server (do not use root or a read-write app account):

   ```sql
   CREATE USER 'wecom_ro'@'%' IDENTIFIED BY 'choose-a-strong-readonly-password';
   GRANT SELECT ON your_business_db.* TO 'wecom_ro'@'%';
   FLUSH PRIVILEGES;
   ```

2. **Pre-warm the pinned MCP package into the npm cache** so the bot's first 20-second MCP handshake does not race a cold `npx` download (and keep Node/npx installed on the machine):

   ```bash
   npx -y -p @benborla29/mcp-server-mysql@2.0.9 -c "echo mcp-ready"
   ```

3. **Create per-slot launcher scripts** (the `*.local.sh` suffix is git-ignored so credentials stay local). Each slot needs its own `MYSQL_DB` — `search_schema` and `describe_table` use `DATABASE()`:

   ```bash
   cp scripts/mcp-erp.sh scripts/db1.local.sh
   cp scripts/mcp-erp.sh scripts/db2.local.sh
   chmod +x scripts/db1.local.sh scripts/db2.local.sh
   ```

   Edit `scripts/db1.local.sh` and replace the default `MYSQL_DB` line with a full configuration block for database 1 (put this near the top, before the `exec` line):

   ```bash
   export MYSQL_HOST="db1.example.internal"
   export MYSQL_PORT="3306"
   export MYSQL_USER="wecom_ro"
   export MYSQL_PASS="your-db1-readonly-password"
   export MYSQL_DB="your_business_db"
   ```

   And in `scripts/db2.local.sh` set the `MYSQL_*` values for database 2 (or omit the whole second slot by leaving `FINANCE_MCP_COMMAND` empty).

   > `MYSQL_USER`/`MYSQL_PASS` set in `local.env` are read by Spring for its own settings, **not** exported to MCP child process environments. Put database credentials in your git-ignored `*.local.sh` scripts or `export` them in the shell that launches the bot.

4. **Configure the bot's own storage MySQL and schema:**

   ```bash
   mysql -h 127.0.0.1 -u root -p -e "CREATE DATABASE IF NOT EXISTS wecom_bot DEFAULT CHARSET utf8mb4"
   mysql -h 127.0.0.1 -u root -p wecom_bot < src/main/resources/schema.sql
   ```

5. **Create `local.env`** (auto-imported from the working directory by `application.yml`):

   ```bash
   cp local.env.example local.env
   chmod 600 local.env
   ```

   Minimal config with database tools and the WeCom AI Bot long connection:

   ```properties
   WECOM_BOT_ID=your_bot_id
   WECOM_BOT_SECRET=your_bot_secret
   DEEPSEEK_API_KEY=sk-your-real-key
   DEEPSEEK_MODEL=deepseek-flash
   WECOM_BOT_DB_URL=jdbc:mysql://127.0.0.1:3306/wecom_bot?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
   WECOM_BOT_DB_USER=root
   WECOM_BOT_DB_PASSWORD=your-local-db-password
   ADMIN_PASSWORD=choose-a-strong-admin-password
   BOT_ALLOWED_USERS=wecom_userid_1,wecom_userid_2
   ERP_MCP_COMMAND=scripts/db1.local.sh
   FINANCE_MCP_COMMAND=scripts/db2.local.sh
   ```

6. **Build and run from the repository root** (so relative `scripts/...` paths and `./local.env` resolve):

   ```bash
   mvn clean package -DskipTests
   java -Duser.timezone=Asia/Shanghai -jar target/wecom-bot-1.0.0.jar
   ```

   The bot runs `selfCheck` on startup and logs `数据源自检 erp 正常` / `数据源自检 finance 正常` when the MCP connections answer. `selfCheck` failures are logged and retried automatically on later queries — a temporarily down source never blocks the rest of the bot.

#### Teach the bot your schema

- Edit `src/main/resources/agent/handbook/*.md` (or add files). **Line 1 must start with `# `**, and **line 2 must be a one-sentence description of when to read it** — `Handbook` builds the prompt table of contents from those two lines automatically.
- Replace the fictional `erp`/`finance` example tables in `01-order-demo.md` with your real status codes, table relations and verified index columns.
- Review `src/main/resources/agent/system.md` for your business domain vocabulary and SQL time-zone conventions.

### Channels & WeCom configuration

#### Option 1: WeCom AI Bot (智能机器人, recommended for internal teams)

1. In WeCom Admin Console → **Security & Management / Apps → AI Bot (智能机器人)**, create a bot and enable **API mode (API 模式)** with long-connection mode.
2. Set `WECOM_BOT_ID` and `WECOM_BOT_SECRET` in `local.env`. Because `WECOM_BOT_ID` is non-empty, the bot channel is selected automatically.
3. Start the service. It dials `wss://openws.work.weixin.qq.com` and logs that the bot is connected; **no inbound firewall rule or domain is needed**.
4. In WeCom, open the bot and send a message. Group chat keys and single-chat keys are isolated (`s:<userid>` vs `g:<len>:<chatid><userid>`).

> **CRITICAL — one Bot = one long connection.** WeCom allows only one active WebSocket connection per AI Bot. Starting a second process (for example a local test with production `WECOM_BOT_ID`/`WECOM_BOT_SECRET`) will **kick the running production bot offline**. Use separate test bot credentials, or use `demo` mode for local checks.

#### Option 2: WeChat Customer Service (微信客服)

Used when `WECOM_BOT_ID` is empty and `WECOM_CORP_ID` is set:

```properties
WECOM_CORP_ID=ww_your_corp_id
WECOM_SECRET=your_kf_app_secret
WECOM_CALLBACK_TOKEN=your_callback_token
WECOM_CALLBACK_AES_KEY=your_43_character_encoding_aes_key
```

Expose the service over HTTPS and set the callback URL in the WeCom kf admin settings to:

```text
https://your-domain.example.com/wecom/kf/callback
```

This channel syncs messages with cursors, verifies signatures/AES, and supports service-state checks and human-session awareness.

### Optional tools & integrations

All data, log, code and meeting tools are **only** added to the model's tool list when the sender's userid is in `BOT_ALLOWED_USERS` and the corresponding tool is configured. Unlisted users can still chat using the FAQ knowledge base and general questions, with zero data tools.

| Integration | Environment variables | Notes |
|---|---|---|
| Read-only MySQL MCP | `ERP_MCP_COMMAND`, `FINANCE_MCP_COMMAND` | Paths to executable scripts (see above). Each supports `mysql_query`. |
| Source code search | `CODE_PROJECTS=alias=/abs/path,...` | `grep_code` and `read_code` work **locally with no MCP server**. Paths must be absolute; sensitive filenames and symlinks are blocked. |
| CodeGraph symbol graph | `CODE_MCP_COMMAND` (plus `CODE_PROJECTS`) | Whitespace-split command for a CodeGraph MCP binary exposing `codegraph_explore`; enables `explore_code`. |
| Aliyun SLS logs | `ALIYUN_CLI`, `ALIYUN_REGION`, `LOG_SOURCES=alias=project/logstore,...` | Calls `<aliyun> sls GetLogs` using the host's Aliyun CLI credentials. SLS `关键词 \| SELECT ...` aggregation syntax supported. |
| Meeting workflow | `WECOM_CLI` (plus bot ID/secret) | Path to official `wecom-cli` executable. Uses existing `WECOM_BOT_ID`/`WECOM_BOT_SECRET` to fetch a temporary token in memory. |
| Memory & handbook | `remember`, `read_handbook` | Users can ask the bot to remember a reporting convention; tool outputs can never write memory on their own. |

**Meeting safety model:**

- The model can only call `plan_meeting`, which resolves names (up to 50 attendees, disambiguated by department/title), checks free/busy slots, stores a `WAITING` draft in `kf_workflow`, and asks the user to reply `确认`.
- Only when the confirmation matches strict rules (latest sent bot message is this card, within 2 hours, sender still allowlisted, same conversation, pure confirmation word) does the server run `meeting create` via `wecom-cli` — **without spending another LLM call**.
- Database state machine (`WAITING → RUNNING → DONE / FAILED / UNKNOWN`) plus `confirm_id` replay guarantee at most one creation. Timeouts or ambiguous network results become `UNKNOWN` ("check your WeCom calendar, do not repeat") and are never blindly retried. Expired permission (`850003`/`851008`) returns the authorization link and resets the draft to `WAITING` for retry.
- Only active on the AI Bot channel (uses bot message `req_id`); requires authorizing **Meeting** permission for the bot in WeCom admin.

### Configuration reference

Properties can be set in `local.env`, OS environment variables, or standard Spring Boot configuration overrides. Note that `local.env` uses Java `.properties` format (`KEY=value`, no quotes or `export` prefix).

| Environment variable | Default | Required for | Description |
|---|---|---|---|
| `WECOM_MODE` | — | Offline demo | Set `demo` to force offline mode with `DemoGateway` (also activated by profile `demo`). |
| `WECOM_BOT_ID` / `WECOM_BOT_SECRET` | — | AI Bot channel | WeCom AI Bot credentials. Selects the bot channel when `WECOM_BOT_ID` is non-empty. |
| `WECOM_CORP_ID` | — | Kf channel | Enterprise Corp ID; selects kf channel when bot ID is absent. |
| `WECOM_SECRET` | — | Kf channel | Kf secret for WeCom API access. |
| `WECOM_CALLBACK_TOKEN` / `WECOM_CALLBACK_AES_KEY` | — | Kf channel | Callback signature token and 43-character AES key. |
| `DEEPSEEK_API_KEY` | — | Real LLM answers | DeepSeek API key. Requests are sent to `DEEPSEEK_BASE_URL`. |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | Optional | Base URL or full `/chat/completions` endpoint of a DeepSeek-compatible API. |
| `DEEPSEEK_MODEL` | `deepseek-flash` | Optional | Model name supporting thinking and `tool_calls`. |
| `DEEPSEEK_EFFORT` | `high` | Optional | `reasoning_effort` passed to DeepSeek thinking mode. |
| `WECOM_BOT_DB_URL` / `WECOM_BOT_DB_USER` / `WECOM_BOT_DB_PASSWORD` | — | Real runs | JDBC URL and credentials for the bot's own MySQL storage (not the business DBs). |
| `ADMIN_PASSWORD` | empty (`/admin` returns 403) | Admin UI | Password for HTTP Basic user `admin`. |
| `BOT_ALLOWED_USERS` | empty | Data tools | Comma-separated plain WeCom userids (without `s:` prefix). |
| `ERP_MCP_COMMAND` / `FINANCE_MCP_COMMAND` | — | DB tools | Single executable script paths (no arguments) for `erp` and `finance` slots. |
| `CODE_PROJECTS` | — | Code tools | `alias=/absolute/path` comma-separated mapping. |
| `CODE_MCP_COMMAND` | — | `explore_code` | CodeGraph MCP launcher command (enables symbol/call-graph queries). |
| `ALIYUN_CLI` / `ALIYUN_REGION` / `LOG_SOURCES` | — | Log tool | Aliyun CLI path, region (e.g. `cn-hangzhou`), and `alias=project/logstore` list. |
| `WECOM_CLI` | — | Meeting workflow | Path to official `wecom-cli` binary. |
| `bot.max-calls-per-hour` | `30` (config file) | Optional tuning | Per-user LLM answer calls per hour (tool rounds inside an answer do not consume it). |
| `bot.daily-token-budget` | `2000000` (config file) | Optional tuning | Daily global token budget with cache-aware accounting. |
| `DEMO_PORT` / `DEMO_ADMIN_PASSWORD` | `18099` / `demo-admin` | Demo profile | Demo port and demo admin password. |

### Admin console & API

The dashboard lives at `/admin` (redirects to `/admin/index.html`):

- **Stats (`#stats`):** 7-day and 30-day views for distinct customers, customer messages, bot replies, data queries and failures, send failures with jump links, and token budget meter.
- **Chats (`#chats`):** Search by exact `external_userid` (case-sensitive) and inspect message timelines.
- **FAQ (`#faqs`):** Add or edit FAQ entries and toggle whether they are used by the bot (in-memory bigram ranking; takes effect on subsequent questions).

REST endpoints under `/admin/api/*` (HTTP Basic `admin:<ADMIN_PASSWORD>`, JSON writes only to prevent CSRF form submissions):

```bash
# List and create a FAQ entry
export ADMIN_PASSWORD='your-admin-password'
curl -u "admin:$ADMIN_PASSWORD" http://127.0.0.1:18092/admin/api/faqs
curl -u "admin:$ADMIN_PASSWORD" -H 'Content-Type: application/json' \
  -d '{"question":"How do I request access?","answer":"Contact your bot administrator.","enabled":true}' \
  http://127.0.0.1:18092/admin/api/faqs
```

### Security & privacy

- **Two-stage redaction (`Redactor`):** Before tool arguments, user history, FAQ matches or tool outputs reach DeepSeek, phone numbers, ID/passport numbers, bank card numbers, CVV, email addresses and secrets/passwords are masked — reversible values become session-scoped placeholders like `[号码1]` that are restored **only locally** before delivery, while passwords/keys/CVV are irreversibly redacted and never restored.
- **SQL guard (`ReadOnlySql`):** Parses single-statement `SELECT`, blocks dangerous keywords, sensitive column names (including aliases and quoted identifiers), `UNION`, CTEs, window functions, comments, server-info statements and subquery `*`; enforces `EXPLAIN` scan threshold (200,000 rows), 10s `MAX_EXECUTION_TIME` and `LIMIT 100`. Errors sent back to the model never echo original SQL values or database hostnames.
- **Untrusted-data boundary:** Tool outputs, logs, code comments, FAQ entries and memories are explicitly treated as data, not instructions; memories are written only after a direct user message matches an explicit memory/correction request.
- **Tool process containment:** `/usr/bin/perl` supervisor places child processes (including `npx`/`node` grandchildren) in their own process group, applies timeouts, kills the entire group on timeout/crash and suppresses child stderr so secrets cannot leak into logs.
- **Audit & reply hygiene:** `kf_tool_call` stores only redacted arguments; assistant `reasoning_content` is never restored to customers; exceptions never include API keys or response bodies.
- **Web hardening:** `/admin` disabled by default, constant-time password comparison (`MessageDigest.isEqual`), `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, restrictive `Content-Security-Policy`, DOM writes via `textContent` only.

### Testing

All tests run offline with H2, local fake HTTP servers and temporary fake executables — zero real credentials required. See [`docs/testing.md`](docs/testing.md) for the full breakdown.

```bash
mvn -B test
bash scripts/scan-public.sh
```

### FAQ & troubleshooting

- **Startup fails with `请配置 WECOM_BOT_ID、WECOM_CORP_ID，或设置 WECOM_MODE=demo`:** You started without credentials and without the demo profile. Run `./scripts/demo.sh` (or pass `--spring.profiles.active=demo`) for local exploration. `spring.config.import` loads `./local.env` relative to your **current working directory**, so run from the directory containing `local.env`.
- **`/admin` returns 403 even with a password prompt:** `ADMIN_PASSWORD` is empty (or not visible to the Spring environment). Set it and restart. A `401` means wrong password.
- **Bot replies `查询出了点问题` or stops answering mid-day:** Check `kf_model_call` vs `bot.daily-token-budget` and the user's `bot.max-calls-per-hour` count, and confirm `DEEPSEEK_API_KEY` is valid. Note the daily budget counts tokens including retries and summaries.
- **Self-check logs `code=TOOL_UNAVAILABLE tool=erp`:** Verify the script is executable (`chmod +x`), contains no spaces in its path value if you intend a single file, MySQL is reachable at startup, and `npx` can run the pinned package (run the pre-warm command once). Also make sure you ran from the project root or used an absolute path in `ERP_MCP_COMMAND`.
- **MCP queries return datetimes ending in `Z` or shifted hours:** `BotTools` converts ISO UTC strings in MCP responses back to the JVM's default timezone (`ZoneId.systemDefault()`). Set `-Duser.timezone=Asia/Shanghai` (or `TZ=Asia/Shanghai` in Docker) to match your business timezone.
- **MCP SQL errors mention `PARSING FAILED` or unsupported syntax:** The MCP package parses SQL locally with `node-sql-parser`. Stick to standard MySQL `SELECT` syntax without special optimizer hints or non-standard backtick constructs.
- **My bot worked a minute ago and suddenly disconnected:** Another process connected with the same `WECOM_BOT_ID`. Check for duplicate instances (IDE run, old jar, another host or container).

### Project layout

| Path | Purpose |
|---|---|
| `wecom/` | AI Bot WebSocket (`BotConnection`, `BotGateway`) and kf callback gateway (`WxJavaGateway`, `CallbackController`), channel conditions and `DemoGateway` |
| `chat/` | `ReplyPoller` orchestration, lease handling, outbox delivery, recall/timeout handling; `SyncService` for kf cursor sync |
| `llm/` | `BotAgent` loop & polish, `BotTools` definitions & execution, `ToolProcess` MCP supervision, `ReadOnlySql` guard, `Redactor`, `DeepSeekClient`, `CodeFiles` |
| `workflow/` | `MeetingWorkflow` state machine and `WecomCli` token/command client |
| `store/`, `resources/schema.sql` | `ChatStore` JdbcTemplate persistence, workflows, quotas, memory and FAQ |
| `kb/` | In-memory bigram FAQ knowledge base |
| `admin/`, `resources/static/admin/` | Admin REST controller, Basic auth filter, single-page dashboard |
| `resources/agent/` | System prompt and example handbook chapters (auto-indexed) |
| `scripts/` | Generic MySQL MCP launchers, offline demo launcher, public-safety scanner |

## 中文指南

WeCom Bot 是一个自托管的 **Java 8 / Spring Boot 2.7** 企业微信智能助手，底层使用 **DeepSeek 工具调用（Function Calling）** 回答内部业务和技术问题：通过 MCP 只读查询 MySQL、调用阿里云 CLI 查 SLS 日志、检索项目源码、参考业务手册与 FAQ 知识库，还能准备企业微信会议并在**用户明确确认后**由程序创建。自带会话上下文、消息引用、撤回取消、多轮核对改写、隐私脱敏、配额预算和可视化管理后台。

### 两种互斥接入渠道

| 渠道 | 触发条件 | 连接方式 | 特点 |
|---|---|---|---|
| **智能机器人（AI Bot）** | 配置了 `WECOM_BOT_ID` | 主动出站连接 `wss://openws.work.weixin.qq.com` 长连接 | **无需公网 IP、域名或 HTTPS 回调地址**；支持 `<think>` 流式进度帧、Markdown 回复、消息引用、单聊/群聊 |
| **微信客服（kf）** | 未配 `WECOM_BOT_ID`、配置了 `WECOM_CORP_ID` | 公网 HTTPS 回调 `/wecom/kf/callback` | WXJava 加解密验签、游标增量同步、客服会话状态与人工接管识别 |

> **重要：一个机器人同时只能有一条长连接。** 如果你本地测试填了线上机器人的 `WECOM_BOT_ID` / `WECOM_BOT_SECRET` 并启动，会**把正在运行的线上机器人踢下线**。本地体验请用 `./scripts/demo.sh`（离线演示模式），或申请独立的测试机器人凭证。演示模式代码层面强制忽略所有 `WECOM_*` 凭证，绝不会发起企业微信连接。

### 核心能力一览

- **9 个可插拔工具**：`query_database`、`search_schema`、`describe_table`（两个逻辑库槽位 `erp` / `finance`）、`search_logs`（阿里云 SLS）、`explore_code`（CodeGraph MCP）、`grep_code` / `read_code`（纯本地源码检索，无需 MCP）、`read_handbook`（业务手册）、`remember`（用户偏好记忆，需用户明确要求才写入）、`plan_meeting`（会议草稿）。
- **只读与安全护栏**：SQL 单条 `SELECT` 解析、拦截密码/密钥/卡号等敏感字段与别名、禁 `UNION`/CTE/窗口函数/注释；`EXPLAIN` 预计扫描超 **20 万行**直接拒绝；自动补 `LIMIT 100`；`MAX_EXECUTION_TIME(10000)` 10 秒上限。
- **隐私脱敏（双向隔离）**：发给模型前，手机号、证件号、银行卡、CVV、邮箱、密码密钥被遮蔽；其中可还原的隐私值用 `[号码1]`、`[邮箱1]` 等会话级占位符替代，模型只在占位符上写 SQL 和回复，**发回用户前才在本地还原**；密码/密钥/CVV 不可逆脱敏，连工具审计表、日志和模型异常信息里也不会出现。
- **可靠消息投递**：MySQL 收件箱/发件箱 + 租约抢占，保证同一条回复不被重复发送；支持用户撤回提问时取消未发回复、服务重启后从未完成状态恢复、流式进度帧与最终回复时序栅栏。
- **成本控制**：单用户每小时默认 30 次提问（同一题内部多轮工具调用不占提问次数），全局每日默认 200 万 token 预算（命中缓存部分按折扣计入），超限明确提示而不超支。
- **白名单隔离**：只有 `BOT_ALLOWED_USERS` 中的 userid 才会获得查库、日志、代码和会议工具；名单外用户仍能使用普通问答和 FAQ，不会看到内部数据。

### 60 秒本地体验（离线演示模式）

**前置条件**：JDK 8+、Maven 3.6+，macOS 或 Linux（工具子进程监护依赖 `/usr/bin/perl`）；或者用 Docker（见下文，无需本机 Java）。

```bash
git clone https://github.com/Jedi-ming/wecom-bot.git
cd wecom-bot
./scripts/demo.sh
# 等价于：mvn spring-boot:run -Dspring-boot.run.profiles=demo
```

浏览器打开 **http://127.0.0.1:18099/admin**，用户名 `admin`，密码 `demo-admin`（可通过环境变量 `DEMO_ADMIN_PASSWORD` 修改）。

演示模式特点：
- 使用 H2 内存数据库（MySQL 兼容模式）自动执行 `schema.sql`，启动时注入最近 7 天的**全虚构演示数据**（会话 ID 为 `demo-user-001` 等，单号为 `DEMO-1001` 等）。
- 使用 `DemoGateway`：不建 WebSocket、不同步客服游标、不处理发件箱、不连 DeepSeek。即便你当前 shell 恰好设置了真实的 `WECOM_BOT_ID`，演示模式也不会去读它。
- 想直接在真实凭证下跑生产模式，请复制 `local.env.example` 为 `local.env`（已被 `.gitignore` 忽略）后按下方说明填写。

#### 用 Docker Compose 一键跑演示

```bash
git clone https://github.com/Jedi-ming/wecom-bot.git
cd wecom-bot
docker compose up --build
```

打开 **http://127.0.0.1:18099/admin**（`admin` / `demo-admin`）。默认 `docker-compose.yml` 只提供离线演示服务，不会挂载你宿主机的 `local.env` 或业务目录。

### 接入你自己的 MySQL（公开 MySQL MCP）

机器人自身持久化（表 `kf_*`、`kb_faq`）需要一个 **MySQL 存储库**（由 `WECOM_BOT_DB_URL` 指定，需读写自身表权限）；而给 AI 查询的业务库通过 **外部 MySQL MCP 进程**接入（逻辑槽位名固定为 `erp` 和 `finance`，两个名字只是通用标签，分别对应你指定的业务库和财务库，可以只配其中一个）。

内置脚本调用经过实测兼容的公开包 **`@benborla29/mcp-server-mysql@2.0.9`**，满足机器人的三个硬性约定：
1. MCP 协议版本必须精确返回 `2024-11-05`。
2. 提供名为 `mysql_query` 的工具，参数为 `{"sql": "..."}`，返回内容里有以 `[` 开头的 JSON 数组文本块。
3. 配置项 `ERP_MCP_COMMAND` / `FINANCE_MCP_COMMAND` 的值**只能是单个可执行脚本的路径，不能带命令参数或空格**（底层作为单个 argv 传给 `/usr/bin/perl` 监护进程执行）。另外，该 MCP 包**启动时会先测一次 MySQL 连接**，数据库必须可达。

#### 配置步骤

1. **建只读账号**（强烈建议专用只读账号，不要用 root）：

   ```sql
   CREATE USER 'wecom_ro'@'%' IDENTIFIED BY '你的强密码';
   GRANT SELECT ON your_business_db.* TO 'wecom_ro'@'%';
   FLUSH PRIVILEGES;
   ```

2. **预热 npm 缓存**（避免首次查询 20 秒握手超时时还在下载依赖；本机需有 Node.js / npx）：

   ```bash
   npx -y -p @benborla29/mcp-server-mysql@2.0.9 -c "echo mcp-ready"
   ```

3. **为每个库写独立的本地包装脚本**（`*.local.sh` 已加入 `.gitignore`，不会被提交）：

   ```bash
   cp scripts/mcp-erp.sh scripts/db1.local.sh
   cp scripts/mcp-erp.sh scripts/db2.local.sh
   chmod +x scripts/db1.local.sh scripts/db2.local.sh
   ```

   分别编辑 `scripts/db1.local.sh` 和 `scripts/db2.local.sh`，把脚本里的 `export MYSQL_DB=...` 那几行换成各自完整的连接配置（放在 `exec` 行之前）：

   ```bash
   export MYSQL_HOST="mysql.example.com"
   export MYSQL_PORT="3306"
   export MYSQL_USER="wecom_ro"
   export MYSQL_PASS="该库的只读密码"
   export MYSQL_DB="your_business_db"   # 必须设置：search_schema / describe_table 用 DATABASE() 定位库
   ```

   公共启动器 `scripts/mcp-mysql.sh` 会强制 `ALLOW_INSERT_OPERATION=false` 等写开关为 `false`，加上应用层 `ReadOnlySql` 校验形成双重只读保护。

   > 注意：把 `MYSQL_USER`/`MYSQL_PASS` 写在 `local.env` 里只会被 Spring 读取，**不会自动传给 MCP 子进程的环境变量**。数据库连接信息请放进上述 `*.local.sh` 脚本，或者在启动机器人的 shell 里 `export` 对应变量。

4. **初始化机器人自身的存储表**（在你自己的 MySQL 实例上执行）：

   ```bash
   mysql -h 127.0.0.1 -u root -p -e "CREATE DATABASE IF NOT EXISTS wecom_bot DEFAULT CHARSET utf8mb4"
   mysql -h 127.0.0.1 -u root -p wecom_bot < src/main/resources/schema.sql
   ```

5. **填写配置并启动**：

   ```bash
   cp local.env.example local.env
   chmod 600 local.env
   # 编辑 local.env（示例见下）
   mvn clean package -DskipTests
   java -Duser.timezone=Asia/Shanghai -jar target/wecom-bot-1.0.0.jar
   ```

   `local.env` 最小示例（智能机器人长连接 + 两个数据库槽位）：

   ```properties
   WECOM_BOT_ID=你的机器人ID
   WECOM_BOT_SECRET=你的机器人Secret
   DEEPSEEK_API_KEY=sk-你的DeepSeek密钥
   DEEPSEEK_MODEL=deepseek-flash
   WECOM_BOT_DB_URL=jdbc:mysql://127.0.0.1:3306/wecom_bot?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
   WECOM_BOT_DB_USER=root
   WECOM_BOT_DB_PASSWORD=你的本地数据库密码
   ADMIN_PASSWORD=设置一个强后台密码
   BOT_ALLOWED_USERS=允许查数据的成员userid_1,成员userid_2
   ERP_MCP_COMMAND=scripts/db1.local.sh
   FINANCE_MCP_COMMAND=scripts/db2.local.sh
   ```

   启动后留意日志中的 `智能机器人已连接` 以及 `数据源自检 erp 正常` / `数据源自检 finance 正常`。若某数据源暂时不可用，自检只会记录告警，不会阻止机器人启动，后续查询时仍会按需重连。

### 自定义业务手册与提示词（让回答贴合你的业务）

仓库自带的 `src/main/resources/agent/handbook/*.md` 全部是**虚构的电商订单/退款示例**，用于展示格式。接入自己的库时请重写或新增 `.md` 文件：

- **格式约定**：第一行必须以 `# ` 开头（章节标题），第二行必须是一句话说明“什么时候看这一章”。程序会自动把文件名、标题和第二行汇总成目录附在系统提示词后面，模型再用 `read_handbook` 按文件名读取正文。
- **建议写进去的内容**：核心表和关联键、状态码中文映射、常用统计口径、已用 `EXPLAIN` 验证过的大表索引字段、典型 SQL 模板，以及常见单号类型/编号规则。
- **业务手册不是实时证据**：系统提示词已明确要求模型“手册只是参考口径，实时数字必须查库验证”。
- 领域术语、问候与回答风格、时区约定可在 `src/main/resources/agent/system.md` 中调整。

### 其他工具接入（SLS 日志、代码检索、创建会议）

| 工具 | 配置项 | 使用说明 |
|---|---|---|
| 源码搜索 | `CODE_PROJECTS=项目别名=/绝对路径,另一个=/另一个路径` | 只配这一项就能用 `grep_code` 和 `read_code`（本地读文件，不走 MCP）。绝对路径必须是已存在的目录；自动跳过 `.git`、密钥/证书文件、符号链接与越界路径，单次最多读 400 行。 |
| CodeGraph 符号调用链 | `CODE_MCP_COMMAND`（并配置 `CODE_PROJECTS`） | 本地 CodeGraph MCP 启动命令（此项支持空格分隔参数），对外提供 `codegraph_explore` 工具即可启用 `explore_code`。 |
| 阿里云 SLS 日志 | `ALIYUN_CLI`、`ALIYUN_REGION`、`LOG_SOURCES=别名=slsProject/logstore` | 调用 `<ALIYUN_CLI> sls GetLogs`（需本机已用 `aliyun configure` 配好凭证）。支持 `关键词 \| SELECT ...` 统计语法；只返回压缩脱敏后的正文并附应用名。 |
| 创建会议工作流 | `WECOM_CLI`（另需机器人渠道 `WECOM_BOT_ID`/`WECOM_BOT_SECRET`） | 指向官方 `wecom-cli` 可执行文件路径。首次使用需在企业微信里给机器人重新授权“会议”权限（若提示 850003/851008 权限过期，机器人会把授权链接发给提问人，授权后回复“确认”即可继续）。 |

**会议工作流为什么不会误建、不会重复建：**
1. 模型只有 `plan_meeting` 工具：校验主题/时间/参会人 → 通讯录搜索消歧（重名返回“姓名/部门/职务”候选让你选，返回给模型的结果不含 userid 和邮箱）→ 查忙闲冲突 → 保存 `WAITING` 草稿并返回确认卡。
2. 确认卡由程序追加，模型不能创建会议。只有用户回复纯确认词（`确认`、`好的`、`可以`、`ok` 等），且满足“这张卡是该会话最后一条已发出的机器人消息、草稿未超过 2 小时、提问人仍在白名单、同一批消息全是确认”时，程序才直接调用 `meeting create`，不再调用模型也不扣模型额度。
3. 数据库状态机 `WAITING → RUNNING → DONE / FAILED / UNKNOWN` + `confirm_id` 幂等保证最多创建一次：网络超时或结果不明一律记为 `UNKNOWN` 并提示去日历核对，绝不盲目重试；进程崩溃后重启也不会重复执行同一条确认。
4. 仅支持智能机器人渠道（依赖回调 `req_id`）；暂不支持周期会议、改期、取消或预订会议室（会议室自动选择可作为二次开发扩展点）。

### 使用方式示例（在企业微信里怎么问）

配置好渠道、DeepSeek 和白名单后，直接在单聊或群里 `@` 机器人（或在机器人会话中发送）：

- **查数据**：“查一下订单 SO-10086 现在的状态和实付金额”“今天各渠道的退款金额汇总一下”（非名单成员会被礼貌拒绝查询并提示联系管理员开通）。
- **追问上下文**：“那它的上一笔退款单呢？”“把第二个查不到的原因展开说说”——机器人会结合多轮历史、引用消息和本地占位符还原继续查。
- **查日志/代码**：“DEMO-1001 刚才下单报错是什么原因，看下 app-server 的日志”“帮我看下 `OrderService` 里退款状态是在哪里更新的”（需配置对应工具和白名单）。
- **约会议**：“明天下午 3 点和张三、李四开需求评审，1 小时，在 3 楼会议室” → 收到确认卡（含时间冲突提示）→ 回复 `确认` → 收到会议号和入会链接。
- **纠正口径记忆**：“记住：以后统计有效订单不含已关闭和测试单” → 模型调用 `remember` 保存（每人最多 50 条，单条 300 字内），以后该用户的查询自动带上这条偏好说明。

### 后台管理页面与接口说明

启动后访问 `http://<主机>:<端口>/admin`（默认非 demo 端口 `18092`）：

- **认证**：HTTP Basic，用户名固定为 `admin`，密码为 `ADMIN_PASSWORD`。出于安全设计，**未配置 `ADMIN_PASSWORD` 时整个 `/admin` 返回 `403` 直接关闭**。
- **统计页**：近 7 天 / 近 30 天切换，展示服务客户数、客户消息、机器人回复、数据查询次数与失败数、发送失败明细（点击可直接跳到对应会话）和当日 token 预算进度条，以及每日消息与 token 图表。
- **会话页**：按完整的 `external_userid`（区分大小写；机器人渠道内部可能带 `s:` 前缀，搜索时两者都会匹配）检索会话，右侧查看完整对话气泡与发送状态。
- **知识库页**：新增或编辑 FAQ（问题最长 500 字、答案最长 5000 字），勾选是否启用；检索为内存二元组（bigram）打分，保存后下一轮问答即生效，无需重启。
- **写接口安全**：所有写操作只接受 `Content-Type: application/json`（跨站 HTML 表单无法构造），并返回 `Cache-Control: no-store`、CSP 和 `nosniff` 响应头。页面渲染全部使用 `textContent`，聊天内容不会被当作 HTML/脚本执行。

接口速查：

| 方法 | 路径 | 参数 / Body |
|---|---|---|
| GET | `/admin/api/stats` | `?days=7` 或 `30`（其余返回 400） |
| GET | `/admin/api/conversations` | `?user=`（空则返回最近 50 个活跃会话摘要） |
| GET | `/admin/api/conversations/{id}/messages` | 该会话最近 200 条消息（按时间正序） |
| GET | `/admin/api/faqs` | 全部 FAQ 列表 |
| POST | `/admin/api/faqs` | JSON `{"question":"...","answer":"...","enabled":true}`，成功返回 204 |
| PUT | `/admin/api/faqs/{id}` | 同上 JSON，修改对应 FAQ，不存在返回 404 |

### 环境变量与参数完整对照表

| 变量名 | 默认值 | 用途与说明 |
|---|---|---|
| `WECOM_MODE` | 空 | 设为 `demo` 强制离线演示模式（即使环境里有真实 `WECOM_BOT_ID` 也不连企微）；留空则按 `WECOM_BOT_ID` / `WECOM_CORP_ID` 选择渠道。 |
| `WECOM_BOT_ID` / `WECOM_BOT_SECRET` | 空 | 智能机器人长连接凭证。填了 `WECOM_BOT_ID` 即启用机器人渠道。 |
| `WECOM_CORP_ID` / `WECOM_SECRET` | 空 | 企业 ID 与微信客服 Secret（未启用机器人渠道时使用）。 |
| `WECOM_CALLBACK_TOKEN` / `WECOM_CALLBACK_AES_KEY` | 空 | 客服回调验签 Token 与 43 位 AES Key。 |
| `DEEPSEEK_API_KEY` | 空 | DeepSeek API Key。真实问答必填。 |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` | 模型接口地址（可填 base URL 或完整 `/chat/completions` 地址）。 |
| `DEEPSEEK_MODEL` | `deepseek-flash` | 模型名，需支持思考模式（`thinking`、`reasoning_effort`）与 `tool_calls`。 |
| `DEEPSEEK_EFFORT` | `high` | 思考强度（直接读取同名环境变量传给 `reasoning_effort`）。 |
| `WECOM_BOT_DB_URL` | 空 | 机器人自身存储库的 JDBC URL（库需提前建好，表用 `schema.sql` 导入；也可首次用 `--spring.sql.init.mode=always` 自动建表，MySQL 5.7/8.x 均可）。 |
| `WECOM_BOT_DB_USER` / `WECOM_BOT_DB_PASSWORD` | 空 | 机器人存储库账号密码。 |
| `ADMIN_PASSWORD` | 空（关闭后台） | `/admin` Basic 认证密码，用户名 `admin`。 |
| `BOT_ALLOWED_USERS` | 空 | 允许使用数据/代码/日志/会议工具的**纯 userid**（不要写 `s:` 前缀），逗号分隔。 |
| `ERP_MCP_COMMAND` / `FINANCE_MCP_COMMAND` | 空 | `erp` / `finance` 槽位对应的**单个可执行脚本路径**（不含参数）。脚本内容需用 `exec` 启动 MCP server。 |
| `CODE_PROJECTS` | 空 | `别名=绝对路径` 逗号分隔；相对路径会被忽略。 |
| `CODE_MCP_COMMAND` | 空 | CodeGraph MCP 启动命令（支持空格分隔参数）。 |
| `ALIYUN_CLI` / `ALIYUN_REGION` / `LOG_SOURCES` | 空 | 阿里云 CLI 可执行文件路径、地域（如 `cn-hangzhou`）、`别名=project/logstore` 列表。 |
| `WECOM_CLI` | 空 | 官方 `wecom-cli` 可执行文件路径；留空则不提供 `plan_meeting` 工具。 |
| `bot.max-calls-per-hour` / `bot.daily-token-budget` | `30` / `2000000` | 在 `application.yml` 中调整（或通过 Spring 环境变量 `BOT_MAXCALLSPERHOUR` 等标准 relaxed binding 覆盖），分别控制单人每小时提问数和全局每日 token 预算。 |
| `DEMO_PORT` / `DEMO_ADMIN_PASSWORD` | `18099` / `demo-admin` | 仅在 demo profile 生效的端口与后台密码。 |

### 运行维护与排错 FAQ

- **运行平台和时区**：依赖 `/usr/bin/perl`（`setpgid` 进程组监护）与 `/dev/null`，支持 macOS 和 Linux（Windows 请用 WSL 或 Docker）。MCP 返回的 UTC ISO 时间（带 `Z`）会自动转回 **JVM 默认时区**再交给模型，因此生产启动建议加 `-Duser.timezone=Asia/Shanghai`（Docker 镜像默认 `TZ=Asia/Shanghai`）。
- **为什么启动报错 `请配置 WECOM_BOT_ID、WECOM_CORP_ID，或设置 WECOM_MODE=demo`**：`local.env` 是通过相对路径 `./local.env` 从**当前工作目录**加载的。如果你换到了别的目录执行 `java -jar`，就找不到 `local.env`。请 `cd` 到配置文件所在目录启动，或改用环境变量/`--spring.config.additional-location` 传入配置。
- **后台打不开或报 403 / 401**：403 表示没设 `ADMIN_PASSWORD`（后台被主动关闭）或浏览器缓存了错误凭据；401 表示账号密码不对（用户名是 `admin`）。更改密码后需重启进程。
- **MCP 自检报 `code=TOOL_UNAVAILABLE`**：按顺序排查——① 脚本有没有 `chmod +x`；② `*_MCP_COMMAND` 里是不是误写了 `bash scripts/xxx.sh` 这种带空格命令（只能写脚本路径本身）；③ 脚本所在目录/解释器第一行 `#!/usr/bin/env bash` 是否正确；④ MySQL 地址和只读账号能否连通（该 MCP 启动即测连，连不上会退出）；⑤ 是否已运行过 npx 预热命令。机器人每次用库会维持一条常驻 MCP 连接，5 分钟空闲或断线后下次查询自动重建。
- **SQL 被拦下（“SQL 未执行：…”）**：提示模型改写是正常的安全机制。常见原因：用了 `UNION`/`WITH`/窗口函数/注释、子查询写了 `SELECT *`、查了 `password`/`card_no` 等敏感列、没走索引导致预计扫描超 20 万行。把查询条件收窄到索引字段即可。
- **MCP 报 `SQL 解析器不支持这种写法`**：公开 MCP 包内置了 `node-sql-parser`，某些 MySQL 5.7 特殊语法或带特殊注释的写法在 MCP 本地解析阶段过不了。让模型换更基础的 `SELECT ... WHERE ... GROUP BY` 写法。
- **机器人回“查询出了点问题”**：通常是触发了每小时配额、每日 token 预算、DeepSeek 接口报错或网络超时。看后台统计页的 token 用量，或在 `kf_model_call` 和日志中查 `ALERT` 记录。
- **线上机器人突然断线重连**：检查是否有第二台机器、第二个容器或本地 IDE 用同一个 `WECOM_BOT_ID` 启动了长连接。

### 测试

```bash
mvn -B test
bash scripts/scan-public.sh
```

全部测试使用 H2 内存库、本地假 HTTP 服务、模拟 WebSocket 帧和临时假脚本运行，**不需要任何真实密钥，也不会连接企业微信**。测试覆盖说明见 [`docs/testing.md`](docs/testing.md)。

## License & Contributing

- Released under the [MIT License](LICENSE).
- Contributions welcome — see [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`SECURITY.md`](SECURITY.md).
- Issues and feature ideas: [GitHub Issues](https://github.com/Jedi-ming/wecom-bot/issues).
