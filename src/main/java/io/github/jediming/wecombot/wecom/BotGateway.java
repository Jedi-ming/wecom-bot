package io.github.jediming.wecombot.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.store.ChatStore.Conversation;
import io.github.jediming.wecombot.store.ChatStore.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.util.StringUtils;

import javax.websocket.WebSocketContainer;
import java.time.Clock;
import java.util.Collections;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

public final class BotGateway implements WecomGateway {
    private static final Logger LOG = LoggerFactory.getLogger(BotGateway.class);
    private final String botId;
    private final BotConnection connection;
    private final ChatStore store;
    private final Clock clock;
    private final Executor receiver;

    BotGateway(String botId, String secret, WebSocketContainer client, ScheduledExecutorService timer,
               Executor receiver, ChatStore store, Clock clock) {
        this.botId = botId;
        this.store = store;
        this.clock = clock;
        this.receiver = receiver;
        connection = new BotConnection(client, timer, botId, secret, this::receive);
    }

    public void start() { connection.start(); }
    @EventListener(ContextClosedEvent.class)
    public void close() { connection.close(); }

    private void receive(String source, JsonNode frame) {
        long now = clock.millis();
        try {
            receiver.execute(() -> {
                try {
                    String req = required(frame.path("headers"), "req_id");
                    Incoming message = parse(frame.path("body"), now);
                    store.saveCallback(botId, message, req, source, clock.millis());
                } catch (RuntimeException failure) {
                    // 平台不会重推。异常可能包含聊天内容或 SQL 参数，只记录固定错误码。
                    LOG.error("[ALERT] conversation=0 code=CALLBACK_SAVE_FAILED");
                }
            });
        } catch (RuntimeException rejected) {
            LOG.error("[ALERT] conversation=0 code=CALLBACK_QUEUE_FAILED");
        }
    }

    private static String required(JsonNode node, String key) {
        String value = node.path(key).textValue();
        if (!StringUtils.hasText(value)) throw new IllegalArgumentException();
        return value;
    }

    private Incoming parse(JsonNode body, long now) {
        if (!botId.equals(required(body, "aibotid"))) throw new IllegalArgumentException();
        String user = required(body.path("from"), "userid");
        String type = required(body, "msgtype");
        // 客服渠道的内部事件类型不能来自机器人普通消息。
        if ("recall".equals(type) || "msg_send_fail".equals(type)) throw new IllegalArgumentException();
        String text = content(body);
        String key;
        switch (required(body, "chattype")) {
            case "single":
                key = "s:" + user;
                break;
            case "group":
                String chat = required(body, "chatid");
                // 长度前缀保证 chatid 和 userid 即使含分隔符也不会串会话。
                key = "g:" + chat.length() + ":" + chat + user;
                text = text.replaceFirst("(?U)^\\s*@\\S+\\s*", "");
                break;
            default:
                throw new IllegalArgumentException();
        }
        if (StringUtils.hasText(text)) {
            type = "text";
            JsonNode quote = body.path("quote");
            if (quote.has("msgtype")) {
                String quoted = content(quote);
                text += "\n[引用] " + (StringUtils.hasText(quoted) ? quoted : quote.get("msgtype").asText());
            }
        } else {
            text = null;
        }
        return new Incoming(required(body, "msgid"), key, "CUSTOMER", type, text, now, null);
    }

    private static String content(JsonNode body) {
        String type = body.path("msgtype").asText();
        if ("text".equals(type) || "voice".equals(type)) return body.path(type).path("content").asText("");
        StringJoiner texts = new StringJoiner("\n");
        if ("mixed".equals(type)) {
            for (JsonNode item : body.at("/mixed/msg_item")) {
                if ("text".equals(item.path("msgtype").asText())) {
                    String value = item.at("/text/content").asText("");
                    if (StringUtils.hasText(value)) texts.add(value);
                }
            }
        }
        return texts.toString();
    }

    @Override public List<Long> ready(ChatStore store, long cutoff) {
        // 尚未订阅、已掉线或被顶替的进程不能抢走新实例的回复任务。
        return connection.current() == null ? Collections.emptyList() : store.ready(cutoff, botId);
    }

    @Override public int state(String account, String user) { return 1; }

    @Override public String limit(ChatStore store, long conversation, long now) {
        return store.botLimit(conversation, now);
    }

    public Consumer<String> progress(Conversation c, Message last, String streamId) {
        return new Consumer<String>() {
            private final StringJoiner steps = new StringJoiner("\n", "<think>", "</think>");
            private int count;
            private long next;

            @Override public void accept(String step) {
                try {
                    BotConnection.Link link = connection.current();
                    long now = clock.millis();
                    if (count >= 20 || now < next || link == null || !link.id.equals(last.sourceConnection)
                            || link.pending(last.reqId) || !store.reserveProgress(c, now)) return;
                    next = now + 4000;
                    steps.add(++count + ". " + step);
                    ObjectNode frame = BotConnection.frame("aibot_respond_msg", last.reqId);
                    frame.putObject("body").put("msgtype", "stream").putObject("stream").put("id", streamId)
                            .put("finish", false).put("content", steps.toString());
                    link.progress(last.reqId, frame);
                } catch (RuntimeException ignored) {
                    LOG.warn("conversation={} code=PROGRESS_FAILED", c.id);
                }
            }
        };
    }

    @Override public String sendReply(Conversation c, Message m) {
        BotConnection.Link link = connection.current();
        if (link != null && link.id.equals(m.sourceConnection) && m.attemptConnection == null) {
            link.awaitProgress(m.reqId);
            link = connection.current();
        }
        if (m.attemptConnection != null) {
            if (link == null || !link.id.equals(m.attemptConnection)) return "CONNECTION_CHANGED";
            // 主动推送没有 stream.id，结果未知时不能重发。
            if (!link.id.equals(m.sourceConnection)) return "PUSH_UNKNOWN";
        }
        if (link == null) throw new IllegalStateException();
        boolean stream = link.id.equals(m.sourceConnection);
        String req = stream ? m.reqId : UUID.randomUUID().toString();
        ObjectNode frame = BotConnection.frame(stream ? "aibot_respond_msg" : "aibot_send_msg", req);
        ObjectNode body = frame.putObject("body");
        if (stream) {
            body.put("msgtype", "stream").putObject("stream").put("id", m.msgid)
                    .put("finish", true).put("content", m.text);
        } else {
            boolean group = c.user.startsWith("g:");
            String chat = c.user.substring(2);
            if (group) {
                int split = chat.indexOf(':');
                int length = Integer.parseInt(chat.substring(0, split));
                chat = chat.substring(split + 1, split + 1 + length);
            }
            body.put("chatid", chat).put("chat_type", group ? 2 : 1)
                    .put("msgtype", "markdown").putObject("markdown").put("content", m.text);
        }
        if (m.attemptConnection == null && !store.markAttempt(c, m, link.id, clock)) {
            throw new IllegalStateException();
        }
        try {
            link.send(req, frame);
        } catch (BotConnection.NotWritten notWritten) {
            if (m.attemptConnection == null) store.clearAttempt(c, m, clock);
            throw notWritten;
        }
        return null;
    }

    @Override public Page sync(String account, String cursor, String token) { throw new UnsupportedOperationException(); }
    @Override public String transfer(String account, String user, int target) { throw new UnsupportedOperationException(); }
    @Override public void send(String account, String user, String id, String text) { throw new UnsupportedOperationException(); }
    @Override public void sendOnEvent(String code, String id, String text) { throw new UnsupportedOperationException(); }
}
