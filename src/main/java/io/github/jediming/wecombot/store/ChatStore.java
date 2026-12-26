package io.github.jediming.wecombot.store;

import io.github.jediming.wecombot.wecom.WecomGateway.Incoming;
import io.github.jediming.wecombot.wecom.WecomGateway.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;

@Repository
public class ChatStore {
    private static final Logger LOG = LoggerFactory.getLogger(ChatStore.class);
    // 输出上限 2048，加上提示词、历史、FAQ 和问题预计输入 4096。未知用量保留预占。
    private static final int RESERVED_TOKENS = 2048 + 4096;
    private final JdbcTemplate sql;
    private final TransactionTemplate tx;

    public ChatStore(JdbcTemplate sql, TransactionTemplate tx) {
        this.sql = sql;
        this.tx = tx;
    }

    public static final class Cursor {
        public final String value;
        public final long cutoff;

        Cursor(String value, long cutoff) {
            this.value = value;
            this.cutoff = cutoff;
        }
    }

    public List<String> accounts() {
        return sql.queryForList("select open_kfid from kf_cursor", String.class);
    }

    public Cursor cursor(String account) {
        List<Cursor> rows = sql.query("select cursor_value,initial_cutoff from kf_cursor where open_kfid=?",
                (rs, i) -> new Cursor(rs.getString(1), rs.getLong(2)), account);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void register(String account, long cutoff) {
        sql.update("insert into kf_cursor(open_kfid,cursor_value,initial_cutoff) values(?,'',?) " +
                "on duplicate key update open_kfid=open_kfid", account, cutoff);
    }

    public boolean savePage(String account, Cursor expected, Page page, long now) {
        return tx.execute(txStatus -> {
            long cutoff = expected.cutoff;
            // 先锁游标，再按会话、消息的顺序写入。末页游标可能不变，不能依赖无变化更新的行数。
            if (page.cursor.equals(expected.value) && cutoff == 0) {
                if (sql.queryForList("select open_kfid from kf_cursor where open_kfid=? and cursor_value=? " +
                        "for update", String.class, account, expected.value).isEmpty()) return false;
            } else if (sql.update("update kf_cursor set cursor_value=?,initial_cutoff=? " +
                    "where open_kfid=? and cursor_value=?", page.cursor, page.more ? cutoff : 0,
                    account, expected.value) == 0) {
                txStatus.setRollbackOnly();
                return false;
            }
            for (Incoming m : page.messages) {
                saveIncoming(account, m, cutoff, now, null, null);
            }
            return true;
        });
    }

    public void saveCallback(String account, Incoming message, String reqId, String connection, long now) {
        tx.executeWithoutResult(status -> saveIncoming(account, message, 0, now, reqId, connection));
    }

    private void saveIncoming(String account, Incoming m, long cutoff, long now, String reqId, String connection) {
        if (!StringUtils.hasText(m.id) || !StringUtils.hasText(m.user)) throw new IllegalArgumentException();
        sql.update("insert into kf_conversation(open_kfid,external_userid) values(?,?) " +
                "on duplicate key update id=id", account, m.user);
        long cid = sql.queryForObject("select id from kf_conversation where open_kfid=? and external_userid=?",
                Long.class, account, m.user);
        if ("msg_send_fail".equals(m.type)) {
            String error = "msg_send_fail_" + m.failType;
            if (sql.update("update kf_message set status='FAILED',error=? where conversation_id=? " +
                    "and msgid=? and role='BOT' and status in ('SENDING','SENT')", error, cid, m.id) > 0) {
                invalidateSummary(cid, m.id);
                LOG.error("[ALERT] conversation={} code={}", cid, error);
            }
            return;
        }
        boolean recall = "recall".equals(m.type);
        String status = recall ? "RECALLED" : m.time < cutoff ? "SKIPPED"
                : "HUMAN".equals(m.role) ? "DONE" : "PENDING";
        // 先到的撤回占住 msgid，后到的原文无法覆盖它。
        sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,content,status,send_time,created_at,req_id,source_connection) " +
                "values(?,?,?,?,?,?,?,?,?,?) on duplicate key update id=id",
                m.id, cid, m.role, m.type, recall ? null : m.text, status, m.time, now, reqId, connection);
        if (recall) {
            sql.update("update kf_message set status='RECALLED',content=null where conversation_id=? " +
                    "and msgid=? and role in ('CUSTOMER','HUMAN')", cid, m.id);
            invalidateSummary(cid, m.id);
        }
    }

    private void invalidateSummary(long cid, String msgid) {
        // 撤回或发送失败后，正在生成的旧摘要也必须失效。
        sql.update("update kf_conversation set context_version=context_version+1 where id=?", cid);
        sql.update("update kf_conversation set summary=null,summary_upto_id=0 where id=? and summary_upto_id >= " +
                "(select id from kf_message where conversation_id=? and msgid=?)", cid, cid, msgid);
    }

    public static final class Conversation {
        public final long id, upto, lease, version;
        public final String account, user, summary;

        Conversation(ResultSet rs) throws SQLException {
            id = rs.getLong("id");
            account = rs.getString("open_kfid");
            user = rs.getString("external_userid");
            summary = rs.getString("summary");
            upto = rs.getLong("summary_upto_id");
            lease = rs.getLong("locked_until");
            version = rs.getLong("context_version");
        }
    }

    public static final class Message {
        public final long id, created, replyId;
        public final String msgid, role, type, text, code, answerText;
        public final String reqId, sourceConnection, attemptConnection;
        public final int retries;

        Message(ResultSet rs) throws SQLException {
            id = rs.getLong("id");
            created = rs.getLong("created_at");
            replyId = rs.getLong("reply_id");
            msgid = rs.getString("msgid");
            role = rs.getString("role");
            type = rs.getString("msgtype");
            text = rs.getString("content");
            answerText = rs.getString("answer_text");
            code = rs.getString("event_code");
            retries = rs.getInt("retry_count");
            reqId = rs.getString("req_id");
            sourceConnection = rs.getString("source_connection");
            attemptConnection = rs.getString("attempt_connection");
        }
    }

    private static final RowMapper<Message> MESSAGE = (rs, i) -> new Message(rs);

    public List<Long> ready(long cutoff) {
        return ready(cutoff, null);
    }

    public List<Long> ready(long cutoff, String botId) {
        // 切换配置后不能用另一个渠道或机器人的凭据消费旧发件箱。
        String channel = botId == null ? "req_id is null" :
                "req_id is not null and conversation_id in (select id from kf_conversation where open_kfid=?)";
        return sql.queryForList("select conversation_id from kf_message where " + channel +
                " and role='CUSTOMER' and status='PENDING' group by conversation_id having max(created_at)<=? union " +
                "select conversation_id from kf_message where " + channel + " and role='BOT' and status='SENDING'",
                Long.class, botId == null ? new Object[]{cutoff} : new Object[]{botId, cutoff, botId});
    }

    public Conversation claim(long cid, long now, long until) {
        if (sql.update("update kf_conversation set locked_until=? where id=? and locked_until<=?", until, cid, now) == 0) {
            return null;
        }
        return sql.queryForObject("select * from kf_conversation where id=? and locked_until=?",
                (rs, i) -> new Conversation(rs), cid, until);
    }

    public void release(Conversation c, long until) {
        sql.update("update kf_conversation set locked_until=? where id=? and locked_until=?", until, c.id, c.lease);
    }

    public List<Message> pending(long cid) {
        return sql.query("select * from kf_message where conversation_id=? and role='CUSTOMER' " +
                "and status='PENDING' order by id", MESSAGE, cid);
    }

    public Message sending(long cid) {
        List<Message> rows = sql.query("select * from kf_message where conversation_id=? and role='BOT' " +
                "and status='SENDING' order by id limit 1", MESSAGE, cid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Message> history(Conversation c) {
        return sql.query("select * from kf_message where conversation_id=? and id>? and content is not null " +
                "and ((role in ('CUSTOMER','HUMAN') and status in ('DONE','SKIPPED')) " +
                "or (role='BOT' and status='SENT')) order by id", MESSAGE, c.id, c.upto);
    }

    public boolean summarize(Conversation c, long upto, String text) {
        return sql.update("update kf_conversation set summary=?,summary_upto_id=? " +
                "where id=? and locked_until=? and context_version=?", text, upto, c.id, c.lease, c.version) == 1;
    }

    public boolean current(Conversation c) {
        return sql.queryForObject("select count(*) from kf_conversation where id=? and locked_until=? " +
                "and context_version=?", Integer.class, c.id, c.lease, c.version) == 1;
    }

    public Long reserveCall(Conversation c, long now, long dayStart, int maximum, long budget) {
        return tx.execute(ignored -> {
            sql.queryForObject("select id from kf_quota_lock where id=1 for update", Integer.class);
            int calls = sql.queryForObject("select count(*) from kf_model_call m join kf_conversation c " +
                    "on c.id=m.conversation_id where c.external_userid=? and m.created_at>?",
                    Integer.class, c.user, now - 3600000);
            long tokens = sql.queryForObject("select coalesce(sum(tokens),0) from kf_model_call where created_at>=?",
                    Long.class, dayStart);
            if (calls >= maximum || tokens >= budget) return null;
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            sql.update(conn -> {
                PreparedStatement stmt = conn.prepareStatement(
                        "insert into kf_model_call(conversation_id,created_at,tokens) values(?,?,?)", Statement.RETURN_GENERATED_KEYS);
                stmt.setLong(1, c.id);
                stmt.setLong(2, now);
                stmt.setInt(3, RESERVED_TOKENS);
                return stmt;
            }, keys);
            return keys.getKey().longValue();
        });
    }

    public void recordTokens(long cid, long call, int tokens) {
        if (tokens < 0) return;
        sql.update("update kf_model_call set tokens=? where conversation_id=? and id=?", tokens, cid, call);
    }

    public void recordTool(long cid, String tool, String maskedArgs, long durationMs, boolean success, long started) {
        sql.update("insert into kf_tool_call(conversation_id,tool_name,masked_args,duration_ms,success,created_at) " +
                "values(?,?,?,?,?,?)", cid, tool, maskedArgs, durationMs, success ? 1 : 0, started);
    }

    public void skip(Conversation c, List<Message> batch) {
        tx.executeWithoutResult(status -> {
            if (!lockSnapshot(c) || !finish(c, batch, "SKIPPED", null)) status.setRollbackOnly();
        });
    }

    private boolean lockSnapshot(Conversation c) {
        return !sql.queryForList("select id from kf_conversation where id=? and locked_until=? " +
                "and context_version=? for update", Long.class, c.id, c.lease, c.version).isEmpty();
    }

    private boolean finish(Conversation c, List<Message> batch, String status, Long replyId) {
        for (Message m : batch) {
            if (sql.update("update kf_message set status=?,reply_id=? where conversation_id=? and id=? " +
                    "and status='PENDING'", status, replyId, c.id, m.id) != 1) return false;
        }
        return true;
    }

    public Message enqueue(Conversation c, List<Message> batch, String msgid, String text, String answerText,
                           String code, int tokens, long now) {
        return enqueue(c, batch, msgid, text, answerText, code, tokens, now, false);
    }

    public Message enqueue(Conversation c, List<Message> batch, String msgid, String text, String answerText,
                           String code, int tokens, long now, boolean handoff) {
        return enqueue(c, batch, msgid, text, answerText, code, tokens, now, handoff, null);
    }

    public Message enqueue(Conversation c, List<Message> batch, String msgid, String text, String answerText,
                           String code, int tokens, long now, boolean handoff, Long meetingId) {
        return tx.execute(txStatus -> {
            if (now >= c.lease || !lockSnapshot(c)) return null;
            Message last = batch.get(batch.size() - 1);
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,content,status,reply_to_id," +
                    "tokens,event_code,answer_text,send_time,created_at,handoff,req_id,source_connection) " +
                    "values(?,?,'BOT','text',?,'SENDING',?,?,?,?,?,?,?,?,?)",
                    msgid, c.id, text, last.id, tokens, code, answerText, now, now, handoff ? 1 : 0,
                    last.reqId, last.sourceConnection);
            Message reply = sql.queryForObject("select * from kf_message where conversation_id=? and msgid=?",
                    MESSAGE, c.id, msgid);
            if (meetingId != null && sql.update("update kf_workflow set reply_id=?,updated_at=? where id=? " +
                    "and conversation_id=? and status='WAITING' and reply_id is null",
                    reply.id, now, meetingId, c.id) != 1) throw new IllegalStateException();
            if (!finish(c, batch, "DONE", reply.id)) {
                txStatus.setRollbackOnly();
                return null;
            }
            return reply;
        });
    }

    public static final class Meeting {
        public final long id, confirmId, replyId, created;
        public final String payload, card, status, result;

        Meeting(ResultSet rs) throws SQLException {
            id = rs.getLong("id");
            confirmId = rs.getLong("confirm_id");
            replyId = rs.getLong("reply_id");
            created = rs.getLong("created_at");
            payload = rs.getString("payload");
            card = rs.getString("card");
            status = rs.getString("status");
            result = rs.getString("result");
        }
    }

    public long draftMeeting(Conversation c, Long previous, String payload, String card, Clock clock) {
        return tx.execute(ignored -> {
            if (!lockSnapshot(c) || clock.millis() >= c.lease) throw new IllegalStateException();
            long now = clock.millis();
            if (previous != null) {
                if (sql.update("update kf_workflow set payload=?,card=?,created_at=?,updated_at=? where id=? " +
                        "and conversation_id=? and type='MEETING' and status='WAITING' and reply_id is null",
                        payload, card, now, now, previous, c.id) != 1) throw new IllegalStateException();
                return previous;
            }
            GeneratedKeyHolder keys = new GeneratedKeyHolder();
            sql.update(conn -> {
                PreparedStatement stmt = conn.prepareStatement("insert into kf_workflow(conversation_id,type," +
                        "payload,card,status,created_at,updated_at) values(?,'MEETING',?,?,'WAITING',?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                stmt.setLong(1, c.id);
                stmt.setString(2, payload);
                stmt.setString(3, card);
                stmt.setLong(4, now);
                stmt.setLong(5, now);
                return stmt;
            }, keys);
            return keys.getKey().longValue();
        });
    }

    public Meeting meeting(long cid, Long confirmId) {
        List<Meeting> rows = sql.query("select * from kf_workflow where conversation_id=? and type='MEETING' " +
                (confirmId == null ? "" : "and confirm_id=? ") + "order by id desc limit 1",
                (rs, i) -> new Meeting(rs), confirmId == null ? new Object[]{cid} : new Object[]{cid, confirmId});
        return rows.isEmpty() ? null : rows.get(0);
    }

    public String lastCreatedMeetingPayload(long cid) {
        List<String> rows = sql.queryForList("select payload from kf_workflow where conversation_id=? " +
                "and type='MEETING' and status='DONE' order by id desc limit 1", String.class, cid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean startMeeting(Conversation c, Meeting draft, long confirmId, Clock clock) {
        return tx.execute(ignored -> {
            if (!lockSnapshot(c) || clock.millis() >= c.lease) return false;
            Meeting latest = meeting(c.id, null);
            if (latest == null || latest.id != draft.id || draft.replyId == 0 || confirmId <= draft.replyId) return false;
            long now = clock.millis();
            return now < c.lease && now - draft.created <= 7200000 &&
                    sql.update("update kf_workflow set status='RUNNING',confirm_id=?,result=null,updated_at=? " +
                            "where conversation_id=? and id=? and status='WAITING' and reply_id=? and reply_id=" +
                            "(select max(id) from kf_message where conversation_id=? and role='BOT' and status='SENT')",
                            confirmId, now, c.id, draft.id, draft.replyId, c.id) == 1;
        });
    }

    // 外部请求已发出，即使租约到期也要留下结果。不能覆盖接管者已经判定的 UNKNOWN。
    public void finishMeeting(long id, long confirmId, String status, String result, long now) {
        if (sql.update("update kf_workflow set status=?,result=?,updated_at=?," +
                "reply_id=case when ?='WAITING' then null else reply_id end " +
                "where id=? and confirm_id=? and status='RUNNING'", status, result, now, status, id, confirmId) != 1)
            throw new IllegalStateException();
    }

    public List<String> memories(String account, String user) {
        return sql.queryForList("select note from kf_memory where open_kfid=? and userid=? order by id",
                String.class, account, user);
    }

    public boolean remember(Conversation c, String user, String note, Clock clock) {
        return tx.execute(ignored -> {
            // 单聊、群聊可同时更新同一用户，沿用现有的跨实例互斥行。
            sql.queryForObject("select id from kf_quota_lock where id=1 for update", Integer.class);
            if (!lockSnapshot(c) || clock.millis() >= c.lease) return false;
            sql.update("insert into kf_memory(open_kfid,userid,note) values(?,?,?)", c.account, user, note);
            List<Long> oldest = sql.queryForList("select id from kf_memory where open_kfid=? and userid=? " +
                    "order by id desc limit 1 offset 50", Long.class, c.account, user);
            if (!oldest.isEmpty()) sql.update("delete from kf_memory where open_kfid=? and userid=? and id<=?",
                    c.account, user, oldest.get(0));
            return true;
        });
    }

    public boolean reserveProgress(Conversation c, long now) {
        return tx.execute(ignored -> {
            if (now >= c.lease || !lockSnapshot(c)) return false;
            sql.update("delete from kf_bot_progress where conversation_id=? and sent_at<=?", c.id, now - 3600000);
            if (sql.queryForObject("select count(*) from kf_bot_progress where conversation_id=? and sent_at>?",
                    Integer.class, c.id, now - 4000) > 0 || botLimit(c.id, now, 1) != null) return false;
            sql.update("insert into kf_bot_progress(conversation_id,sent_at) values(?,?)", c.id, now);
            return true;
        });
    }

    public String botLimit(long cid, long now) {
        return botLimit(cid, now, 0);
    }

    private String botLimit(long cid, long now, int reserve) {
        Long last = sql.queryForObject("select max(send_time) from kf_message where conversation_id=? " +
                "and role='CUSTOMER' and status<>'RECALLED'", Long.class, cid);
        if (last == null || now - last >= 24L * 3600000) return "EXPIRED";
        return sql.queryForObject("select count(*),count(case when send_time>? then 1 end) from (" +
                "select send_time from kf_message where conversation_id=? and role='BOT' and status='SENT' and send_time>? " +
                "union all select sent_at from kf_bot_progress where conversation_id=? and sent_at>?) frames",
                (rs, i) -> rs.getInt(1) >= 1000 - reserve || rs.getInt(2) >= 30 - reserve ? "SEND_LIMIT" : null,
                now - 60000, cid, now - 3600000, cid, now - 3600000);
    }

    // 必须在网络写之前提交。此后即使进程在写入前崩溃，也只能按结果未知处理。
    public boolean markAttempt(Conversation c, Message m, String connection, Clock clock) {
        return tx.execute(ignored -> lockLease(c, clock) && current(c) &&
                sql.update("update kf_message set attempt_connection=? where conversation_id=? and id=? " +
                        "and status='SENDING' and attempt_connection is null", connection, c.id, m.id) == 1);
    }

    /** 确定没有写到网络时撤销标记，下次可以换连接发送。 */
    public void clearAttempt(Conversation c, Message m, Clock clock) {
        tx.execute(ignored -> lockLease(c, clock) && sql.update("update kf_message set attempt_connection=null " +
                "where conversation_id=? and id=? and status='SENDING'", c.id, m.id) == 1);
    }

    /** 这条回复生成前十分钟内是否查过数据。 */
    public boolean usedTools(long cid, Message m) {
        return sql.queryForObject("select count(*) from kf_tool_call where conversation_id=? and success=1 and created_at between ? and ?",
                Integer.class, cid, m.created - 600000, m.created) > 0 ||
                sql.queryForObject("select count(*) from kf_workflow where conversation_id=? and " +
                        "(reply_id=? or confirm_id in (select id from kf_message where reply_id=?))",
                        Integer.class, cid, m.id, m.id) > 0;
    }

    public String limit(long cid, long now) {
        List<long[]> rows = sql.query("select id,send_time from kf_message where conversation_id=? and role='CUSTOMER' " +
                "and status<>'RECALLED' order by send_time desc,id desc limit 1",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, cid);
        if (rows.isEmpty() || now - rows.get(0)[1] >= 48L * 3600000) return "EXPIRED";
        int sent = sql.queryForObject("select count(*) from kf_message where conversation_id=? and role='BOT' " +
                "and status='SENT' and (send_time>? or (send_time=? and id>?))", Integer.class, cid,
                rows.get(0)[1], rows.get(0)[1], rows.get(0)[0]);
        return sent >= 5 ? "SEND_LIMIT" : null;
    }

    // 同步也先锁会话。等锁后再读时钟，避免把等待期间已过期的任务当作持有者。
    private boolean lockLease(Conversation c, Clock clock) {
        return !sql.queryForList("select id from kf_conversation where id=? and locked_until=? for update",
                Long.class, c.id, c.lease).isEmpty() && clock.millis() < c.lease;
    }

    public boolean prepareSend(Conversation c, Message m, boolean human, boolean retry, Clock clock) {
        return tx.execute(ignored -> {
            if (!lockLease(c, clock)) return false;
            if (sql.queryForList("select id from kf_message where conversation_id=? and id=? " +
                    "and status='SENDING' and retry_count=? for update", Long.class, c.id, m.id, m.retries).isEmpty()) {
                return false;
            }
            boolean recalled = sql.queryForObject("select count(*) from kf_message where conversation_id=? " +
                    "and reply_id=? and status='RECALLED'", Integer.class, c.id, m.id) > 0;
            if (clock.millis() >= c.lease) return false;
            if (human || recalled) {
                sql.update("update kf_message set status='CANCELLED' where conversation_id=? and id=?", c.id, m.id);
                if (recalled && !human) {
                    sql.update("update kf_message set status='PENDING' where conversation_id=? " +
                            "and reply_id=? and role='CUSTOMER' and status='DONE'", c.id, m.id);
                }
                return false;
            }
            if (retry) {
                sql.update("update kf_message set retry_count=retry_count+1 where conversation_id=? and id=?", c.id, m.id);
            }
            return true;
        });
    }

    public boolean complete(Conversation c, Message m, int attempt, String error, Clock clock) {
        return tx.execute(ignored -> lockLease(c, clock) &&
                sql.update("update kf_message set status=?,error=?,send_time=? where conversation_id=? and id=? " +
                        "and status='SENDING' and retry_count=?", error == null ? "SENT" : "FAILED", error,
                        clock.millis(), c.id, m.id, attempt) == 1);
    }
}
