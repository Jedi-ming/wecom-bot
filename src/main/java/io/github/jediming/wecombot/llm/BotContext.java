package io.github.jediming.wecombot.llm;

import com.fasterxml.jackson.databind.node.ArrayNode;
import io.github.jediming.wecombot.store.ChatStore.Conversation;

import java.util.LinkedHashMap;
import java.util.Map;

/** 只复用最后一条已发送消息与数据库一致的前缀。取走后由持租约的线程独占。 */
final class BotContext {
    private static final long TTL = 2 * 3600000L;
    private final Map<Long, Entry> sessions = new LinkedHashMap<>();

    static final class Entry {
        final Redactor.Session mask = new Redactor.Session();
        final long version;
        ArrayNode messages;
        long time, reply;

        Entry(long version) { this.version = version; }
    }

    synchronized Entry take(Conversation c, long lastSent, long now) {
        sessions.values().removeIf(e -> now - e.time >= TTL);
        Entry e = sessions.remove(c.id);
        return e != null && e.version == c.version && e.reply == lastSent ? e : new Entry(c.version);
    }

    synchronized void save(long id, Entry e, long reply, long now) {
        if (e.messages == null || e.messages.toString().length() > 600000) return;
        e.time = now;
        e.reply = reply;
        sessions.put(id, e);
        if (sessions.size() > 50) sessions.remove(sessions.keySet().iterator().next());
    }
}
