package io.github.jediming.wecombot.wecom;

import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.store.ChatStore.Conversation;
import io.github.jediming.wecombot.store.ChatStore.Message;

import java.util.List;

public interface WecomGateway {
    Page sync(String account, String cursor, String token);
    int state(String account, String user);
    String transfer(String account, String user, int target);
    void send(String account, String user, String id, String text);
    void sendOnEvent(String code, String id, String text);

    default List<Long> ready(ChatStore store, long cutoff) {
        return store.ready(cutoff);
    }


    default String limit(ChatStore store, long conversation, long now) {
        return store.limit(conversation, now);
    }

    // 返回明确的本地失败原因。平台错误仍抛 Rejected，传输异常保留发件箱。
    default String sendReply(Conversation c, Message m) {
        if (m.code == null) send(c.account, c.user, m.msgid, m.text);
        else sendOnEvent(m.code, m.msgid, m.text);
        return null;
    }

    final class Page {
        public final String cursor;
        public final boolean more;
        public final List<Incoming> messages;

        public Page(String cursor, boolean more, List<Incoming> messages) {
            this.cursor = cursor;
            this.more = more;
            this.messages = messages;
        }
    }

    // 事件的 id 取被撤回或发送失败的原消息 id。时间统一为毫秒。
    final class Incoming {
        public final String id, user, role, type, text;
        public final long time;
        public final Integer failType;

        public Incoming(String id, String user, String role, String type, String text, long time, Integer failType) {
            this.id = id;
            this.user = user;
            this.role = role;
            this.type = type;
            this.text = text;
            this.time = time;
            this.failType = failType;
        }
    }

    // 仅表示平台明确返回错误码，不携带原始响应或请求参数。
    final class Rejected extends RuntimeException {
        public final long code;
        public final boolean duplicate;

        public Rejected(long code, boolean duplicate) {
            this.code = code;
            this.duplicate = duplicate;
        }
    }
}
