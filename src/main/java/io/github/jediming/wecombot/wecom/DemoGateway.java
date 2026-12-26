package io.github.jediming.wecombot.wecom;

import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.store.ChatStore.Conversation;
import io.github.jediming.wecombot.store.ChatStore.Message;

import java.util.Collections;
import java.util.List;

/** 离线演示网关：不同步、不发送、不返回待处理队列，保证演示模式不会连接企业微信。 */
public final class DemoGateway implements WecomGateway {
    @Override public Page sync(String account, String cursor, String token) {
        return new Page(cursor == null ? "" : cursor, false, Collections.emptyList());
    }

    @Override public int state(String account, String user) { return 0; }
    @Override public String transfer(String account, String user, int target) { return null; }
    @Override public void send(String account, String user, String id, String text) { }
    @Override public void sendOnEvent(String code, String id, String text) { }

    @Override public List<Long> ready(ChatStore store, long cutoff) { return Collections.emptyList(); }

    @Override public String sendReply(Conversation c, Message m) { return "DEMO_MODE"; }
}
