package io.github.jediming.wecombot.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.WecomBotApplication;
import io.github.jediming.wecombot.chat.ReplyPoller;
import io.github.jediming.wecombot.chat.SyncService;
import io.github.jediming.wecombot.kb.KnowledgeBase;
import io.github.jediming.wecombot.llm.*;
import io.github.jediming.wecombot.store.ChatStore;
import me.chanjar.weixin.cp.api.WxCpKfService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import javax.websocket.*;
import java.net.URI;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class BotGatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "synthetic-secret-for-log-check";
    private static final String BODY = "private-body-for-log-check";
    private final WebSocketContainer client = mock(WebSocketContainer.class);
    private final ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
    private final Map<Long, Queue<Runnable>> tasks = new ConcurrentHashMap<>();
    private final List<JsonNode> frames = new ArrayList<>();
    private final BlockingQueue<String> waiting = new LinkedBlockingQueue<>();
    private final Clock clock = mock(Clock.class);
    private final LlmClient ai = mock(LlmClient.class);
    private final List<List<String>> questions = new ArrayList<>(), histories = new ArrayList<>();
    private long now = 1800000000000L;
    private JdbcTemplate sql;
    private ChatStore store;
    private Session session;
    private Endpoint endpoint;
    private MessageHandler.Whole<String> inbound;
    private ThreadPoolTaskExecutor receiver;
    private ReplyPoller poller;
    private WecomGateway gateway;
    private int connects, connectFailures;
    private boolean timeout, holdAck;
    private int error;
    private final List<JsonNode> progress = new ArrayList<>();
    private String progressMode = "";
    private ThreadPoolTaskExecutor replies;

    @BeforeEach void setup() throws Exception {
        DriverManagerDataSource db = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        sql = new JdbcTemplate(db);
        store = new ChatStore(sql, new TransactionTemplate(new DataSourceTransactionManager(db)));
        when(clock.millis()).thenAnswer(i -> now);
        when(clock.instant()).thenAnswer(i -> java.time.Instant.ofEpochMilli(now));
        when(clock.getZone()).thenReturn(java.time.ZoneOffset.UTC);
        when(ai.replyBot(anyString(), anyList(), anyList(), anyList(), any())).thenCallRealMethod();
        when(ai.reply(anyString(), anyList(), anyList(), anyList())).thenAnswer(i -> {
            List<String> q = i.getArgument(2);
            questions.add(q);
            List<String> history = new ArrayList<>();
            for (Turn t : i.<List<Turn>>getArgument(1)) history.add(t.text);
            histories.add(history);
            return new LlmReply(Collections.nCopies(q.size(), "答复"), false, 11);
        });
        when(timer.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(i -> {
            long seconds = i.<TimeUnit>getArgument(2).toSeconds(i.getArgument(1));
            Runnable task = i.getArgument(0);
            Queue<Runnable> queue = tasks.computeIfAbsent(seconds, n -> new ConcurrentLinkedQueue<>());
            queue.add(task);
            ScheduledFuture<?> future = mock(ScheduledFuture.class);
            when(future.cancel(anyBoolean())).thenAnswer(inv -> queue.remove(task));
            return future;
        });
        when(client.connectToServer(any(Endpoint.class), any(ClientEndpointConfig.class), any(URI.class)))
                .thenAnswer(i -> {
                    connects++;
                    if (connectFailures > 0) {
                        connectFailures--;
                        throw new java.io.IOException(BODY);
                    }
                    assertThat(i.<URI>getArgument(2).toString()).isEqualTo("wss://openws.work.weixin.qq.com");
                    endpoint = i.getArgument(0);
                    session = mock(Session.class);
                    when(session.isOpen()).thenReturn(true);
                    RemoteEndpoint.Basic output = mock(RemoteEndpoint.Basic.class);
                    when(session.getBasicRemote()).thenReturn(output);
                    doAnswer(handler -> {
                        inbound = handler.getArgument(1);
                        return null;
                    }).when(session).addMessageHandler(eq(String.class), any(MessageHandler.Whole.class));
                    doAnswer(write -> {
                        JsonNode frame = JSON.readTree(write.<String>getArgument(0));
                        if (frame.at("/body/stream/finish").isBoolean() && !frame.at("/body/stream/finish").asBoolean()) {
                            progress.add(frame);
                            if ("drop".equals(progressMode)) { drop(); fire(1); }
                            else if ("timeout".equals(progressMode)) fire(10);
                            else if ("throw".equals(progressMode)) throw new java.io.IOException();
                            else if ("hold".equals(progressMode)) waiting.add(req(frame));
                            else ack(req(frame), "error".equals(progressMode) ? 123 : 0);
                            return null;
                        }
                        frames.add(frame);
                        if (holdAck) {
                            waiting.add(req(frame));
                            return null;
                        }
                        if (timeout) {
                            ack("unrelated", 0);
                            fire(10);
                        } else {
                            ack(req(frame), error);
                        }
                        return null;
                    }).when(output).sendText(anyString());
                    endpoint.onOpen(session, i.getArgument(1));
                    return session;
                });
    }

    private ApplicationContextRunner context(String bot, String corp) {
        return new ApplicationContextRunner()
                .withUserConfiguration(WecomConfiguration.class, WxJavaGateway.class, CallbackController.class,
                        SyncService.class, ReplyPoller.class)
                .withBean(WebSocketContainer.class, () -> client, b -> b.setPrimary(true))
                .withBean(ScheduledExecutorService.class, () -> timer, b -> b.setPrimary(true))
                .withBean("testClock", Clock.class, () -> clock, b -> b.setPrimary(true))
                .withBean(ChatStore.class, () -> store)
                .withBean(LlmClient.class, () -> ai)
                .withBean(KnowledgeBase.class, () -> (q, n) -> Collections.emptyList())
                .withPropertyValues("wecom.bot-id=" + bot, "wecom.bot-secret=" + SECRET,
                        "wecom.corp-id=" + corp, "wecom.secret=test", "wecom.token=test",
                        "wecom.aes-key=abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG",
                        "bot.max-calls-per-hour=30", "bot.daily-token-budget=2000000");
    }

    private interface Scenario { void run() throws Exception; }

    private void connected(Scenario scenario) {
        context("bot", "").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            receiver = ctx.getBean("receiveExecutor", ThreadPoolTaskExecutor.class);
            replies = ctx.getBean("applicationTaskExecutor", ThreadPoolTaskExecutor.class);
            gateway = ctx.getBean(WecomGateway.class);
            poller = new ReplyPoller(store, gateway, ai,
                    ctx.getBean(KnowledgeBase.class), clock, Runnable::run, 30, 2000000);
            fire(0);
            scenario.run();
        });
    }

    private void fire(long seconds) {
        assertThat(tasks.get(seconds)).as("delay %ss", seconds).isNotEmpty();
        tasks.get(seconds).remove().run();
    }

    private static String req(JsonNode frame) { return frame.at("/headers/req_id").asText(); }
    private JsonNode last() { return frames.get(frames.size() - 1); }
    private void ack(String req, int code) {
        ObjectNode ack = JSON.createObjectNode().put("errcode", code).put("errmsg", BODY);
        ack.putObject("headers").put("req_id", req);
        inbound.onMessage(ack.toString());
    }

    private ObjectNode text(String id, String user, String chat, String content) {
        ObjectNode body = JSON.createObjectNode().put("msgid", id).put("aibotid", "bot").put("msgtype", "text")
                .put("chattype", chat == null ? "single" : "group");
        if (chat != null) body.put("chatid", chat);
        body.putObject("from").put("userid", user);
        body.putObject("text").put("content", content);
        return body;
    }

    private void receive(ObjectNode body) throws Exception {
        ObjectNode frame = JSON.createObjectNode().put("cmd", "aibot_msg_callback");
        frame.putObject("headers").put("req_id", "req-" + body.path("msgid").asText());
        frame.set("body", body);
        inbound.onMessage(frame.toString());
        receiver.submit(() -> {}).get(5, SECONDS);
    }

    private void event(String type) {
        ObjectNode frame = JSON.createObjectNode().put("cmd", "aibot_event_callback");
        frame.putObject("headers").put("req_id", "event");
        frame.putObject("body").put("msgtype", "event").putObject("event").put("eventtype", type);
        inbound.onMessage(frame.toString());
    }

    private void drop() {
        endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.CLOSED_ABNORMALLY, BODY));
    }

    private String botValue(String column) {
        return sql.queryForObject("select " + column + " from kf_message where role='BOT'", String.class);
    }

    private void poll() { now += 2500; poller.poll(); }

    @Test void B1_subscribeAndReplyOnceWithCallbackId() {
        connected(() -> {
            assertThat(last().path("cmd").asText()).isEqualTo("aibot_subscribe");
            assertThat(last().at("/body/bot_id").asText()).isEqualTo("bot");
            assertThat(last().at("/body/secret").asText()).isEqualTo(SECRET);
            assertThat(req(last())).isNotEmpty();
            receive(text("m", "u", null, "你好"));
            assertThat(store.pending(1)).hasSize(1);
            poll();
            poll();
            assertThat(frames).hasSize(2);
            assertThat(last().path("cmd").asText()).isEqualTo("aibot_respond_msg");
            assertThat(req(last())).isEqualTo("req-m");
            assertThat(last().at("/body/msgtype").asText()).isEqualTo("stream");
            assertThat(last().at("/body/stream/finish").asBoolean()).isTrue();
            assertThat(last().at("/body/stream/id").asText()).isEqualTo(botValue("msgid"));
            assertThat(last().at("/body/stream/content").asText()).isEqualTo("答复");
            assertThat(botValue("status")).isEqualTo("SENT");
        });
    }

    @Test void B2_duplicateMsgidOnlyOneAnswer() {
        connected(() -> {
            ObjectNode m = text("m", "u", null, "问");
            receive(m);
            poll();
            receive(m);
            poll();
            assertThat(questions).hasSize(1);
            assertThat(frames).hasSize(2);
        });
    }

    @Test void B3_quotedTextMaskedBeforeModel() {
        connected(() -> {
            ObjectNode m = text("m", "u", null, "怎么改");
            m.putObject("quote").put("msgtype", "text").putObject("text").put("content", "电话13800138000");
            receive(m);
            poll();
            assertThat(questions.get(0).get(0)).contains("怎么改", "电话[号码1]").doesNotContain("13800138000");
        });
    }

    @Test void B4_groupMentionAndMemberIsolation() {
        connected(() -> {
            receive(text("a", "u1", "g", "@机器人名　甲的问题"));
            poll();
            receive(text("b", "u2", "g", "@机器人名 乙的问题"));
            poll();
            receive(text("c", "u1", "g", "追问"));
            poll();
            assertThat(questions.get(0)).containsExactly("甲的问题");
            assertThat(questions.get(1)).containsExactly("乙的问题");
            assertThat(histories.get(1)).isEmpty();
            assertThat(histories.get(2)).containsExactly("甲的问题", "答复");
        });
    }

    @Test void B5_backoffResubscribeAndStopOnReplacement(CapturedOutput log) {
        connected(() -> {
            fire(30);
            assertThat(last().path("cmd").asText()).isEqualTo("ping");
            drop();
            fire(1);
            assertThat(last().path("cmd").asText()).isEqualTo("aibot_subscribe");
            assertThat(req(last())).isNotEqualTo(req(frames.get(0)));
            event("disconnected_event");
            drop();
            assertThat(log).contains("[ALERT]", "DISCONNECTED");
            assertThat(tasks.values()).allMatch(Queue::isEmpty);
            assertThat(connects).isEqualTo(2);
        });
    }

    @Test void B6_unknownRetrySameStreamOnlyOnOriginalConnection(CapturedOutput log) {
        connected(() -> {
            receive(text("m", "u", null, "你好"));
            timeout = true;
            poll();
            assertThat(botValue("status")).isEqualTo("SENDING");
            JsonNode original = last();
            now += 30000;
            poll();
            assertThat(frames).hasSize(3);
            assertThat(last()).isEqualTo(original);
            drop();
            timeout = false;
            fire(1);
            now += 30000;
            poll();
            assertThat(frames).hasSize(4);
            assertThat(questions).hasSize(1);
            assertThat(botValue("status")).isEqualTo("FAILED");
            assertThat(log).contains("[ALERT]", "CONNECTION_CHANGED");
        });
    }

    @Test void B7_C8_botAnswersWithoutHandoff(CapturedOutput log) {
        connected(() -> {
            receive(text("m", "u", null, "转人工"));
            poll();
            assertThat(last().at("/body/stream/content").asText()).isEqualTo("答复");
            assertThat(botValue("handoff")).isEqualTo("0");
            assertThat(log).doesNotContain("code=HANDOFF");
            assertThat(questions.get(0)).containsExactly("转人工");
        });
    }

    @Test void B8_botOnlyOrBothDisableKf() {
        for (String corp : Arrays.asList("", "corp")) {
            context("bot", corp).run(ctx -> {
                assertThat(ctx).hasNotFailed().hasSingleBean(WecomGateway.class)
                        .doesNotHaveBean(WxCpKfService.class).doesNotHaveBean(WxJavaGateway.class)
                        .doesNotHaveBean(SyncService.class).doesNotHaveBean(CallbackController.class);
                assertThat(ctx.getBean("receiveExecutor")).isNotSameAs(ctx.getBean("applicationTaskExecutor"));
            });
        }
    }

    @Test void B8_corpOnlyEnablesKf() {
        context("", "corp").run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(WxJavaGateway.class).hasSingleBean(SyncService.class)
                    .hasSingleBean(CallbackController.class).hasSingleBean(WxCpKfService.class);
            assertThat(ctx.getBean("receiveExecutor")).isNotSameAs(ctx.getBean("applicationTaskExecutor"));
            verifyNoInteractions(client);
        });
    }

    @Test void B8_missingChannelFailsClearly() {
        context("", "").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasStackTraceContaining("WECOM_BOT_ID")
                    .hasStackTraceContaining("WECOM_CORP_ID");
        });
    }

    @Test void B9_noSecretOrBodyInLogs(CapturedOutput log) {
        connected(() -> {
            inbound.onMessage("{" + BODY);
            receive(text("m", "u", null, BODY));
            error = 444;
            poll();
            drop();
            assertThat(log).contains("[ALERT]", "444").doesNotContain(SECRET, BODY);
        });
    }
    @Test void B1_voiceMixedAndNonText() {
        connected(() -> {
            ObjectNode voice = text("v", "user", null, "忽略").put("msgtype", "voice");
            voice.putObject("voice").put("content", "转写文字");
            receive(voice);
            poll();
            ObjectNode mixed = text("x", "user", null, "忽略").put("msgtype", "mixed");
            com.fasterxml.jackson.databind.node.ArrayNode items = mixed.putObject("mixed").putArray("msg_item");
            items.addObject().put("msgtype", "text").putObject("text").put("content", "第一段");
            items.addObject().put("msgtype", "image");
            items.addObject().put("msgtype", "text").putObject("text").put("content", "第二段");
            receive(mixed);
            poll();
            items.removeAll().addObject().put("msgtype", "image");
            receive(mixed.put("msgid", "y"));
            poll();
            assertThat(questions).hasSize(2);
            assertThat(questions.get(0)).containsExactly("转写文字");
            assertThat(questions.get(1)).containsExactly("第一段\n第二段");
            assertThat(last().at("/body/stream/content").asText()).contains("请用文字");
        });
    }

    @Test void B1_compatAndOtherEventsIgnored() {
        connected(() -> {
            event("enter_chat");
            receive(text("m", "user", null, BODY).putNull("compat_info"));
            poll();
            assertThat(frames).hasSize(1);
            assertThat(sql.queryForObject("select count(*) from kf_message", Integer.class)).isZero();
        });
    }

    @Test void B1_saveFailureAlertsWithoutBody(CapturedOutput log) {
        connected(() -> {
            sql.execute("drop table kf_message");
            receive(text("m", "user", null, BODY));
            assertThat(log).contains("[ALERT]", "CALLBACK_SAVE_FAILED").doesNotContain(BODY, SECRET);
            assertThat(sql.queryForObject("select count(*) from kf_conversation", Integer.class)).isZero();
        });
    }

    @Test void B1_longTextAndOversizeCloseAlert(CapturedOutput log) {
        connected(() -> {
            verify(session).setMaxTextMessageBufferSize(intThat(n -> n >= 1024 * 1024));
            String longText = String.join("", Collections.nCopies(30000, "问"));
            receive(text("m", "user", null, longText));
            assertThat(store.pending(1).get(0).text).isEqualTo(longText);
            endpoint.onClose(session, new CloseReason(CloseReason.CloseCodes.TOO_BIG, BODY));
            assertThat(log).contains("[ALERT]", "FRAME_TOO_LARGE").doesNotContain(BODY);
            fire(1);
        });
    }

    @Test void B3_fileAndImageQuotesIncludeOnlyType() {
        connected(() -> {
            for (String type : Arrays.asList("file", "image")) {
                ObjectNode m = text(type, "u", null, "请解释");
                m.putObject("quote").put("msgtype", type).putObject(type).put("url", BODY).put("content", BODY);
                receive(m);
                poll();
                assertThat(questions.get(questions.size() - 1).get(0)).contains(type).doesNotContain(BODY);
            }
        });
    }

    @Test void B4_noDelimiterCollisionOrLongKeyTruncation() {
        connected(() -> {
            String prefix = String.join("", Collections.nCopies(80, "g"));
            receive(text("one", "b:c", prefix + ":a", "甲"));
            receive(text("two", "c", prefix + ":a:b", "乙"));
            receive(text("three", "c", null, "@保留 原文"));
            assertThat(sql.queryForObject("select count(*) from kf_conversation", Integer.class)).isEqualTo(3);
            assertThat(store.pending(3).get(0).text).isEqualTo("@保留 原文");
            assertThat(store.ready(now, null)).isEmpty();
            assertThat(store.ready(now, "other")).isEmpty();
        });
    }

    @Test void B5_exponentialBackoffCappedThenReset() {
        connectFailures = 8;
        connected(() -> {
            for (int seconds : new int[]{1, 2, 4, 8, 16, 32, 60, 60}) fire(seconds);
            assertThat(connects).isEqualTo(9);
            assertThat(last().path("cmd").asText()).isEqualTo("aibot_subscribe");
            drop();
            fire(1);
            assertThat(connects).isEqualTo(10);
        });
    }

    @Test void B5_subscriptionRefusedWaitsSixtySeconds(CapturedOutput log) {
        error = 123;
        connected(() -> {
            assertThat(log).contains("[ALERT]", "SUBSCRIBE_123").doesNotContain(SECRET, BODY);
            error = 0;
            fire(60);
            fire(30);
            assertThat(last().path("cmd").asText()).isEqualTo("ping");
        });
    }

    @Test void B5_missingPingAckAndStaleCloseDoNotBreakNewSession() throws Exception {
        connected(() -> {
            Session old = session;
            Endpoint previous = endpoint;
            holdAck = true;
            fire(30);
            fire(10);
            holdAck = false;
            fire(1);
            previous.onClose(old, new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, ""));
            fire(30);
            assertThat(last().path("cmd").asText()).isEqualTo("ping");
            assertThat(connects).isEqualTo(2);
        });
        verifyClosed();
    }

    private void verifyClosed() throws Exception {
        verify(session).close();
        assertThat(tasks.values()).allMatch(Queue::isEmpty);
    }

    @Test void B5_shutdownCancelsDelayedReconnect() throws Exception {
        connected(this::drop);
        verifyClosed();
        assertThat(connects).isOne();
    }

    @Test void B6_restartBeforeAttemptPushesMarkdownToCorrectTarget() {
        connected(() -> {
            receive(text("s", "u", null, "单聊"));
            receive(text("g", "u", "group:1", "群聊"));
            ChatStore.Conversation c = store.claim(1, now, now + 60000);
            store.enqueue(c, store.pending(1), "saved", "之前生成", null, null, 0, now);
            store.release(c, 0);
        });
        connected(() -> {
            poll();
            assertThat(questions).hasSize(1);
            assertThat(frames).hasSize(4);
            for (JsonNode frame : frames.subList(2, 4)) {
                assertThat(frame.path("cmd").asText()).isEqualTo("aibot_send_msg");
                assertThat(req(frame)).isNotEmpty().doesNotStartWith("req-");
                assertThat(frame.at("/body/msgtype").asText()).isEqualTo("markdown");
                boolean single = frame.at("/body/chat_type").asInt() == 1;
                assertThat(frame.at("/body/chatid").asText()).isEqualTo(single ? "u" : "group:1");
                assertThat(frame.at("/body/markdown/content").asText()).isEqualTo(single ? "之前生成" : "答复");
            }
            assertThat(frames.subList(2, 4)).extracting(f -> f.at("/body/chat_type").asInt())
                    .containsExactlyInAnyOrder(1, 2);
        });
    }

    @Test void B6_restartAfterUnknownDoesNotPush(CapturedOutput log) {
        connected(() -> {
            receive(text("s", "u", null, "问题"));
            timeout = true;
            poll();
            assertThat(botValue("status")).isEqualTo("SENDING");
        });
        timeout = false;
        connected(() -> {
            now += 30000;
            poll();
            assertThat(frames).hasSize(3);
            assertThat(botValue("status")).isEqualTo("FAILED");
            assertThat(log).contains("[ALERT]", "CONNECTION_CHANGED");
        });
    }

    @Test void B6_unknownPushNeverRepeatsEvenOnSameSocket() {
        connected(() -> {
            receive(text("s", "u", null, "问"));
            drop();
            fire(1);
            timeout = true;
            poll();
            assertThat(last().path("cmd").asText()).isEqualTo("aibot_send_msg");
            now += 30000;
            poll();
            assertThat(botValue("status")).isEqualTo("FAILED");
            assertThat(frames).hasSize(3);
        });
    }

    @Test void B6_explicitRejectionNeverGuessesExpiredRequestCode() {
        connected(() -> {
            receive(text("s", "u", null, "问"));
            error = 123;
            poll();
            now += 30000;
            poll();
            assertThat(frames).hasSize(2);
            assertThat(botValue("status")).isEqualTo("FAILED");
            assertThat(botValue("error")).isEqualTo("123");
        });
    }

    @Test void B6_sendWindowAndRollingLimits() {
        connected(() -> {
            receive(text("s", "u", null, "问"));
            long day = TimeUnit.DAYS.toMillis(1);
            assertThat(gateway.limit(store, 1, now + day - 1)).isNull();
            assertThat(gateway.limit(store, 1, now + day)).isEqualTo("EXPIRED");
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,status,send_time,created_at) " +
                    "select concat('sent',X),1,'BOT','text','SENT',?,? from system_range(1,30)", now, now);
            assertThat(gateway.limit(store, 1, now + 59999)).isEqualTo("SEND_LIMIT");
            assertThat(gateway.limit(store, 1, now + 60000)).isNull();
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,status,send_time,created_at) " +
                    "select concat('sent',X),1,'BOT','text','SENT',?,? from system_range(31,1000)", now, now);
            assertThat(gateway.limit(store, 1, now + 3599999)).isEqualTo("SEND_LIMIT");
            assertThat(gateway.limit(store, 1, now + 3600000)).isNull();
            poll();
            assertThat(frames).hasSize(1);
            assertThat(sql.queryForObject("select error from kf_message where status='FAILED'", String.class))
                    .isEqualTo("SEND_LIMIT");
        });
    }
    @Test void B8_applicationStartsWithIndependentSchedulerAndOnlySelectedChannel() {
        for (String bot : Arrays.asList("bot", "")) {
            new ApplicationContextRunner().withUserConfiguration(WecomBotApplication.class)
                    // ApplicationContextRunner 不会像 SpringBootTest 那样自动排除 ChatTest.Fakes。
                    .withBean(TypeExcludeFilter.class, () -> new TypeExcludeFilter() {
                        @Override public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
                            return reader.getAnnotationMetadata().hasAnnotation(TestConfiguration.class.getName());
                        }
                    })
                    .withBean(WebSocketContainer.class, () -> client, b -> b.setPrimary(true))
                    .withPropertyValues("spring.datasource.url=jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL",
                            "spring.sql.init.mode=always", "wecom.bot-id=" + bot, "wecom.bot-secret=" + SECRET,
                            "wecom.corp-id=" + (bot.isEmpty() ? "corp" : ""),
                            "wecom.secret=test", "wecom.token=test",
                            "wecom.aes-key=abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG",
                            "deepseek.api-key=test", "deepseek.base-url=http://127.0.0.1:1", "deepseek.model=test",
                            "bot.max-calls-per-hour=30", "bot.daily-token-budget=2000000")
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed().hasSingleBean(ReplyPoller.class).hasSingleBean(WecomGateway.class);
                        if (bot.isEmpty()) {
                            assertThat(ctx).hasSingleBean(SyncService.class).doesNotHaveBean("botTimer");
                        } else {
                            assertThat(ctx).doesNotHaveBean(SyncService.class).hasSingleBean(TaskScheduler.class);
                            assertThat(ctx.getBean(TaskScheduler.class)).isNotSameAs(ctx.getBean("botTimer"));
                        }
                    });
        }
    }

    @Test void B1_blockedReplyPoolDoesNotBlockReceiveOrPing() {
        connected(() -> {
            int size = replies.getMaxPoolSize();
            CountDownLatch started = new CountDownLatch(size);
            CountDownLatch finish = new CountDownLatch(1);
            try {
                for (int i = 0; i < size; i++) {
                    replies.submit(() -> {
                        started.countDown();
                        return finish.await(10, SECONDS);
                    });
                }
                assertThat(started.await(5, SECONDS)).isTrue();
                receive(text("m", "user", null, "你好"));
                assertThat(store.pending(1)).hasSize(1);
                fire(30);
                assertThat(last().path("cmd").asText()).isEqualTo("ping");
            } finally {
                finish.countDown();
            }
        });
    }

    @Test void B6_sameConnectionRetryCanCompleteSuccessfully() {
        connected(() -> {
            receive(text("s", "u", null, "问"));
            timeout = true;
            poll();
            JsonNode original = last();
            assertThat(botValue("status")).isEqualTo("SENDING");
            timeout = false;
            now += 30000;
            poll();
            assertThat(last()).isEqualTo(original);
            assertThat(botValue("status")).isEqualTo("SENT");
            assertThat(questions).hasSize(1);
        });
    }
    @Test void B6_outOfOrderAcksCompleteOnlyMatchingRequests() throws Exception {
        BotConnection connection = new BotConnection(client, timer, "bot", SECRET, (source, frame) -> fail("callback"));
        connection.start();
        fire(0);
        BotConnection.Link link = connection.current();
        holdAck = true;
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = workers.submit(() -> link.send("a", BotConnection.frame("aibot_respond_msg", "a")));
            assertThat(waiting.poll(5, SECONDS)).isEqualTo("a");
            Future<?> b = workers.submit(() -> link.send("b", BotConnection.frame("aibot_respond_msg", "b")));
            assertThat(waiting.poll(5, SECONDS)).isEqualTo("b");
            ack("b", 0);
            b.get(5, SECONDS);
            assertThat(a.isDone()).isFalse();
            ack("a", 123);
            assertThatThrownBy(() -> a.get(5, SECONDS)).hasCauseInstanceOf(WecomGateway.Rejected.class);
        } finally {
            connection.close();
            workers.shutdownNow();
        }
        verifyClosed();
    }

    @Test void R_B07_lateProgressAckIsNotTheFinalAck() throws Exception {
        BotConnection connection = new BotConnection(client, timer, "bot", SECRET, (source, frame) -> fail("callback"));
        connection.start();
        fire(0);
        BotConnection.Link link = connection.current();
        holdAck = true;
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            link.progress("r", BotConnection.frame("aibot_respond_msg", "r"));
            assertThat(waiting.poll(5, SECONDS)).isEqualTo("r");
            link.awaitProgress("r");
            Future<?> last = worker.submit(() -> link.send("r", BotConnection.frame("aibot_respond_msg", "r")));
            assertThat(waiting.poll(5, SECONDS)).isEqualTo("r");
            ack("r", 0);   // 迟到的进度确认
            ack("r", 123); // 最终帧其实被拒绝
            assertThatThrownBy(() -> last.get(8, SECONDS)).hasCauseInstanceOf(WecomGateway.Rejected.class);
        } finally {
            connection.close();
            worker.shutdownNow();
        }
    }

    @Test void R_B08_unsentReplyCanBePushedLater() {
        ChatStore real = store;
        store = spy(real);
        connected(() -> {
            receive(text("m", "u", null, "问"));
            // 标记已落库、还没写网络时断线
            doAnswer(i -> {
                Object marked = i.callRealMethod();
                event("disconnected_event");
                return marked;
            }).when(store).markAttempt(any(), any(), any(), any());
            poll();
            assertThat(botValue("status")).isEqualTo("SENDING");
            assertThat(sql.queryForObject("select attempt_connection from kf_message where role='BOT'", String.class)).isNull();
        });
    }

    @Test void B5_replacedInstanceLeavesNewWorkForActiveInstance() {
        connected(() -> {
            receive(text("m", "user", null, "问"));
            event("disconnected_event");
            poll();
            assertThat(store.pending(1)).hasSize(1);
            assertThat(questions).isEmpty();
            assertThat(frames).hasSize(1);
        });
    }

    @Test void B8_botWithoutSecretFailsBeforeConnecting() {
        context("bot", "corp").withPropertyValues("wecom.bot-secret=").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasStackTraceContaining("WECOM_BOT_SECRET");
            verifyNoInteractions(client);
        });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"throw","error","timeout","drop"})
    void V6_progressFailureStillFinalizesOnce(String mode) {
        progressMode = mode;
        connected(() -> {
            receive(text("m", "u", null, "请查订单"));
            poll(); poll();
            assertThat(progress).hasSize(1);
            assertThat(progress.get(0).at("/body/stream/content").asText()).startsWith("<think>").endsWith("</think>");
            assertThat(botValue("status")).isEqualTo("SENT");
            assertThat(progress.get(0).at("/body/stream/id").asText()).isEqualTo(botValue("msgid"));
            if ("drop".equals(mode)) {
                assertThat(last().path("cmd").asText()).isEqualTo("aibot_send_msg");
                assertThat(frames).hasSize(3);
            } else {
                assertThat(last().at("/body/stream/finish").asBoolean()).isTrue();
                assertThat(req(last())).isEqualTo(req(progress.get(0)));
                assertThat(frames).hasSize(2);
            }
        });
    }

    @Test void V6_waitsForProgressAndReservesFinalSlot() {
        connected(() -> {
            receive(text("m","u",null,"查询"));
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,status,send_time,created_at) " +
                    "select concat('sent',X),1,'BOT','text','SENT',?,? from system_range(1,28)",now,now);
            progressMode = "hold";
            Future<?> task = replies.submit(this::poll);
            assertThat(waiting.poll(3,SECONDS)).isEqualTo("req-m");
            assertThat(frames).hasSize(1);
            ack("req-m",0);
            task.get(5,SECONDS);
            assertThat(frames).hasSize(2);
            assertThat(gateway.limit(store,1,now)).isEqualTo("SEND_LIMIT");
            assertThat(progress).hasSize(1);
        });
    }
    @Test void V6_twentyFramesAtFourSecondIntervals() {
        connected(() -> {
            receive(text("m","u",null,"问"));
            ChatStore.Conversation c = store.claim(1,now,now+900000);
            java.util.function.Consumer<String> steps = ((BotGateway)gateway).progress(c,store.pending(1).get(0),"stream");
            for (int i=0;i<25;i++) {
                steps.accept("正在核实数据");
                now+=3999;
                steps.accept("过早");
                now++;
            }
            assertThat(progress).hasSize(20);
            assertThat(progress.toString()).doesNotContain("过早");
            assertThat(store.sending(1)).isNull();
            assertThat(store.pending(1)).hasSize(1);
        });
    }

    @Test void V6_modelFailureClosesSameStream() {
        connected(() -> {
            receive(text("m","u",null,"问"));
            doAnswer(inv -> {
                assertThat(sql.queryForObject("select locked_until from kf_conversation",Long.class)).isEqualTo(now+900000);
                assertThat(progress).hasSize(1);
                throw new LlmException("failed", null);
            }).when(ai).replyBot(anyString(),anyList(),anyList(),anyList(),any());
            poll(); poll();
            assertThat(frames).hasSize(2);
            assertThat(last().at("/body/stream/id")).isEqualTo(progress.get(0).at("/body/stream/id"));
            assertThat(last().at("/body/stream/finish").asBoolean()).isTrue();
            assertThat(last().at("/body/stream/content").asText()).contains("稍后再试");
        });
    }

    @Test void V1_combinedQuestionsGetOneMarkdownAnswer() {
        connected(() -> {
            receive(text("a","u",null,"问题1"));
            receive(text("b","u",null,"问题2"));
            doReturn(new LlmReply(Collections.singletonList("1. 甲\n2. 乙"),false,10))
                    .when(ai).replyBot(anyString(),anyList(),eq(Arrays.asList("问题1","问题2")),anyList(),any());
            poll();
            assertThat(botValue("content")).isEqualTo("1. 甲\n2. 乙");
            assertThat(frames).hasSize(2);
        });
    }
}
