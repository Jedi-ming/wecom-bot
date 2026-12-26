package io.github.jediming.wecombot.chat;

import io.github.jediming.wecombot.kb.KbEntry;
import io.github.jediming.wecombot.kb.KnowledgeBase;
import io.github.jediming.wecombot.llm.*;
import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.wecom.CallbackController;
import io.github.jediming.wecombot.wecom.WecomGateway;
import io.github.jediming.wecombot.wecom.WecomGateway.Incoming;
import io.github.jediming.wecombot.wecom.WecomGateway.Page;
import me.chanjar.weixin.common.util.crypto.WxCryptUtil.EncryptContext;
import me.chanjar.weixin.cp.config.impl.WxCpDefaultConfigImpl;
import me.chanjar.weixin.cp.util.crypto.WxCpCryptUtil;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Scope;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.concurrent.*;
import java.util.*;
import java.util.function.Supplier;

import static java.util.Arrays.asList;
import static java.util.Collections.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringJUnitConfig(ChatTest.Fakes.class)
@ExtendWith(OutputCaptureExtension.class)
class ChatTest {
    static final String PATH = "/wecom/kf/callback";
    static final String EVENT = "<xml><Event>kf_msg_or_event</Event><Token>ticket</Token><OpenKfId>kf</OpenKfId></xml>";
    static final String FIRST_ID = "ae7be26cdaa742ca148068d5ac90eaca";
    static final String PRIVATE = "13800138000，11010519491231002X，4111 1111 1111 1111，test@mail.cn";

    @TestConfiguration
    static class Fakes {
        @Bean @Scope("prototype") FakeGateway gateway() { return new FakeGateway(); }
        @Bean @Scope("prototype") FakeLlm llm() { return new FakeLlm(); }
        @Bean KnowledgeBase knowledge() {
            return (query, limit) -> {
                outsideTransaction();
                assertMasked(query);
                return singletonList(new KbEntry(1, PRIVATE, PRIVATE));
            };
        }
    }

    static class TestClock extends Clock {
        long now = Instant.parse("2026-12-25T03:00:00Z").toEpochMilli();
        public ZoneId getZone() { return ZoneId.of("Asia/Shanghai"); }
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        public Instant instant() { return Instant.ofEpochMilli(now); }
    }

    static void outsideTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    static void assertMasked(String text) {
        if (text != null) assertThat(text).doesNotContain(PRIVATE.split("，"));
    }

    static class FakeGateway implements WecomGateway {
        final Queue<Supplier<Page>> pages = new ArrayDeque<>();
        final List<String> cursors = new ArrayList<>(), sent = new ArrayList<>(), ids = new ArrayList<>(),
                codes = new ArrayList<>(), tickets = new ArrayList<>();
        final List<Integer> transitions = new ArrayList<>();
        int state = 1;
        boolean transFails, stateFails;
        Runnable duringSend = () -> {}, duringState = () -> {};
        public Page sync(String account, String cursor, String token) {
            outsideTransaction();
            assertThat(account).isEqualTo("kf");
            cursors.add(cursor);
            tickets.add(token);
            return pages.remove().get();
        }
        public int state(String account, String user) {
            outsideTransaction();
            duringState.run();
            if (stateFails) throw new Rejected(60020, false);
            return state;
        }
        public String transfer(String account, String user, int target) {
            outsideTransaction();
            transitions.add(target);
            if (transFails) throw new Rejected(123, false);
            return "event-code";
        }
        public void send(String account, String user, String id, String text) {
            codes.add(null);
            record(id, text);
        }
        public void sendOnEvent(String code, String id, String text) {
            codes.add(code);
            record(id, text);
        }
        void record(String id, String text) {
            outsideTransaction();
            ids.add(id);
            sent.add(text);
            duringSend.run();
        }
    }

    static class FakeLlm implements LlmClient {
        List<String> questions, history;
        String summary, failure;
        int calls, summaries;
        Runnable duringReply = () -> {}, duringSummary = () -> {};
        LlmReply result;
        public LlmReply reply(String summary, List<Turn> turns, List<String> questions, List<KbEntry> kb)
                throws LlmException {
            outsideTransaction();
            calls++;
            this.summary = summary;
            this.questions = questions;
            history = new ArrayList<>();
            assertMasked(summary);
            turns.forEach(t -> { assertMasked(t.text); history.add(t.role + "/" + t.text); });
            questions.forEach(ChatTest::assertMasked);
            assertThat(kb).hasSize(1);
            assertMasked(kb.get(0).question);
            assertMasked(kb.get(0).answer);
            duringReply.run();
            if ("empty".equals(failure)) return new LlmReply(emptyList(), false, 0);
            if (failure != null) throw new LlmException(failure, null);
            return result != null ? result : new LlmReply(nCopies(questions.size(), "答复"), false, 10);
        }
        public LlmReply summarize(String old, List<Turn> turns) throws LlmException {
            outsideTransaction();
            summaries++;
            duringSummary.run();
            assertMasked(old);
            turns.forEach(t -> assertMasked(t.text));
            return new LlmReply(singletonList("摘要" + turns.get(0).text + "，" + PRIVATE), false, 7);
        }
    }

    final TestClock clock = new TestClock();
    final Queue<Runnable> async = new ArrayDeque<>();
    final FakeGateway wx;
    final FakeLlm llm;
    final KnowledgeBase kb;
    JdbcTemplate sql;
    ChatStore store;
    SyncService sync;
    ReplyPoller poller;
    WxCpCryptUtil crypto;
    MockMvc mvc;

    @Autowired
    ChatTest(FakeGateway wx, FakeLlm llm, KnowledgeBase kb) {
        this.wx = wx;
        this.llm = llm;
        this.kb = kb;
    }

