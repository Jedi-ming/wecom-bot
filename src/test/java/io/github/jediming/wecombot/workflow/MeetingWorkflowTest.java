package io.github.jediming.wecombot.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.chat.ReplyPoller;
import io.github.jediming.wecombot.llm.DeepSeekClient;
import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.wecom.WecomGateway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@ExtendWith(OutputCaptureExtension.class)
class MeetingWorkflowTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String OK = "{\"meeting_id\":\"m\",\"meeting_link\":\"https://meet.test/abc\",\"meeting_code\":\"123456789\"}";
    static final String USER = "private-uid";
    final Clock clock = mock(Clock.class);
    final WecomGateway wx = mock(WecomGateway.class);
    final MockEnvironment env = new MockEnvironment().withProperty("wecom.bot-id", "bot")
            .withProperty("wecom.bot-secret", "fake-secret").withProperty("tools.wecom-cli", "fake-cli")
            .withProperty("bot.allowed-users", USER + ",other");
    final List<JsonNode> model = new CopyOnWriteArrayList<>();
    final List<JsonNode> creates = new CopyOnWriteArrayList<>();
    final Queue<String> responses = new ConcurrentLinkedQueue<>();
    final AtomicInteger exchanges = new AtomicInteger();
    final ObjectNode args = JSON.createObjectNode().put("subject", "需求评审").put("begin", "2026-12-28 15:00")
            .put("attendees", "张三");
    volatile long now = Instant.parse("2026-12-26T04:00:00Z").toEpochMilli();
    String sender = "s:" + USER, answer = "请核对。";
    boolean ambiguous, expire, directory;
    String freeResponse, contacts;
    Runnable onExchange = () -> {};
    int searches;
    JsonNode free;
    final AtomicInteger buildingCalls = new AtomicInteger();
    final List<JsonNode> roomQueries = new CopyOnWriteArrayList<>();
    final Queue<String> roomResponses = new ConcurrentLinkedQueue<>();
    final ObjectNode buildings = JSON.createObjectNode();
    final ObjectNode rooms = JSON.createObjectNode();
    String buildingsError;
    CountDownLatch parallel;

    void building(String city, String name) {
        buildings.withArray("buildings").addObject().put("name", name).put("city", city);
        buildings.put("total_count", buildings.get("buildings").size());
    }

    ObjectNode room(String name, int seats) {
        return JSON.createObjectNode().put("name", name).put("floor", "16F")
                .put("capacity", seats).put("meeting_room_id", "private-room-" + name);
    }

    void recommend(String name, int seats) {
        rooms.withArray("recommendations").add(room(name, seats));
    }

    void target(String name, int seats, String status) {
        rooms.withArray("target").addObject().put("status", status).set("room", room(name, seats));
    }

    void rendezvous() throws InterruptedException {
        if (parallel != null) {
            parallel.countDown();
            assertThat(parallel.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }
    JdbcTemplate sql;
    ChatStore store;
    ReplyPoller poller;
    DeepSeekClient llm;
    ArrayNode calls;

    @BeforeEach void setup() {
        building("深圳", "创新大厦A座");
        rooms.putObject("inferred_building").put("city", "深圳").put("name", "创新大厦A座").put("source", "usual");
        rooms.putArray("recommendations");
        DriverManagerDataSource db = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        sql = new JdbcTemplate(db);
        store = new ChatStore(sql, new TransactionTemplate(new DataSourceTransactionManager(db)));
        when(clock.millis()).thenAnswer(i -> now);
        when(clock.instant()).thenAnswer(i -> Instant.ofEpochMilli(now));
        when(clock.getZone()).thenReturn(ZoneId.of("Asia/Shanghai"));
        when(wx.ready(any(), anyLong())).thenAnswer(i -> store.ready(i.getArgument(1), "bot"));
        when(wx.state(anyString(), anyString())).thenReturn(1);
        llm = new DeepSeekClient("http://127.0.0.1:1", "fake", "fake");
        RestTemplate rest = (RestTemplate) ReflectionTestUtils.getField(llm, "restTemplate");
        MockRestServiceServer.bindTo(rest).build().expect(manyTimes(), anything()).andRespond(req -> {
            model.add(JSON.readTree(((MockClientHttpRequest) req).getBodyAsBytes()));
            ObjectNode root = JSON.createObjectNode();
            root.putObject("usage").put("total_tokens", 7);
            ObjectNode choice = root.putArray("choices").addObject().put("finish_reason", calls == null ? "stop" : "tool_calls");
            ObjectNode msg = choice.putObject("message").put("role", "assistant");
            if (calls != null) {
                msg.set("tool_calls", calls);
                calls = null;
            } else msg.put("content", answer);
            return withSuccess(root.toString(), MediaType.APPLICATION_JSON).createResponse(req);
        });
        restart();
    }

    void restart() {
        if (poller != null) poller.closeTools();
        poller = new ReplyPoller(store, wx, llm, (q, n) -> Collections.emptyList(), clock, Runnable::run, 30, 2000000, env);
        Object tools = ReflectionTestUtils.getField(poller, "tools");
        Object meetings = ReflectionTestUtils.getField(tools, "meetings");
        if (meetings != null) {
            WecomCli fake = new WecomCli("fake-cli", "bot", "fake-secret", clock,
                    request -> {
                        onExchange.run();
                        return "{\"errcode\":0,\"token\":\"fake-token" + exchanges.incrementAndGet() + "\"}";
                    }, this::command);
            ReflectionTestUtils.setField(meetings, "cli", fake);
        }
    }

    @AfterEach void close() { poller.closeTools(); }

    String command(List<String> argv, Map<String,String> env) throws Exception {
        assertThat(argv).startsWith("fake-cli").doesNotContain("fake-secret", "fake-token");
        assertThat(argv.get(argv.size()-2)).isEqualTo("--json");
        assertThat(env.get("WECOM_CLI_ACCESS_TOKEN")).isEqualTo("fake-token" + exchanges.get());
        JsonNode body = JSON.readTree(argv.get(argv.size()-1));
        switch (String.join(" ", argv.subList(1, argv.size()-2))) {
            case "contact users search":
                searches++;
                if (contacts != null) return contacts;
                ArrayNode users = JSON.createArrayNode();
                if (directory) {
                    assertThat(body.get("keywords").size()).isBetween(1, 10);
                    for (JsonNode word : body.get("keywords"))
                        users.addObject().put("name", word.asText()).put("userid", "id-" + word.asText());
                    return JSON.createObjectNode().set("users", users).toString();
                }
                users.addObject().put("userid", "zhang-id").put("name", "张三(San)").put("position", "开发")
                        .put("email", "hidden@example.com").putArray("departments").add("公司/研发");
                if (ambiguous) users.addObject().put("userid", "other-id").put("name", "张三").put("position", "销售")
                        .putArray("departments").add("公司/市场");
                return JSON.createObjectNode().set("users", users).toString();
            case "meeting rooms buildings list":
                buildingCalls.incrementAndGet();
                assertThat(body.size()).isZero();
                rendezvous();
                return buildingsError == null ? buildings.toString() : buildingsError;
            case "meeting rooms search":
                roomQueries.add(body);
                rendezvous();
                String next = roomResponses.poll();
                return next == null ? rooms.toString() : next;
            case "calendar schedules free list":
                rendezvous();
                free = body;
                if (freeResponse != null) return freeResponse;
                ObjectNode result = JSON.createObjectNode().put("total_count", 1);
                result.putArray("slots").addObject().<ObjectNode>setAll((ObjectNode) body).putArray("available_users")
                        .addObject().put("userid", USER).put("name", "王海明(Jed Wang)");
                return result.toString();
            case "meeting create":
                creates.add(body);
                if (expire) now += 1000000;
                String response = responses.poll();
                if ("timeout".equals(response)) throw new TimeoutException();
                return response == null ? OK : response;
            default: throw new AssertionError(argv);
        }
    }

    void incoming(String text) {
        store.saveCallback("bot", new WecomGateway.Incoming(UUID.randomUUID().toString(), sender,
                "CUSTOMER", "text", text, now-3000, null), "req", "conn", now-3000);
    }

    String say(String text) {
        incoming(text);
        poller.poll();
        return sql.queryForObject("select content from kf_message where role='BOT' order by id desc limit 1", String.class);
    }

    void tool(ObjectNode params) {
        if (calls == null) calls = JSON.createArrayNode();
        calls.addObject().put("type", "function").put("id", "call_" + calls.size()).putObject("function")
                .put("name", "plan_meeting").put("arguments", params.toString());
    }

    String plan() {
        tool(args);
        return say("约会");
    }

    String card() {
        String text = plan();
        assertThat(text).contains("**待确认的会议**");
        return text;
    }

    String status() {
        return sql.queryForObject("select status from kf_workflow order by id desc limit 1", String.class);
    }

    void fallback(String text) {
        int count = model.size();
        assertThat(say(text)).isEqualTo(answer);
        assertThat(model).hasSize(count+1);
        assertThat(creates).isEmpty();
    }

    @Test void M1_cardBeforeSend() {
        when(wx.sendReply(any(), any())).thenAnswer(i -> {
            assertThat(sql.queryForObject("select reply_id from kf_workflow", Long.class))
                    .isEqualTo(((ChatStore.Message)i.getArgument(1)).id);
            return null;
        });
        assertThat(card()).startsWith(answer).contains("主题：需求评审", "时间：2026-12-28 15:00 – 16:00（周一）",
                "参会人：王海明、张三", "张三这段时间已有安排").endsWith("回复“确认”创建会议；要修改请直接说。");
        assertThat(status()).isEqualTo("WAITING");
        assertThat(creates).isEmpty();
        assertThat(model).hasSize(2);
        assertThat(model.get(1).toString()).contains("确认卡会自动附");
    }

    @Test void M2_confirmWithoutModel() {
        card();
        assertThat(say("确认")).contains("需求评审", "15:00", "王海明、张三", "123456789", "https://meet.test/abc");
        assertThat(status()).isEqualTo("DONE");
        assertThat(model).hasSize(2);
        assertThat(sql.queryForObject("select count(*) from kf_model_call", Integer.class)).isEqualTo(2);
        assertThat(creates).hasSize(1);
        assertThat(creates.get(0).at("/timezone/timezone_id").asText()).isEqualTo("Asia/Shanghai");
        assertThat(creates.get(0).get("attendees").toString()).contains(USER, "zhang-id");
        say("确认");
        assertThat(creates).hasSize(1);
    }

    @Test void M3_replayAfterLeaseLoss() {
        card();
        expire = true;
        incoming("确认");
        poller.poll();
        assertThat(status()).isEqualTo("DONE");
        assertThat(store.pending(1)).hasSize(1);
        restart();
        poller.poll();
        assertThat(creates).hasSize(1);
        assertThat(sql.queryForObject("select content from kf_message where role='BOT' order by id desc limit 1", String.class))
                .contains("123456789");
        assertThat(model).hasSize(2);
    }

    @Test void M3_runningAfterCrash() {
        card();
        incoming("确认");
        sql.update("update kf_workflow set status='RUNNING',confirm_id=?", store.pending(1).get(0).id);
        restart();
        poller.poll();
        assertThat(status()).isEqualTo("UNKNOWN");
        assertThat(creates).isEmpty();
        assertThat(model).hasSize(2);
    }

    @Test void M4_timeout() {
        card();
        responses.add("timeout");
        assertThat(say("确认")).contains("结果不确定", "日历", "不要重复创建");
        assertThat(status()).isEqualTo("UNKNOWN");
        say("确认");
        assertThat(creates).hasSize(1);
    }

    @Test void M5_refreshOnce() {
        card();
        responses.add("{\"errcode\":853004}");
        assertThat(say("确认")).contains("123456789");
        assertThat(exchanges.get()).isEqualTo(2);
        assertThat(creates).hasSize(2);
        assertThat(status()).isEqualTo("DONE");
    }

    @Test void M6_authorizeAndConfirmAgain() {
        card();
        responses.add("{\"errcode\":850003,\"help_message\":\"授权\\\\nhttps://auth.test/\"}");
        assertThat(say("确认")).contains("授权\nhttps://auth.test/", "确认");
        assertThat(status()).isEqualTo("WAITING");
        assertThat(say("确认")).contains("123456789");
        assertThat(creates).hasSize(2);
        assertThat(model).hasSize(2);
    }

    @Test void M7_interveningReply() {
        card();
        say("别的问题");
        fallback("好的");
    }

    @Test void M8_sendFailure() {
        when(wx.sendReply(any(), any())).thenReturn("FAILED");
        card();
        fallback("确认");
    }

    @Test void M9_concurrentPollers() throws Exception {
        card();
        incoming("确认");
        ReplyPoller first = poller;
        restart();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (ReplyPoller p : Arrays.asList(first, poller))
                tasks.add(pool.submit(() -> { start.await(); p.poll(); return null; }));
            start.countDown();
            for (Future<?> task : tasks) task.get(5, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertThat(creates).hasSize(1);
        assertThat(status()).isEqualTo("DONE");
    }

    @Test void M10_removedFromAllowlist() {
        card();
        env.setProperty("bot.allowed-users", "other");
        restart();
        fallback("确认");
        assertThat(model.get(2).has("tools")).isFalse();
    }

    @Test void M11_disambiguate() {
        ambiguous = true;
        assertThat(plan()).isEqualTo(answer);
        assertThat(model.get(1).toString()).contains("研发", "开发", "市场", "销售").doesNotContain("zhang-id", "other-id", "hidden@");
        assertThat(sql.queryForObject("select count(*) from kf_workflow", Integer.class)).isZero();
        args.put("attendees", "张三|研发");
        card();
        say("确认");
        assertThat(creates.get(0).toString()).contains("zhang-id").doesNotContain("other-id");
    }

    @Test void M12_invalidInputs() {
        tool(args.deepCopy().put("begin", "2026-12-26 11:59"));
        tool(args.deepCopy().put("begin", "2027-02-29 15:00"));
        tool(args.deepCopy().put("minutes", 0));
        tool(args.deepCopy().put("minutes", 1441));
        say("约会");
        assertThat(model.get(1).toString()).contains("已过", "yyyy-MM-dd HH:mm", "1440");
        assertThat(sql.queryForObject("select count(*) from kf_workflow", Integer.class)).isZero();
        assertThat(exchanges.get()).isZero();
    }

    @Test void M13_oldQuote() {
        String old = card();
        args.put("begin", "2026-12-28 17:00");
        card();
        fallback("确认\n[引用] " + old);
    }

    @Test void M14_mixedBatch() {
        card();
        incoming("确认");
        fallback("还有几单？");
    }

    @Test void M15_groupSender() {
        sender = "g:4:room" + USER;
        card();
        sender = "g:4:roomother";
        fallback("确认");
    }

    @Test void M16_latestOnly() {
        card();
        args.put("subject", "修改后");
        assertThat(card()).contains("修改后");
        say("确认");
        say("确认");
        assertThat(creates).hasSize(1);
        assertThat(creates.get(0).path("subject").asText()).isEqualTo("修改后");
    }

    @Test void M17_noLeak(CapturedOutput logs) {
        args.put("description", "发到[邮箱1]");
        tool(args);
        assertThat(say("发到user@example.com")).contains("发到user@example.com");
        say("确认");
        String audit = sql.queryForObject("select masked_args from kf_tool_call", String.class);
        assertThat(audit).contains("[邮箱1]");
        assertThat(logs.getAll() + model + audit).doesNotContain("fake-secret", "fake-token", USER, "zhang-id",
                "hidden@example.com", "user@example.com");
    }

    @Test void M18_missingReplyId() {
        card();
        sql.update("update kf_workflow set reply_id=null");
        fallback("确认");
    }

    @ParameterizedTest
    @ValueSource(strings = {"wecom.bot-id", "wecom.bot-secret", "tools.wecom-cli"})
    void missingConfig(String property) {
        env.setProperty(property, " ");
        restart();
        say("约会");
        assertThat(model.get(0).path("tools").toString()).doesNotContain("plan_meeting");
    }

    @Test void M9_oneClaimUnderSameLease() throws Exception {
        card();
        incoming("确认");
        ChatStore.Conversation c = store.claim(1, now, now+60000);
        ChatStore.Meeting draft = store.meeting(1, null);
        long id = store.pending(1).get(0).id;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<Boolean> attempt = () -> {
            start.await(5, TimeUnit.SECONDS);
            return store.startMeeting(c, draft, id, clock);
        };
        try {
            Future<Boolean> first = pool.submit(attempt), second = pool.submit(attempt);
            assertThat(Arrays.asList(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
            assertThat(status()).isEqualTo("RUNNING");
        } finally { pool.shutdownNow(); }
    }

    @Test void M3_replayKeepsNewQuestionsPending() {
        card();
        expire = true;
        incoming("确认");
        poller.poll();
        incoming("明天有什么安排？");
        poller.poll();
        assertThat(store.pending(1)).hasSize(1);
        assertThat(store.pending(1).get(0).text).isEqualTo("明天有什么安排？");
        assertThat(creates).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"乱码", "{}", "{\"errcode\":0}", "{\"error\":{\"type\":\"network\",\"code\":\"TIMEOUT\"}}",
            "{\"meeting_id\":\"m\"} garbage", "{\"error\":{\"code\":\"INVALID_JSON\",\"message\":\"bad response\"}}"})
    void M4_unprovenErrors(String raw) {
        card();
        responses.add(raw);
        assertThat(say("确认")).contains("结果不确定");
        assertThat(status()).isEqualTo("UNKNOWN");
        assertThat(creates).hasSize(1);
    }

    @Test void M5_noThirdAttempt() {
        card();
        responses.add("{\"errcode\":853004}");
        responses.add("{\"errcode\":853004}");
        assertThat(say("确认")).contains("没有创建");
        assertThat(creates).hasSize(2);
        assertThat(status()).isEqualTo("FAILED");
    }

    @Test void M5_contextChangedDuringRefresh() {
        card();
        responses.add("{\"errcode\":853004}");
        onExchange = () -> sql.update("update kf_conversation set context_version=context_version+1");
        incoming("确认");
        poller.poll();
        assertThat(creates).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"errcode\":851008}", "{\"help_message\":\"授权\"}"})
    void M6_otherAuthorizationErrors(String response) {
        card();
        responses.add(response);
        assertThat(say("确认")).contains("授权", "确认");
        assertThat(status()).isEqualTo("WAITING");
        assertThat(say("确认")).contains("123456789");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"errcode\":-1}", "{\"errcode\":123,\"errmsg\":\"参数有误\"}", "{\"error\":{\"code\":\"UNKNOWN_COMMAND\"}}"})
    void explicitFailure(String response) {
        card();
        responses.add(response);
        assertThat(say("确认")).contains("没有创建");
        assertThat(status()).isEqualTo("FAILED");
    }

    @Test void M12_startPassedWhileWaiting() {
        args.put("begin", "2026-12-26 12:01");
        card();
        now += 61000;
        assertThat(say("确认")).contains("时间已过");
        assertThat(status()).isEqualTo("FAILED");
        assertThat(creates).isEmpty();
    }

    @Test void M12_limits() {
        tool(args.deepCopy().put("subject", String.join("", Collections.nCopies(86, "字"))));
        tool(args.deepCopy().put("location", String.join("", Collections.nCopies(43, "字"))));
        tool(args.deepCopy().put("description", String.join("", Collections.nCopies(501, "😀"))));
        say("约会");
        assertThat(model.get(1).toString()).contains("255 字节", "128 字节", "500 字");
        assertThat(exchanges.get()).isZero();
    }

    @Test void M13_currentQuoteAndConfirmationBatch() {
        String text = card();
        incoming("  Ok！  \n[引用] " + text);
        incoming(" 确认创建。 ");
        say("没问题");
        assertThat(creates).hasSize(1);
        assertThat(model).hasSize(2);
    }

    @Test void expiredCard() {
        card();
        now += 7200001;
        fallback("确定");
    }

    @Test void M16_multiplePlansAndLongReply() {
        tool(args.deepCopy().put("subject", "旧题"));
        tool(args.put("subject", "最终主题").put("location", "三楼").put("description", "带资料")
                .put("minutes", 1440).put("attendees", "仅自己"));
        answer = String.join("", Collections.nCopies(6000, "😀"));
        String text = say("准备会议");
        assertThat(text.getBytes(UTF_8).length).isLessThanOrEqualTo(20480);
        assertThat(text).contains("最终主题", "地点：三楼", "备注：带资料", "2026-12-29 15:00")
                .doesNotContain("旧题").endsWith("回复“确认”创建会议；要修改请直接说。");
        assertThat(sql.queryForObject("select count(*) from kf_workflow", Integer.class)).isEqualTo(1);
        assertThat(free.path("min_duration_minutes").asInt()).isEqualTo(1440);
        assertThat(free.path("limit").asInt()).isEqualTo(10);
        assertThat(free.path("userids").size()).isEqualTo(1);
        say("创建");
        assertThat(creates.get(0).toString()).contains("最终主题", "三楼", "带资料", "2026-12-29 15:00:00");
    }

    @Test void M16_invalidRevisionDoesNotSendEarlierDraft() {
        tool(args);
        tool(args.deepCopy().put("begin", "明天下午"));
        assertThat(say("调整时间")).doesNotContain("待确认");
        fallback("确认");
    }

    @Test void M11_matchedKeywordsAndAlias() {
        contacts = "{\"users\":[{\"name\":\"甲（A）\",\"userid\":\"a\",\"alias\":\"Abb\"}," +
                "{\"name\":\"乙\",\"userid\":\"b\",\"matched_keywords\":[\"模糊词\"]}]}";
        args.put("attendees", "aBB,模糊词、甲");
        assertThat(card()).contains("王海明、甲、乙");
        assertThat(free.path("userids").size()).isEqualTo(3);
    }

    @Test void M11_batchesAndCap() {
        directory = true;
        List<String> names = new ArrayList<>();
        for (int i = 1; i <= 49; i++) names.add("同事" + i);
        args.put("attendees", String.join("，", names));
        card();
        assertThat(searches).isEqualTo(5);
        assertThat(free.path("userids").size()).isEqualTo(50);
        args.put("attendees", String.join("，", names) + "、同事50");
        assertThat(plan()).isEqualTo(answer);
    }

    @Test void freeTimeFallbacks() {
        freeResponse = "{\"slots\":[]}";
        assertThat(card()).contains("有参会人这段时间已有安排").doesNotContain(USER);
        freeResponse = "invalid";
        assertThat(card()).contains("忙闲没有查到");
    }

    @Test void M16_malformedRevision() {
        tool(args);
        tool(args);
        ((ObjectNode) calls.get(1).get("function")).put("arguments", "{");
        assertThat(say("改时间")).doesNotContain("待确认");
        fallback("确认");
    }

    @Test void M17_errorEchoNotInHistory() {
        card();
        responses.add("{\"errcode\":123,\"errmsg\":\"错误：zhang-id private-uid hidden@example.com fake-token1 fake-secret\"}");
        say("确认");
        say("为什么失败？");
        assertThat(model.toString()).doesNotContain("zhang-id", USER, "hidden@example.com", "fake-token1", "fake-secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"errcode\":123}", "timeout", "{\"errcode\":851008}"})
    void M3_replayUnsuccessfulResult(String response) {
        card();
        responses.add(response);
        expire = true;
        incoming("确认");
        poller.poll();
        String result = sql.queryForObject("select result from kf_workflow", String.class);
        restart();
        poller.poll();
        assertThat(creates).hasSize(1);
        assertThat(model).hasSize(2);
        assertThat(sql.queryForObject("select content from kf_message where role='BOT' order by id desc limit 1", String.class))
                .isNotBlank().isEqualTo(result);
    }

    @Test void M18_unboundNewDraftBlocksOldSentCard() {
        card();
        sql.update("insert into kf_workflow(conversation_id,type,payload,card,status,created_at,updated_at) " +
                "select conversation_id,type,payload,card,status,created_at,updated_at from kf_workflow");
        fallback("确认");
    }

    @Test void R1_smallestFitAndParallelQueries() {
        directory = true;
        args.put("attendees", "甲、乙、甲");
        recommend("大", 20);
        recommend("1607", 4);
        recommend("中", 6);
        recommend("同容量", 4);
        parallel = new CountDownLatch(3);
        String line = "会议室：创新大厦A座 16F 1607（可坐 4 人）";
        assertThat(card()).contains(line).doesNotContain("private-room");
        assertThat(creates).isEmpty();
        assertThat(roomQueries).hasSize(1);
        assertThat(roomQueries.get(0)).isEqualTo(JSON.createObjectNode().put("min_capacity", 3).put("limit", 100)
                .put("begin_time", "2026-12-28 15:00:00").put("end_time", "2026-12-28 16:00:00"));
        assertThat(say("确认")).contains(line).doesNotContain("private-room");
        assertThat(creates.get(0).path("meeting_room_id").asText()).isEqualTo("private-room-1607");
        assertThat(creates.get(0).size()).isEqualTo(6);
        assertThat(creates.get(0).has("location")).isFalse();
        assertThat(model.toString()).doesNotContain("private-room");
    }

    @Test void R2_tooSmallOnlineOnly() {
        directory = true;
        args.put("attendees", "甲、乙、丙、丁、戊、己、庚、辛");
        recommend("小", 8);
        assertThat(card()).contains("会议室：没有可预订的（", "够大", "将只创建线上会议");
        assertThat(roomQueries.get(0).get("min_capacity").asInt()).isEqualTo(9);
        say("确认");
        assertThat(creates.get(0).has("meeting_room_id")).isFalse();
    }

    @Test void R3_noAccessibleBuilding() {
        buildingsError = "{\"error\":{\"code\":400087,\"message\":\"用户当前没有可以访问的会议室楼栋 (callid: xyz)\"}}";
        roomResponses.add(buildingsError);
        assertThat(card()).contains("会议室：没有可预订的（", "楼栋", "将只创建线上会议").doesNotContain("callid");
        say("确认");
        assertThat(creates.get(0).has("meeting_room_id")).isFalse();
    }

    @Test void R4_retryOnlyBuilding() {
        roomResponses.add("{\"error\":{\"code\":400084}}");
        recommend("1607", 5);
        assertThat(card()).contains("创新大厦A座 16F 1607");
        assertThat(roomQueries).hasSize(2);
        assertThat(roomQueries.get(0).has("building_name")).isFalse();
        assertThat(roomQueries.get(1).path("building_city").asText()).isEqualTo("深圳");
        assertThat(roomQueries.get(1).path("building_name").asText()).isEqualTo("创新大厦A座");
    }

    @Test void R5_chooseBuildingThenRetry() {
        building("广州", "南楼");
        roomResponses.add("{\"error\":{\"code\":400084}}");
        recommend("1607", 4);
        assertThat(plan()).isEqualTo(answer);
        assertThat(model.get(1).toString()).contains("深圳 创新大厦A座", "广州 南楼");
        assertThat(sql.queryForObject("select count(*) from kf_workflow", Integer.class)).isZero();
        args.put("building", "南楼");
        assertThat(card()).contains("南楼 16F 1607");
        assertThat(roomQueries.get(1).path("building_city").asText()).isEqualTo("广州");
        assertThat(roomQueries.get(1).path("building_name").asText()).isEqualTo("南楼");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not_found", "unavailable", "duplicate", "partial"})
    void R6_neverReplaceRequestedRoom(String scenario) {
        args.put("room", "1607");
        if ("duplicate".equals(scenario)) {
            target("1607", 6, "bookable");
            target("1607", 4, "bookable");
        } else if ("partial".equals(scenario)) target("1607A", 6, "bookable");
        else target("1607", 6, scenario);
        for (int i = 1; i <= 5; i++) recommend("备选" + i, 8);
        assertThat(plan()).isEqualTo(answer);
        assertThat(model.get(1).toString()).contains("备选1", "备选4", "16F", "8 人").doesNotContain("备选5", "private-room");
        assertThat(sql.queryForObject("select count(*) from kf_workflow", Integer.class)).isZero();
        assertThat(roomQueries.get(0).path("room_keyword").asText()).isEqualTo("1607");
    }

    @Test void R6_smallRequestedRoom() {
        args.put("room", "1607").put("location", "现场");
        target("1607", 1, "bookable");
        recommend("替代", 6);
        assertThat(card()).contains("1607", "只能坐 1 人", "地点：现场").doesNotContain("替代");
        assertThat(roomQueries.get(0).path("min_capacity").asInt()).isEqualTo(1);
        say("确认");
        assertThat(creates.get(0).path("location").asText()).isEqualTo("现场");
        assertThat(creates.get(0).path("meeting_room_id").asText()).isEqualTo("private-room-1607");
    }

    @Test void R7_skipAndSoloOverride() {
        args.put("room", "不需要");
        card();
        args.remove("room");
        args.put("attendees", "仅自己");
        card();
        assertThat(roomQueries).isEmpty();
        assertThat(buildingCalls.get()).isZero();
        args.put("room", "1607");
        target("1607", 6, "bookable");
        assertThat(card()).contains("1607");
    }

    @Test void R8_occupiedAtConfirmation() {
        recommend("1607", 6);
        card();
        responses.add("{\"error\":{\"code\":400088,\"message\":\"会议室已被占用 private-room-1607 (callid: abc)\"}}");
        assertThat(say("确认")).contains("没有创建", "换", "时间").doesNotContain("callid", "private-room");
        assertThat(status()).isEqualTo("FAILED");
        assertThat(creates).hasSize(1);
        assertThat(roomQueries).hasSize(1);
    }

    @Test void R9_lastDoneBuildingInSameConversation() {
        building("北京", "北楼");
        recommend("1607", 8);
        args.put("building", "北楼");
        card();
        say("确认");
        args.put("building", "创新大厦A座");
        card();
        args.remove("building");
        restart();
        assertThat(card()).contains("北楼");
        assertThat(roomQueries.get(2).path("building_city").asText()).isEqualTo("北京");
        assertThat(roomQueries.get(2).path("building_name").asText()).isEqualTo("北楼");
        sender = "s:other";
        card();
        assertThat(roomQueries.get(3).has("building_name")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"error\":{\"code\":40058,\"message\":\"参数错误 (callid: abc)\"}}",
            "{\"errcode\":40058,\"errmsg\":\"参数错误 (callid: abc)\"}"})
    void R8_businessRejection(String response) {
        card();
        responses.add(response);
        assertThat(say("确认")).contains("参数错误", "没有创建").doesNotContain("callid", "abc");
        assertThat(status()).isEqualTo("FAILED");
    }

    @Test void R8_nestedAuthorizationAndRefresh() {
        card();
        responses.add("{\"error\":{\"code\":850003,\"message\":\"请授权 (callid: abc)\",\"help_message\":\"https://auth.test/\"}}");
        assertThat(say("确认")).contains("https://auth.test/").doesNotContain("callid");
        assertThat(status()).isEqualTo("WAITING");
        responses.add("{\"error\":{\"code\":853004}}");
        assertThat(say("确认")).contains("123456789");
        assertThat(exchanges.get()).isEqualTo(2);
    }

    @Test void R8_unknownCliError() {
        card();
        responses.add("{\"error\":{\"code\":893123,\"message\":\"连接断开\"}}");
        assertThat(say("确认")).contains("结果不确定");
        assertThat(status()).isEqualTo("UNKNOWN");
        assertThat(creates).hasSize(1);
    }
}
