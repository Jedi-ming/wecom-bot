-- 企业微信的 userid、msgid 区分大小写，必须用 utf8mb4_bin，否则不同客户会被当成同一人
CREATE TABLE IF NOT EXISTS kf_cursor (
  open_kfid    VARCHAR(64)  NOT NULL PRIMARY KEY,
  cursor_value VARCHAR(128) NOT NULL,
  initial_cutoff BIGINT NOT NULL DEFAULT 0
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS kf_conversation (
  id              BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
  open_kfid       VARCHAR(64) NOT NULL,
  external_userid VARCHAR(512) NOT NULL,
  summary         TEXT,
  summary_upto_id BIGINT      NOT NULL DEFAULT 0,
  context_version BIGINT      NOT NULL DEFAULT 0,
  locked_until    BIGINT      NOT NULL DEFAULT 0,
  CONSTRAINT uk_conversation UNIQUE (open_kfid, external_userid)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- role: CUSTOMER/BOT/HUMAN；status: PENDING/DONE/SKIPPED/RECALLED（客户与人工），SENDING/SENT/FAILED/CANCELLED（BOT）
-- 时间均为 epoch 毫秒；send_time 为企业微信时间，created_at 为入库时间
CREATE TABLE IF NOT EXISTS kf_message (
  id              BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
  msgid           VARCHAR(64) NOT NULL,
  conversation_id BIGINT      NOT NULL,
  role            VARCHAR(16) NOT NULL,
  msgtype         VARCHAR(32) NOT NULL,
  content         MEDIUMTEXT,
  answer_text     TEXT,  -- 多问时只保留实际发送的答案部分供上下文使用，避免重新带入已撤回的引用
  status          VARCHAR(16) NOT NULL,
  reply_to_id     BIGINT,
  reply_id        BIGINT, -- 客户消息最近所属的 BOT 消息
  retry_count     INT         NOT NULL DEFAULT 0,
  handoff         TINYINT NOT NULL DEFAULT 0,
  req_id          VARCHAR(512),
  source_connection CHAR(36),
  attempt_connection CHAR(36), -- 首次写 WebSocket 前提交，NULL 表示尚未尝试
  event_code      VARCHAR(512),
  tokens          INT         NOT NULL DEFAULT 0,
  error           VARCHAR(500),
  send_time       BIGINT      NOT NULL,
  created_at      BIGINT      NOT NULL,
  CONSTRAINT uk_msgid UNIQUE (msgid),
  KEY idx_message_reply (reply_id),
  KEY idx_message_conversation (conversation_id, id),
  KEY idx_message_status (status, created_at)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 所有实例按同一行串行检查单客调用次数和全局日预算。
CREATE TABLE IF NOT EXISTS kf_quota_lock (
  id TINYINT NOT NULL PRIMARY KEY
);
INSERT INTO kf_quota_lock(id) VALUES(1) ON DUPLICATE KEY UPDATE id=id;

-- 模型调用按客户计数，失败和摘要调用也占用次数。
CREATE TABLE IF NOT EXISTS kf_model_call (
  id              BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  created_at      BIGINT NOT NULL,
  tokens          INT NOT NULL DEFAULT 0,
  KEY idx_model_call_time (created_at, conversation_id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS kb_faq (
  id       BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
  question VARCHAR(500) NOT NULL,
  answer   TEXT         NOT NULL,
  enabled  TINYINT      NOT NULL DEFAULT 1
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS kf_tool_call (
  id              BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  tool_name       VARCHAR(64) NOT NULL,
  masked_args     MEDIUMTEXT NOT NULL,
  duration_ms     BIGINT NOT NULL,
  success         TINYINT NOT NULL,
  created_at      BIGINT NOT NULL,
  KEY idx_tool_conversation (conversation_id, created_at)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS kf_memory (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  open_kfid VARCHAR(64) NOT NULL,
  userid VARCHAR(512) NOT NULL,
  note VARCHAR(300) NOT NULL,
  KEY idx_memory_user (open_kfid, userid, id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

-- 仅保留限流需要的进度发送时间，不进入发件箱和对话历史。
CREATE TABLE IF NOT EXISTS kf_bot_progress (
  conversation_id BIGINT NOT NULL,
  sent_at BIGINT NOT NULL,
  PRIMARY KEY (conversation_id, sent_at)
);

-- reply_id 只绑定确认卡或授权提示，confirm_id 用于崩溃后重放结果。
CREATE TABLE IF NOT EXISTS kf_workflow (
  id              BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  conversation_id BIGINT NOT NULL,
  type            VARCHAR(32) NOT NULL,
  payload         MEDIUMTEXT NOT NULL,
  card            TEXT NOT NULL,
  status          VARCHAR(16) NOT NULL,
  reply_id        BIGINT,
  confirm_id      BIGINT,
  result          TEXT,
  created_at      BIGINT NOT NULL,
  updated_at      BIGINT NOT NULL,
  KEY idx_workflow_conversation (conversation_id, id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