    @BeforeEach
    void setup() {
        DriverManagerDataSource db = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        sql = new JdbcTemplate(db);
        store = new ChatStore(sql, new TransactionTemplate(new DataSourceTransactionManager(db)));
        sync = new SyncService(store, wx, clock, async::add);
        poller = restart();
        WxCpDefaultConfigImpl config = new WxCpDefaultConfigImpl();
        config.setCorpId("ww-test");
        config.setToken("test-token");
        config.setAesKey("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG");
        crypto = new WxCpCryptUtil(config);
        mvc = MockMvcBuilders.standaloneSetup(new CallbackController(crypto, sync)).build();
    }

    ReplyPoller restart() { return new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 30, 2000000); }
    Incoming question(String id, String text) { return message(id, "u", "CUSTOMER", "text", text, 0); }
    Incoming message(String id, String user, String role, String type, String text, long age) {
        return new Incoming(id, user, role, type, text, clock.now - age, null);
    }
    void page(String cursor, boolean more, Incoming... messages) {
        wx.pages.add(() -> new Page(cursor, more, asList(messages)));
    }
    void receive(Incoming... messages) {
        page("c" + wx.cursors.size(), false, messages);
        sync.sync("kf", "ticket");
    }
    void poll() { clock.now += 2500; poller.poll(); }
    String statusOf(String id) {
        return sql.queryForObject("select status from kf_message where msgid=?", String.class, id);
    }
    MockHttpServletRequestBuilder callback(EncryptContext e, String signature) {
        return post(PATH).param("msg_signature", signature).param("timestamp", e.getTimeStamp())
                .param("nonce", e.getNonce()).contentType("text/xml")
                .content("<xml><Encrypt><![CDATA[" + e.getEncrypt() + "]]></Encrypt></xml>");
    }

    @Test void A1_followUpIncludesPreviousRound() {
        receive(question("m1", "首问"));
        poll();
        receive(question("m2", "追问"));
        poll();
        assertThat(llm.history).containsExactly("CUSTOMER/首问", "BOT/答复");
        assertThat(llm.questions).containsExactly("追问");
    }

    @Test void A2_debounceAndQuoteEachQuestion() {
        receive(question("m1", "一二三四五六七八九十一二三四五六七八九😀尾"));
        clock.now += 2000;
        receive(question("m2", "第二问"));
        clock.now += 2499;
        poller.poll();
        assertThat(llm.calls).isZero();
        clock.now++;
        poller.poll();
        assertThat(llm.calls).isOne();
        assertThat(wx.sent).containsExactly("关于您问的「一二三四五六七八九十一二三四五六七八九😀」：答复\n关于您问的「第二问」：答复");
        assertThat(wx.ids).containsExactly("aaf2f89992379705dac844c0a2a1d45f");
        assertThat(sql.queryForObject("select reply_to_id from kf_message where role='BOT'", Long.class)).isEqualTo(2);
    }

    @Test void A3_threeCallbacksOneReply() throws Exception {
        EncryptContext e = crypto.encryptContext(EVENT);
        for (int i = 0; i < 3; i++) {
            page("page" + i, false, question("m1", "你好"));
            mvc.perform(callback(e, e.getSignature())).andExpect(status().isOk()).andExpect(content().string("success"));
        }
        assertThat(wx.cursors).isEmpty();
        while (!async.isEmpty()) async.remove().run();
        assertThat(wx.tickets).containsExactly("ticket", "ticket", "ticket");
        poll();
        poll();
        assertThat(wx.sent).containsExactly("答复");
        assertThat(llm.calls).isOne();
    }

    @Test void A4_restartBeforeAndAfterSend() {
        receive(question("m1", "咨询"));
        wx.duringSend = () -> {
            assertThat(statusOf(FIRST_ID)).isEqualTo("SENDING");
            throw new IllegalStateException("timeout");
        };
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENDING");
        wx.duringSend = () -> { throw new WecomGateway.Rejected(123, true); };
        clock.now += 30000;
        restart().poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
        assertThat(wx.ids).containsExactly(FIRST_ID, FIRST_ID);
        assertThat(wx.sent).containsExactly("答复", "答复");
        assertThat(llm.calls).isOne();
    }

    @Test void A5_sixthAndExpiredBlocked(CapturedOutput output) {
        receive(question("m1", "问题"));
        for (int i = 0; i < 5; i++) {
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,status,send_time,created_at) " +
                    "values(?,1,'BOT','text','SENT',?,?)", "sent" + i, clock.now + i, clock.now + i);
        }
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("FAILED");
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=SEND_LIMIT");
        receive(question("m2", "问题"));
        clock.now += Duration.ofHours(48).toMillis();
        poll();
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=EXPIRED");
        assertThat(wx.sent).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeout", "5xx", "empty"})
    void A6_modelFailuresTransfer(String failure) {
        llm.failure = failure;
        receive(question("m1", "问题"));
        poll();
        assertThat(wx.transitions).containsExactly(2);
        assertThat(wx.codes).containsExactly("event-code");
    }

    @Test void B7_kfHandoffFlagIncludesFailureButNotOrdinaryReplies() {
        receive(question("m1", "你好"));
        poll();
        receive(question("m2", "人工"));
        poll();
        wx.transFails = true;
        receive(question("m3", "投诉"));
        poll();
        assertThat(sql.queryForList("select handoff from kf_message where role='BOT' order by id", Integer.class))
                .containsExactly(0, 1, 1);
    }

    @Test void A7_failedTransferNeverClaimsSuccess(CapturedOutput output) {
        wx.transFails = true;
        receive(question("m1", "我要退款"));
        poll();
        assertThat(wx.sent).singleElement().asString().contains("请稍候留言").doesNotContain("已转接");
        assertThat(wx.codes).containsExactly((String) null);
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=123");
        assertThat(llm.calls).isZero();
    }

    @Test void A8_silentInQueueAndHumanSession() {
        for (int state : new int[]{2, 3}) {
            wx.state = state;
            receive(question("q" + state, "客户"));
            poll();
            assertThat(statusOf("q" + state)).isEqualTo("SKIPPED");
        }
        assertThat(wx.sent).isEmpty();
        wx.state = 1;
        receive(message("h", "u", "HUMAN", "text", "人工回复", 0), question("q4", "后续"));
        poll();
        assertThat(llm.history).contains("HUMAN/人工回复");
    }

    @Test void A9_badSignaturesForbidden() throws Exception {
        EncryptContext e = crypto.encryptContext(EVENT);
        mvc.perform(callback(e, "wrong")).andExpect(status().isForbidden());
        mvc.perform(get(PATH).param("msg_signature", "bad").param("timestamp", "1").param("nonce", "n")
                .param("echostr", e.getEncrypt())).andExpect(status().isForbidden());
        assertThat(async).isEmpty();
    }

    @Test void A10_contextAndSummaryAreIsolated() {
        for (String user : asList("甲", "乙")) {
            List<Incoming> batch = new ArrayList<>();
            for (int i = 0; i < 41; i++) batch.add(message(user + i, user, "HUMAN", "text", user + i, 0));
            batch.add(message(user + "q", user, "CUSTOMER", "text", "追问", 0));
            poller.contextChars = 100;
            receive(batch.toArray(new Incoming[0]));
            poll();
            assertThat(llm.summary).startsWith("摘要" + user + "0").doesNotContain(user.equals("甲") ? "乙" : "甲");
            assertThat(llm.history).hasSize(16).allMatch(t -> t.startsWith("HUMAN/" + user));
            assertThat(llm.history.get(0)).isEqualTo("HUMAN/" + user + "25");
        }
    }

    @Test void A11_redactsQuestionsHistoryKnowledgeAndSummary() {
        List<Incoming> batch = new ArrayList<>();
        for (int i = 0; i < 41; i++) batch.add(message("h" + i, "u", "HUMAN", "text", PRIVATE, 0));
        batch.add(question("m1", PRIVATE));
        poller.contextChars = 200;
        receive(batch.toArray(new Incoming[0]));
        poll();
        assertThat(llm.summaries).isOne();
        assertThat(llm.questions).containsExactly("[号码]，[号码]，[号码]，[邮箱]");
    }

    @Test void A12_resumeAfterFailureAndContinueEmptyPage() {
        page("one", true, question("m1", "第一问"));
        page("two", true);
        wx.pages.add(() -> { throw new IllegalStateException(); });
        sync.sync("kf", "ticket");
        assertThat(sql.queryForObject("select cursor_value from kf_cursor", String.class)).isEqualTo("two");
        page("end", false, question("m1", "第一问"), question("m2", "第二问"));
        sync.compensate();
        while (!async.isEmpty()) async.remove().run();
        assertThat(wx.cursors).containsExactly(null, "one", "two", "two");
        poll();
        assertThat(llm.questions).containsExactly("第一问", "第二问");
    }

    @Test void A13_firstSyncSkipsHistoryOnEveryPage() {
        page("one", true, message("old", "u", "CUSTOMER", "text", "旧", 600001));
        receive(message("old2", "u", "CUSTOMER", "text", "旧", 610000));
        poll();
        assertThat(wx.sent).isEmpty();
        assertThat(statusOf("old")).isEqualTo("SKIPPED");
        assertThat(statusOf("old2")).isEqualTo("SKIPPED");
        receive(message("later", "u", "CUSTOMER", "text", "补偿", 610000));
        poll();
        assertThat(wx.sent).hasSize(1);
    }

    @Test void A14_imagesAndVoicePromptForText() {
        receive(message("p", "u", "CUSTOMER", "image", null, 0),
                message("v", "u", "CUSTOMER", "voice", null, 0));
        poll();
        assertThat(wx.sent).singleElement().asString().contains("文字", "人工");
        assertThat(llm.calls).isZero();
    }

    @Test void A15_recallBeforeSamePageAndAfterReply() {
        receive(question("a", "早期问题"));
        poll();
        receive(recall("a"), recall("b"), question("b", "同页"), question("c", "先到"), recall("c"), recall("d"));
        receive(question("d", "跨页"), question("e", "继续问"));
        poll();
        assertThat(llm.questions).containsExactly("继续问");
        assertThat(llm.history).noneMatch(t -> t.startsWith("CUSTOMER/"));
        assertThat(sql.queryForObject("select count(*) from kf_message where status='RECALLED' and content is null",
                Integer.class)).isEqualTo(4);
    }

    Incoming recall(String id) { return message(id, "u", "CUSTOMER", "recall", null, 0); }

    @Test void A16_hourlyAndGlobalBudgetTransferWithoutModel() {
        poller = new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 1, 100);
        receive(question("m1", "咨询"));
        poll();
        receive(question("m2", "追问"));
        poll();
        poller = new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 30, 10);
        receive(message("other", "v", "CUSTOMER", "text", "新客户", 0));
        poll();
        assertThat(llm.calls).isOne();
        assertThat(wx.transitions).containsExactly(2, 2);
    }
    @Test void A9_verifiesEchoAndIgnoresOtherEvents() throws Exception {
        EncryptContext echo = crypto.encryptContext("echo-验证");
        mvc.perform(get(PATH).param("msg_signature", echo.getSignature()).param("timestamp", echo.getTimeStamp())
                .param("nonce", echo.getNonce()).param("echostr", echo.getEncrypt()))
                .andExpect(status().isOk()).andExpect(content().string("echo-验证"));
        EncryptContext e = crypto.encryptContext("<xml><Event>other</Event></xml>");
        mvc.perform(callback(e, e.getSignature())).andExpect(status().isOk()).andExpect(content().string("success"));
        assertThat(async).isEmpty();
    }

    @Test void A9_missingParamsInvalidXmlAndDoctypeNeverSync() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().is4xxClientError());
        mvc.perform(post(PATH)).andExpect(status().is4xxClientError());
        EncryptContext e = crypto.encryptContext(EVENT);
        mvc.perform(callback(e, e.getSignature()).content("<xml>")).andExpect(status().is4xxClientError());
        mvc.perform(callback(e, e.getSignature()).content("<!DOCTYPE xml><xml><Encrypt>" + e.getEncrypt()
                + "</Encrypt></xml>")).andExpect(status().is4xxClientError());
        mvc.perform(callback(e, e.getSignature()).param("nonce", "n").param("timestamp", "bad")
                .content("<xml/>")).andExpect(status().is4xxClientError());
        for (String broken : asList("<xml>", "<!DOCTYPE xml>" + EVENT, "<xml><Event>kf_msg_or_event</Event></xml>")) {
            EncryptContext encrypted = crypto.encryptContext(broken);
            mvc.perform(callback(encrypted, encrypted.getSignature())).andExpect(status().is4xxClientError());
        }
        assertThat(async).isEmpty();
    }

    @Test void A2_pendingDuringReplySurvivesAndSeesPreviousBot() {
        receive(question("m1", "第一问"));
        llm.duringReply = () -> {
            receive(question("m2", "第二问"));
            clock.now += 3000;
            restart().poll();
        };
        poll();
        assertThat(llm.calls).isOne();
        assertThat(statusOf("m2")).isEqualTo("PENDING");
        llm.duringReply = () -> {};
        poll();
        assertThat(llm.questions).containsExactly("第二问");
        assertThat(llm.history).containsExactly("CUSTOMER/第一问", "BOT/答复");
    }

    @Test void A3_expiredOwnerCannotReleaseAnotherLease() {
        receive(question("m1", "问题"));
        ChatStore.Conversation first = store.claim(1, clock.now, clock.now + 1000);
        assertThat(store.claim(1, clock.now, clock.now + 2000)).isNull();
        clock.now += 1000;
        ChatStore.Conversation second = store.claim(1, clock.now, clock.now + 20000);
        store.release(first, 0);
        poll();
        assertThat(wx.sent).isEmpty();
        store.release(second, 0);
        poll();
        assertThat(wx.sent).hasSize(1);
    }

    @Test void A4_restartWithCommittedOutboxBeforeFirstSend() {
        receive(question("m1", "问题"));
        ChatStore.Conversation owner = store.claim(1, clock.now, clock.now + 1000);
        store.enqueue(owner, store.pending(1), FIRST_ID, "已保存", null, null, 1, clock.now);
        clock.now += 1001;
        restart().poll();
        assertThat(llm.calls).isZero();
        assertThat(wx.ids).containsExactly(FIRST_ID);
        assertThat(wx.sent).containsExactly("已保存");
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
    }

    @Test void A4_threeUnknownRetriesThenAlert(CapturedOutput output) {
        wx.duringSend = () -> { throw new IllegalStateException("hidden-content"); };
        receive(question("m1", "问题"));
        poll();
        for (int i = 0; i < 3; i++) {
            assertThat(statusOf(FIRST_ID)).isEqualTo("SENDING");
            restart().poll();
            assertThat(wx.ids).hasSize(i + 1);
            clock.now += 30000;
            restart().poll();
        }
        restart().poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("FAILED");
        assertThat(wx.ids).containsExactlyElementsOf(nCopies(4, FIRST_ID));
        assertThat(llm.calls).isOne();
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=RETRY_LIMIT").doesNotContain("hidden-content");
    }

    @Test void A4_explicitErrorNoRetryOrFailedHistory(CapturedOutput output) {
        wx.duringSend = () -> { throw new WecomGateway.Rejected(456, false); };
        receive(question("m1", "问题"));
        poll();
        poll();
        assertThat(wx.ids).containsExactly(FIRST_ID);
        assertThat(statusOf(FIRST_ID)).isEqualTo("FAILED");
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=456");
        receive(question("m2", "追问"));
        poll();
        assertThat(llm.history).containsExactly("CUSTOMER/问题");
    }

    @Test void A4_sendFailureEventWinsOverSuccess(CapturedOutput output) {
        receive(question("m1", "问题"));
        wx.duringSend = () -> receive(new Incoming(FIRST_ID, "u", "BOT", "msg_send_fail", null, clock.now, 10));
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("FAILED");
        assertThat(output.getAll()).contains("[ALERT] conversation=1 code=msg_send_fail_10");
        assertThat(statusOf("m1")).isEqualTo("DONE");
    }

    @Test void A4_eventRetryUsesOriginalCode() {
        receive(question("m1", "人工"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        wx.duringSend = () -> {};
        clock.now += 30000;
        restart().poll();
        assertThat(wx.transitions).containsExactly(2);
        assertThat(wx.codes).containsExactly("event-code", "event-code");
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
    }

    @Test void A5_completeUtf8CharactersOnly() {
        String prefix = String.join("", nCopies(682, "中"));
        llm.result = new LlmReply(singletonList(prefix + "😀后"), false, 10);
        receive(question("m1", "问题"));
        poll();
        assertThat(wx.sent).containsExactly(prefix);
        assertThat(sql.queryForObject("select content from kf_message where msgid=?", String.class, FIRST_ID))
                .isEqualTo(prefix);
    }

    @Test void A6_handoffAndBlankAnswer() {
        for (boolean requested : new boolean[]{true, false}) {
            llm.result = new LlmReply(singletonList(requested ? "内容" : "   "), requested, 2);
            receive(question(String.valueOf(requested), "问题"));
            poll();
        }
        assertThat(wx.transitions).containsExactly(2, 2);
        assertThat(wx.codes).containsExactly("event-code", "event-code");
    }

    @Test void A8_activationFailureDoesNotBlockReply() {
        wx.state = 0;
        wx.transFails = true;
        receive(question("m1", "问题"));
        poll();
        assertThat(wx.transitions).containsExactly(1);
        assertThat(wx.sent).containsExactly("答复");
    }

    @Test void A12_invalidSecondRowRollsBackPageAndCursor() {
        receive(question("first", "已处理页"));
        receive(question("m1", "正常记录"), question(String.join("", nCopies(80, "x")), "过长主键"));
        assertThat(sql.queryForList("select msgid from kf_message", String.class)).containsExactly("first");
        assertThat(store.cursor("kf").value).isEqualTo("c0");
    }

    @Test void A13_firstCutoffSurvivesInterruptedSync() {
        page("one", true);
        wx.pages.add(() -> { throw new IllegalStateException(); });
        sync.sync("kf", null);
        clock.now += 10000;
        receive(message("old", "u", "CUSTOMER", "text", "旧", 610001),
                message("edge", "u", "CUSTOMER", "text", "边界", 610000));
        poll();
        assertThat(llm.questions).containsExactly("边界");
    }

    @Test void A15_recallDuringReplyLeavesOtherQuestionsPending() {
        receive(question("m1", "保留"), question("m2", "撤回"));
        llm.duringReply = () -> receive(recall("m2"));
        poll();
        assertThat(statusOf("m1")).isEqualTo("PENDING");
        assertThat(statusOf("m2")).isEqualTo("RECALLED");
        assertThat(wx.sent).isEmpty();
        llm.duringReply = () -> {};
        poll();
        assertThat(llm.questions).containsExactly("保留");
    }

    @Test void A10_fullHistoryIsSentWhileItFits() {
        List<Incoming> batch = new ArrayList<>();
        for (int i = 0; i < 300; i++) batch.add(message("h" + i, "u", "HUMAN", "text", String.join("", nCopies(2000, "字")), 0));
        batch.add(question("m1", "追问"));
        receive(batch.toArray(new Incoming[0]));
        poll();
        assertThat(llm.history).hasSize(300);
        assertThat(llm.summaries).isZero();
    }

    @Test void A10_oversizedLastTurnIsKeptAndBacklogIsSummarizedInParts() {
        poller.contextChars = 100;
        String big = String.join("", nCopies(90, "字"));
        receive(message("h1", "u", "HUMAN", "text", big, 0), message("h2", "u", "HUMAN", "text", big, 0),
                message("h3", "u", "HUMAN", "text", big, 0), question("m1", "追问"));
        poll();
        assertThat(llm.history).containsExactly("HUMAN/" + big);
        assertThat(sql.queryForObject("select summary_upto_id from kf_conversation", Integer.class)).isOne();
    }

    void longHistory() {
        poller.contextChars = 100;
        List<Incoming> batch = new ArrayList<>();
        for (int i = 0; i < 41; i++) batch.add(question("old" + i, "历史" + i));
        receive(batch.toArray(new Incoming[0]));
        sql.update("update kf_message set status='DONE'");
        receive(question("m1", "问题"));
    }

    @Test void A15_recallDuringSummaryCannotRestoreOldText() {
        longHistory();
        llm.duringSummary = () -> receive(recall("old0"));
        poll();
        llm.duringSummary = () -> {};
        poll();
        assertThat(llm.summary).doesNotContain("历史0");
        assertThat(wx.sent).hasSize(1);
    }

    @Test void A10_summaryFailureKeepsRecentHistoryAndAnswers() {
        longHistory();
        llm.duringSummary = () -> { throw new IllegalStateException(); };
        poll();
        assertThat(llm.history).hasSize(12);
        assertThat(wx.sent).containsExactly("答复");
    }

    @Test void A16_lastAvailableCallIsForAnswer() {
        longHistory();
        poller = new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 1, 100);
        poller.contextChars = 100;
        poll();
        assertThat(llm.calls).isOne();
        assertThat(llm.summaries).isZero();
        assertThat(wx.sent).containsExactly("答复");
    }

    @Test void A16_hourlyAndLocalMidnightReset() {
        clock.now = Instant.parse("2026-12-25T14:50:00Z").toEpochMilli();
        poller = new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 1, 10);
        receive(question("m1", "问题"));
        poll();
        clock.now += Duration.ofMinutes(61).toMillis();
        receive(question("m2", "当天预算用完"));
        poll();
        assertThat(llm.calls).isOne();
        clock.now += Duration.ofMinutes(10).toMillis();
        receive(question("m3", "预算重置"));
        poll();
        assertThat(llm.calls).isEqualTo(2);
    }
    @Test void A15_recalledQuestionCannotReenterViaBotQuote() {
        receive(question("m1", "需要撤回的问题"), question("m2", "保留问题"));
        poll();
        receive(recall("m1"), question("m3", "继续"));
        poll();
        assertThat(llm.history).noneMatch(t -> t.contains("需要撤回的问题"));
        assertThat(llm.history).anyMatch(t -> t.startsWith("BOT/") && t.contains("答复"));
    }

    @Test void A5_lateArrivalUsesSendTimeForWindow() {
        receive(question("first", "建游标"));
        poll();
        clock.now += Duration.ofHours(50).toMillis();
        for (int i = 0; i < 5; i++) {
            sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,status,send_time,created_at) " +
                    "values(?,1,'BOT','text','SENT',?,?)", "s" + i, clock.now - 1000, clock.now - 1000);
        }
        receive(message("m1", "u", "CUSTOMER", "text", "延迟同步", 3000));
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("FAILED");
        assertThat(wx.sent).hasSize(1);
    }

    @Test void A10_customersAreDispatchedIndependently() {
        receive(message("m1", "u", "CUSTOMER", "text", "问题", 0), message("m2", "v", "CUSTOMER", "text", "问题", 0));
        List<Runnable> jobs = new ArrayList<>();
        poller = new ReplyPoller(store, wx, llm, kb, clock, jobs::add, 30, 2000000);
        poll();
        poll();
        assertThat(jobs).hasSize(2);
        jobs.get(1).run();
        assertThat(statusOf("m1")).isEqualTo("PENDING");
        assertThat(statusOf("m2")).isEqualTo("DONE");
    }

    @Test void A6_platformFailureBacksOffThenRecovers(CapturedOutput output) {
        receive(question("m1", "问题"));
        wx.stateFails = true;
        poll();
        wx.stateFails = false;
        poll();
        assertThat(wx.sent).isEmpty();
        assertThat(output.getAll()).contains("[ALERT] conversation=1");
        clock.now += 30000;
        poll();
        assertThat(wx.sent).containsExactly("答复");
    }

    @Test void A16_summaryTokensCountTowardBudget() {
        longHistory();
        poll();
        assertThat(sql.queryForObject("select sum(tokens) from kf_model_call", Integer.class)).isEqualTo(17);
    }

    @Test void R01_A15_A4_recalledOutboxRequeuesSurvivorWithNewStableId() {
        receive(question("m1", "撤回原文"), question("m2", "保留"));
        ChatStore.Conversation owner = store.claim(1, clock.now, clock.now + 1000);
        String old = "aaf2f89992379705dac844c0a2a1d45f";
        store.enqueue(owner, store.pending(1), old, "引用撤回原文", null, null, 10, clock.now);
        receive(recall("m1"));
        clock.now += 1001;
        restart().poll();
        assertThat(wx.sent).isEmpty();
        assertThat(statusOf(old)).isEqualTo("CANCELLED");
        assertThat(statusOf("m1")).isEqualTo("RECALLED");
        assertThat(statusOf("m2")).isEqualTo("PENDING");

        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        assertThat(llm.questions).containsExactly("保留");
        assertThat(wx.ids).hasSize(1).doesNotContain(old);
        String replacement = wx.ids.get(0);
        wx.duringSend = () -> {};
        clock.now += 30000;
        restart().poll();
        assertThat(wx.ids).containsExactly(replacement, replacement);
        assertThat(statusOf(replacement)).isEqualTo("SENT");
        assertThat(llm.calls).isOne();
    }

    @Test void R02_A8_takeoverDuringModelCancelsFirstSend() {
        receive(question("m1", "咨询"));
        llm.duringReply = () -> wx.state = 3;
        poll();
        assertThat(wx.sent).isEmpty();
        assertThat(statusOf(FIRST_ID)).isEqualTo("CANCELLED");
        assertThat(statusOf("m1")).isEqualTo("DONE");
    }

    @Test void R02_A8_takeoverBeforeRetryCancelsOrdinaryMessage() {
        receive(question("m1", "咨询"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        wx.state = 2;
        clock.now += 30000;
        restart().poll();
        assertThat(wx.ids).containsExactly(FIRST_ID);
        assertThat(statusOf(FIRST_ID)).isEqualTo("CANCELLED");
        assertThat(statusOf("m1")).isEqualTo("DONE");
    }

    @Test void R03_A1_A4_oldFailureCannotOverwriteNewOwner() {
        receive(question("m1", "咨询"));
        wx.duringSend = () -> {
            clock.now += 600001;
            assertThat(store.claim(1, clock.now, clock.now + 1000)).isNotNull();
            throw new WecomGateway.Rejected(123, true);
        };
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENDING");
        wx.duringSend = () -> {};
        clock.now += 1001;
        restart().poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
        receive(question("m2", "追问"));
        poll();
        assertThat(llm.history).contains("BOT/答复");
    }

    @Test void R04_A16_crossAccountReservationsSerialize() throws Exception {
        receive(question("m1", "咨询"));
        sql.update("insert into kf_conversation(open_kfid,external_userid) values('kf2','u')");
        ChatStore.Conversation a = store.claim(1, clock.now, clock.now + 600000);
        ChatStore.Conversation b = store.claim(2, clock.now, clock.now + 600000);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(sql.getDataSource()));
        ChatStore other = new ChatStore(sql, tx);
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Long> concurrent = tx.execute(status -> {
            assertThat(store.reserveCall(a, clock.now, 0, 1, 2000000)).isNotNull();
            CompletableFuture<Long> second = CompletableFuture.supplyAsync(() -> {
                started.countDown();
                return other.reserveCall(b, clock.now, 0, 1, 2000000);
            });
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            assertThatThrownBy(() -> second.get(300, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            return second;
        });
        assertThat(concurrent.get(3, TimeUnit.SECONDS)).isNull();
    }

    @Test void R04_A16_unknownUsageKeepsDailyReservation() {
        receive(question("m1", "咨询"));
        llm.failure = "timeout";
        poll();
        assertThat(sql.queryForObject("select tokens from kf_model_call", Integer.class)).isGreaterThan(2048);
        receive(message("m2", "v", "CUSTOMER", "text", "另一客户", 0));
        poller = new ReplyPoller(store, wx, llm, kb, clock, Runnable::run, 30, 2048);
        poll();
        assertThat(llm.calls).isOne();
        assertThat(wx.transitions).containsExactly(2, 2);
    }

    @Test void R05_A16_invalidReplySettlesReportedUsage() {
        DeepSeekClient client = new DeepSeekClient("http://localhost", "test", "test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(
                (RestTemplate) ReflectionTestUtils.getField(client, "restTemplate")).build();
        server.expect(requestTo("http://localhost/chat/completions")).andRespond(
                withSuccess("{\"usage\":{\"total_tokens\":10},\"choices\":[{\"finish_reason\":\"stop\","
                        + "\"message\":{\"content\":\"{}\"}}]}", MediaType.APPLICATION_JSON));
        poller = new ReplyPoller(store, wx, client, kb, clock, Runnable::run, 30, 10);
        receive(question("m1", "问题"));
        poll();
        server.verify();
        assertThat(sql.queryForObject("select tokens from kf_model_call", Integer.class)).isEqualTo(10);
        receive(message("m2", "v", "CUSTOMER", "text", "另一客户", 0));
        poll();
        assertThat(wx.transitions).containsExactly(2, 2);
    }

    @Test void R06_A12_A13_firstTimeoutCompensatesFromOriginalCutoff() throws Exception {
        Incoming edge = message("m1", "u", "CUSTOMER", "text", "边界", 600000);
        EncryptContext e = crypto.encryptContext(EVENT);
        mvc.perform(callback(e, e.getSignature())).andExpect(status().isOk()).andExpect(content().string("success"));
        assertThat(store.accounts()).containsExactly("kf");
        assertThat(store.cursor("kf").value).isEmpty();
        assertThat(store.cursor("kf").cutoff).isEqualTo(clock.now - 600000);
        wx.pages.add(() -> { throw new IllegalStateException(); });
        async.remove().run();
        clock.now += 900000;
        page("ok", false, edge);
        sync.compensate();
        async.remove().run();
        assertThat(wx.cursors).containsExactly(null, null);
        assertThat(statusOf("m1")).isEqualTo("PENDING");
    }

    @Test void R06_A12_registrationFailureReturns500() throws Exception {
        sql.execute("drop table kf_cursor");
        EncryptContext e = crypto.encryptContext(EVENT);
        mvc.perform(callback(e, e.getSignature())).andExpect(status().isInternalServerError());
        assertThat(async).isEmpty();
    }

    @Test void R07_A2_queuedTimeDoesNotConsumeLease() {
        receive(question("m1", "一"), question("m2", "二"));
        poller = new ReplyPoller(store, wx, llm, kb, clock, async::add, 30, 2000000);
        poll();
        clock.now += 599000;
        poller.poll();
        assertThat(async).hasSize(1);
        llm.duringReply = () -> {
            llm.duringReply = () -> {};
            clock.now += 2000;
            restart().poll();
        };
        async.remove().run();
        assertThat(llm.calls).isOne();
        assertThat(wx.sent).hasSize(1);
    }

    @Test void R08_A12_latePageRollsBackAndResumesAtWinningCursor() {
        page("c1", false);
        sync.sync("kf", null);
        wx.pages.add(() -> {
            page("c3", true, question("winner", "保留"));
            wx.pages.add(() -> { throw new IllegalStateException(); });
            new SyncService(store, wx, clock, Runnable::run).sync("kf", null);
            page("c4", false, question("latest", "继续"));
            return new Page("c2", false, singletonList(question("stale", "冲突页")));
        });
        sync.sync("kf", null);
        assertThat(wx.cursors).containsExactly(null, "c1", "c1", "c3", "c3");
        assertThat(store.cursor("kf").value).isEqualTo("c4");
        assertThat(sql.queryForList("select msgid from kf_message", String.class))
                .containsExactlyInAnyOrder("winner", "latest");
    }

    @Test void R10_A2_longFirstAnswerLeavesRoomForSecond() {
        receive(question("m1", "一"), question("m2", "二"));
        llm.result = new LlmReply(asList(String.join("", nCopies(680, "中")), "😀短答"), false, 10);
        poll();
        assertThat(wx.sent).hasSize(1);
        String body = wx.sent.get(0);
        assertThat(body.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(2048);
        assertThat(body).startsWith("关于您问的「一」：中").endsWith("\n关于您问的「二」：😀短答").doesNotContain("�");
        assertThat(sql.queryForObject("select answer_text from kf_message where role='BOT'", String.class))
                .isEqualTo(body.replace("关于您问的「一」：", "").replace("关于您问的「二」：", ""));
    }

    @Test void R10_A2_tooManyQuestionsTransferInsteadOfDropping() {
        Incoming[] batch = new Incoming[80];
        for (int i = 0; i < batch.length; i++) batch[i] = question("q" + i, "问");
        receive(batch);
        poll();
        assertThat(wx.transitions).containsExactly(2);
        assertThat(wx.codes).containsExactly("event-code");
    }

    @Test void R11_A4_expiredRetryCannotSpendAttemptOrSend() {
        receive(question("m1", "咨询"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        clock.now += 30000;
        wx.duringState = () -> clock.now += 600001;
        restart().poll();
        assertThat(wx.ids).containsExactly(FIRST_ID);
        assertThat(sql.queryForObject("select retry_count from kf_message where role='BOT'", Integer.class)).isZero();
        wx.duringState = () -> {};
        wx.duringSend = () -> {};
        restart().poll();
        assertThat(wx.ids).containsExactly(FIRST_ID, FIRST_ID);
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
    }

    @Test void R01_A15_recallDuringFinalStateCheckCancelsFirstSend() {
        receive(question("m1", "撤回"), question("m2", "留下"));
        llm.duringReply = () -> wx.duringState = () -> receive(recall("m1"));
        poll();
        assertThat(wx.sent).isEmpty();
        assertThat(statusOf("m1")).isEqualTo("RECALLED");
        assertThat(statusOf("m2")).isEqualTo("PENDING");
        assertThat(sql.queryForObject("select status from kf_message where role='BOT'", String.class))
                .isEqualTo("CANCELLED");
    }

    @Test void R01_A15_allRecalledOutboxCancelsEvenWithNoSendWindow() {
        receive(question("m1", "撤回"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        receive(recall("m1"));
        clock.now += 30000;
        restart().poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("CANCELLED");
        assertThat(wx.ids).containsExactly(FIRST_ID);
        assertThat(store.pending(1)).isEmpty();
    }

    @Test void R02_A8_eventRetryDoesNotQueryServiceState() {
        receive(question("m1", "人工"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        wx.stateFails = true;
        wx.duringSend = () -> {};
        clock.now += 30000;
        restart().poll();
        assertThat(wx.codes).containsExactly("event-code", "event-code");
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
    }

    @Test void R03_A4_expiredWithoutSuccessorCannotCommitSuccess() {
        receive(question("m1", "问题"));
        wx.duringSend = () -> clock.now += 600000;
        poll();
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENDING");
        wx.duringSend = () -> {};
        restart().poll();
        assertThat(wx.ids).containsExactly(FIRST_ID, FIRST_ID);
        assertThat(statusOf(FIRST_ID)).isEqualTo("SENT");
    }

    @Test void R03_A4_leaseLostDuringFaqStopsBeforeModelRequest() {
        receive(question("m1", "问题"));
        poller = new ReplyPoller(store, wx, llm, (query, limit) -> {
            sql.update("update kf_conversation set locked_until=locked_until+1 where id=1");
            return kb.search(query, limit);
        }, clock, Runnable::run, 30, 2000000);
        poll();
        assertThat(llm.calls).isZero();
        assertThat(statusOf("m1")).isEqualTo("PENDING");
        assertThat(wx.sent).isEmpty();
    }

    @Test void R03_A4_expiredStateLookupStopsBeforeSummary() {
        longHistory();
        wx.duringState = () -> clock.now += 600000;
        poll();
        assertThat(llm.summaries).isZero();
        assertThat(llm.calls).isZero();
        assertThat(statusOf("m1")).isEqualTo("PENDING");
    }

    @Test void R04_A16_schemaRepeatsAndInflightBudgetBlocksAnotherUser() {
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(sql.getDataSource());
        assertThat(sql.queryForObject("select count(*) from kf_quota_lock", Integer.class)).isOne();
        receive(question("m1", "咨询"), message("m2", "v", "CUSTOMER", "text", "问题", 0));
        ChatStore.Conversation a = store.claim(1, clock.now, clock.now + 600000);
        ChatStore.Conversation b = store.claim(2, clock.now, clock.now + 600000);
        Long first = store.reserveCall(a, clock.now, 0, 30, 4096);
        assertThat(first).isNotNull();
        assertThat(store.reserveCall(b, clock.now, 0, 30, 4096)).isNull();
        store.recordTokens(a.id, first, 10);
        assertThat(store.reserveCall(b, clock.now, 0, 30, 4096)).isNotNull();
    }

    @Test void R05_A16_invalidSummarySettlesAndAnswerWithoutUsageKeepsReservation() {
        longHistory();
        DeepSeekClient client = new DeepSeekClient("http://localhost", "test", "test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(
                (RestTemplate) ReflectionTestUtils.getField(client, "restTemplate")).build();
        server.expect(requestTo("http://localhost/chat/completions")).andRespond(withSuccess(
                "{\"usage\":{\"total_tokens\":7},\"choices\":[{\"finish_reason\":\"length\"}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://localhost/chat/completions")).andRespond(withSuccess(
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{\\\"handoff\\\":true}\"}}]}",
                MediaType.APPLICATION_JSON));
        poller = new ReplyPoller(store, wx, client, kb, clock, Runnable::run, 30, 2000000);
        poller.contextChars = 100;
        poll();
        server.verify();
        assertThat(sql.queryForList("select tokens from kf_model_call order by id", Integer.class))
                .containsExactly(7, 6144);
    }

    @Test void R07_A2_submissionRejectionAndCompletionClearQueue() {
        receive(question("m1", "问题"));
        Queue<Boolean> reject = new ArrayDeque<>(asList(true, false, false));
        poller = new ReplyPoller(store, wx, llm, kb, clock, task -> {
            if (reject.remove()) throw new RejectedExecutionException();
            async.add(task);
        }, 30, 2000000);
        poll();
        poller.poll();
        poller.poll();
        assertThat(async).hasSize(1);
        assertThat(sql.queryForObject("select locked_until from kf_conversation", Long.class)).isZero();
        async.remove().run();
        receive(question("m2", "后续"));
        poll();
        async.remove().run();
        assertThat(wx.sent).hasSize(2);
    }

    @Test void R08_A12_unchangedTerminalCursorStillCommitsPage() {
        receive(question("m1", "问题"));
        page("c0", false, question("m2", "后续"));
        sync.sync("kf", null);
        assertThat(store.cursor("kf").value).isEqualTo("c0");
        assertThat(statusOf("m2")).isEqualTo("PENDING");
        assertThat(wx.cursors).containsExactly(null, "c0");
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    void R09_A6_A16_httpFailureTransfersAfterOneReservation(int status) {
        DeepSeekClient client = new DeepSeekClient("http://localhost", "test", "test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(
                (RestTemplate) ReflectionTestUtils.getField(client, "restTemplate")).build();
        server.expect(requestTo("http://localhost/chat/completions")).andRespond(withStatus(HttpStatus.valueOf(status)));
        poller = new ReplyPoller(store, wx, client, kb, clock, Runnable::run, 1, 2000000);
        receive(question("m1", "问题"));
        poll();
        server.verify();
        assertThat(wx.transitions).containsExactly(2);
        assertThat(wx.codes).containsExactly("event-code");
        assertThat(sql.queryForList("select tokens from kf_model_call", Integer.class)).containsExactly(6144);
    }

    @Test void R10_A2_eachAnswerKeepsCompleteSupplementaryCharacters() {
        String emoji = String.join("", nCopies(700, "😀"));
        receive(question("m1", "一"), question("m2", "二"), question("m3", "三"));
        llm.result = new LlmReply(asList(emoji, emoji, emoji), false, 10);
        poll();
        String body = wx.sent.get(0);
        assertThat(body.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(2048);
        assertThat(body.split("\n")).hasSize(3).allMatch(line -> line.matches("关于您问的「[一二三]」：😀+"));
    }

    @Test void R10_A2_shortAnswerBeforeLongAnswerIsPreserved() {
        receive(question("m1", "一"), question("m2", "二"));
        llm.result = new LlmReply(asList("首问短答", String.join("", nCopies(1000, "中"))), false, 10);
        poll();
        assertThat(wx.sent.get(0)).startsWith("关于您问的「一」：首问短答\n关于您问的「二」：中");
    }

    @Test void R11_A4_twoQueuedRetriesRespectThirtySecondBackoff() {
        receive(question("m1", "问题"));
        wx.duringSend = () -> { throw new IllegalStateException(); };
        poll();
        clock.now += 30000;
        ReplyPoller first = new ReplyPoller(store, wx, llm, kb, clock, async::add, 30, 2000000);
        ReplyPoller second = new ReplyPoller(store, wx, llm, kb, clock, async::add, 30, 2000000);
        first.poll();
        clock.now += 600001;
        second.poll();
        async.remove().run();
        async.remove().run();
        assertThat(wx.ids).hasSize(2);
        assertThat(sql.queryForObject("select retry_count from kf_message where role='BOT'", Integer.class)).isOne();
        clock.now += 29999;
        restart().poll();
        assertThat(wx.ids).hasSize(2);
        clock.now++;
        restart().poll();
        assertThat(wx.ids).hasSize(3);
    }
}
