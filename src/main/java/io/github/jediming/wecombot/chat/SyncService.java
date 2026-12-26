package io.github.jediming.wecombot.chat;

import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.wecom.WecomConfiguration;
import io.github.jediming.wecombot.wecom.WecomGateway;
import io.github.jediming.wecombot.wecom.WecomGateway.Page;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Conditional;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

@Service
@Conditional(WecomConfiguration.Kf.class)
public class SyncService {
    private static final Logger LOG = LoggerFactory.getLogger(SyncService.class);
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ChatStore store;
    private final WecomGateway wx;
    private final Clock clock;
    private final Executor executor;

    public SyncService(ChatStore store, WecomGateway wx, Clock clock,
                       @Qualifier("receiveExecutor") Executor executor) {
        this.store = store;
        this.wx = wx;
        this.clock = clock;
        this.executor = executor;
    }

    public void trigger(String account, String token) {
        if (token != null) register(account);
        executor.execute(() -> sync(account, token));
    }

    private void register(String account) {
        store.register(account, clock.millis() - Duration.ofMinutes(10).toMillis());
    }

    @Scheduled(fixedDelay = 300000)
    public void compensate() {
        for (String account : store.accounts()) trigger(account, null);
    }

    void sync(String account, String token) {
        synchronized (locks.computeIfAbsent(account, key -> new Object())) {
            try {
                while (true) {
                    ChatStore.Cursor saved = store.cursor(account);
                    if (saved == null) {
                        register(account);
                        saved = store.cursor(account);
                    }
                    String cursor = saved.value.isEmpty() ? null : saved.value;
                    Page page = wx.sync(account, cursor, token);
                    if (!StringUtils.hasText(page.cursor) || (page.more && page.cursor.equals(cursor))) {
                        throw new IllegalStateException();
                    }
                    if (store.savePage(account, saved, page, clock.millis()) && !page.more) return;
                }
            } catch (RuntimeException failure) {
                LOG.error("[ALERT] sync_msg failed code={}", failure instanceof WecomGateway.Rejected
                        ? ((WecomGateway.Rejected) failure).code : failure.getClass().getSimpleName());
            }
        }
    }
}
