package io.github.jediming.wecombot.chat;

import io.github.jediming.wecombot.kb.KbEntry;
import io.github.jediming.wecombot.kb.KnowledgeBase;
import io.github.jediming.wecombot.llm.*;
import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.workflow.MeetingWorkflow;
import io.github.jediming.wecombot.store.ChatStore.Conversation;
import io.github.jediming.wecombot.store.ChatStore.Message;
import io.github.jediming.wecombot.wecom.WecomGateway;
import io.github.jediming.wecombot.wecom.BotGateway;
import java.util.function.Consumer;
import io.github.jediming.wecombot.wecom.WecomGateway.Rejected;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

@Service
public class ReplyPoller {
    private static final Logger LOG = LoggerFactory.getLogger(ReplyPoller.class);
    private static final long QUIET_MS = 2500;
    // 一次处理可能包含状态查询、两次状态切换、摘要、回答及发送。
    private static final long LEASE_MS = Duration.ofMinutes(10).toMillis();
    private static final long RETRY_DELAY_MS = 30000;
    private static final int MAX_BYTES = 2048;
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private final ChatStore store;
    private final WecomGateway wx;
    private final LlmClient llm;
    private final KnowledgeBase kb;
    private final Clock clock;
    private final Executor executor;
    private final int maxCalls;
    private final long budget;
    private final BotTools tools;
    // 模型窗口为 1M token。按每字符 1 token 保守估算，其余留给工具结果和输出。
    int contextChars = 700_000;

    public ReplyPoller(ChatStore store, WecomGateway wx, LlmClient llm, KnowledgeBase kb, Clock clock,
                       Executor executor, int maxCalls, long budget) {
        this(store, wx, llm, kb, clock, executor, maxCalls, budget, null);
    }

    @Autowired
    public ReplyPoller(ChatStore store, WecomGateway wx, LlmClient llm, KnowledgeBase kb, Clock clock,
                       @Qualifier("applicationTaskExecutor") Executor executor,
                       @Value("${bot.max-calls-per-hour}") int maxCalls,
                       @Value("${bot.daily-token-budget}") long budget, Environment env) {
        this.tools = new BotTools(env, store, clock);
        this.store = store;
        this.wx = wx;
        this.llm = llm;
        this.kb = kb;
        this.clock = clock;
        this.executor = executor;
        this.maxCalls = maxCalls;
        this.budget = budget;
    }

    @javax.annotation.PreDestroy
    public void closeTools() {
        tools.close();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void selfCheck() {
        executor.execute(tools::selfCheck);
    }

    @Scheduled(fixedDelay = 1000)
    public void poll() {
        for (long id : wx.ready(store, clock.millis() - QUIET_MS)) {
            if (!queued.add(id)) continue;
            try {
                executor.execute(() -> {
                    try {
                        long now = clock.millis();
                        Conversation c = store.claim(id, now, now + (wx instanceof BotGateway ? 900000 : LEASE_MS));
                        if (c != null) run(c);
                    } finally {
                        queued.remove(id);
                    }
                });
            } catch (RuntimeException failure) {
                queued.remove(id);
                if (!(failure instanceof RejectedExecutionException)) throw failure;
                LOG.error("[ALERT] conversation={} code={}", id, errorCode(failure));
            }
        }
    }

    private void run(Conversation c) {
        long lockedUntil = 0;
        try {
            process(c);
        } catch (RuntimeException failure) {
            lockedUntil = clock.millis() + RETRY_DELAY_MS;
            LOG.error("[ALERT] conversation={} code={}", c.id, errorCode(failure));
        } finally {
            if (clock.millis() < c.lease) store.release(c, lockedUntil);
        }
    }

    private void process(Conversation c) {
        Message unfinished = store.sending(c.id);
        if (unfinished != null) {
            // 重启后可能已把提问人移出名单，不能再把查到的数据补发出去。
            if (unfinished.reqId != null && !tools.allowed(c.user) && store.usedTools(c.id, unfinished)) {
                if (store.complete(c, unfinished, unfinished.retries, "NOT_ALLOWED", clock))
                    LOG.error("[ALERT] conversation={} code=NOT_ALLOWED", c.id);
                return;
            }
            deliver(c, unfinished, unfinished.reqId == null || unfinished.attemptConnection != null);
            return;
        }
        List<Message> batch = store.pending(c.id);
        if (batch.isEmpty() || batch.get(batch.size() - 1).created > clock.millis() - QUIET_MS) return;
        int state = wx.state(c.account, c.user);
        if (clock.millis() >= c.lease) return;
        if (state == 2 || state == 3) {
            store.skip(c, batch);
            return;
        }
        if (state == 0) {
            try {
                wx.transfer(c.account, c.user, 1);
            } catch (RuntimeException failure) {
                LOG.warn("conversation={} activate code={}", c.id, errorCode(failure));
            }
        }
        List<String> texts = batch.stream().filter(m -> "text".equals(m.type) && StringUtils.hasText(m.text))
                .map(m -> m.text).collect(Collectors.toList());
        boolean bot = batch.get(0).reqId != null;
        if (!bot && texts.stream().anyMatch(t -> t.contains("人工") || t.contains("投诉") || t.contains("退款"))) {
            handoff(c, batch, 0);
        } else if (texts.isEmpty()) {
            enqueue(c, batch, bot ? "请用文字描述您的问题。" : "请用文字描述您的问题，或回复“人工”联系人工客服。", null, 0);
        } else {
            MeetingWorkflow.Reply result = bot ? tools.confirm(c, batch) : null;
            if (result == null) {
                answer(c, batch, texts);
            } else {
                // 重放只处理已执行的确认，崩溃后新到的问题留到下一轮。
                if (result.replay) batch = batch.subList(0, 1);
                Message last = batch.get(batch.size() - 1);
                // 授权链接只发给提问人，不进入模型历史。
                String history = result.meetingId == null ? null : "会议没有创建，授权后回复“确认”即可重试。";
                Message m = store.enqueue(c, batch, replyId(last), truncateBot(result.text, 20480), history, null,
                        0, clock.millis(), false, result.meetingId);
                if (m != null) deliver(c, m, false);
            }
        }
    }

    private Long reserve(Conversation c, int maximum) {
        long day = LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant().toEpochMilli();
        return store.reserveCall(c, clock.millis(), day, maximum, budget);
    }

    private boolean current(Conversation c) {
        return store.current(c) && clock.millis() < c.lease;
    }

    private void answer(Conversation c, List<Message> batch, List<String> texts) {
        long begin = clock.millis();
        boolean bot = batch.get(0).reqId != null;
        Message last = batch.get(batch.size() - 1);
        Consumer<String> progress = bot && wx instanceof BotGateway
                ? ((BotGateway) wx).progress(c, last, replyId(last)) : ignored -> {};
        progress.accept("正在分析问题");
        if (bot) texts = texts.stream().map(Redactor::stripSecrets).collect(Collectors.toList());
        List<Message> past = store.history(c);
        int limit = bot && tools.allowed(c.user) ? maxCalls * (BotTools.ROUNDS + 1) : maxCalls; // 按提问数限额，不按查询轮数
        // 放得下就全部带上；放不下才把较早的部分并入摘要，保留最近一半。
        int start = past.stream().mapToLong(ReplyPoller::length).sum() <= contextChars ? 0 : past.size();
        for (long kept = 0; start > 0 && ((kept += length(past.get(start - 1))) <= contextChars / 2
                || start == past.size()); ) start--; // 最近一条再长也要带上
        String summary = masked(c.summary, bot);
        // 摘要不能跨过待处理消息，也不能占用最后一次回答额度。
        Long summaryCall = start > 0 && past.get(start - 1).id < batch.get(0).id ? reserve(c, limit - 1) : null;
        if (summaryCall != null) {
            String next = null;
            int end = start;
            try {
                // 之前的摘要一直失败时，积压可能超过模型窗口，每次只并入放得下的一段。
                while (past.subList(0, end).stream().mapToLong(ReplyPoller::length).sum() > contextChars && end > 1) end--;
                List<Turn> older = turns(past.subList(0, end), bot);
                if (!current(c)) return;
                LlmReply result = llm.summarize(summary, older);
                store.recordTokens(c.id, summaryCall, result.tokens);
                next = result.answers.get(0);
            } catch (LlmException | RuntimeException failure) {
                if (failure instanceof LlmException) store.recordTokens(c.id, summaryCall, ((LlmException) failure).tokens);
                LOG.warn("conversation={} summarize failed", c.id);
            }
            if (StringUtils.hasText(next)) {
                if (clock.millis() >= c.lease) return;
                summary = masked(next, bot);
                if (!store.summarize(c, past.get(end - 1).id, summary)) return;
            }
        }
        if (!current(c)) return;
        Long call = reserve(c, limit);
        if (call == null) {
            handoff(c, batch, 0);
            return;
        }
        BotTools.Session session = bot ? tools.new Session(c, call, () -> current(c) ? reserve(c, limit) : null,
                past.isEmpty() ? 0 : past.get(past.size()-1).id, progress) : null;
        if (bot) session.startedAt(begin); // 流式消息从第一条进度就开始计时
        // 机器人的历史也用可还原占位符，否则追问时无法再按之前的订单号查询。
        List<Turn> history = bot ? past.subList(start, past.size()).stream()
                .map(m -> new Turn(m.role, session.mask.hide(text(m)))).collect(Collectors.toList())
                : turns(past.subList(start, past.size()), false);
        List<String> questions = texts.stream().map(t -> bot ? session.mask.hide(t) : Redactor.mask(t))
                .collect(Collectors.toList());
        LlmReply reply;
        try {
            List<KbEntry> knowledge = kb.search(String.join("\n", questions), 5).stream()
                    .map(k -> new KbEntry(k.id, masked(k.question, bot), masked(k.answer, bot)))
                    .collect(Collectors.toList());
            if (!current(c)) return;
            reply = bot ? llm.replyBot(summary, history, questions, knowledge, session)
                    : llm.reply(summary, history, questions, knowledge);
        } catch (LlmException | RuntimeException failure) {
            int used = failure instanceof LlmException ? ((LlmException) failure).tokens : -1;
            LOG.warn("conversation={} answer failed: {}", c.id, failure instanceof LlmException ? failure.getMessage() : failure.getClass().getSimpleName());
            if (!bot || !session.billed()) store.recordTokens(c.id, call, used);
            handoff(c, batch, Math.max(0, used));
            return;
        }
        int tokens = reply == null ? 0 : Math.max(0, reply.tokens);
        if (reply != null && (!bot || !session.billed())) store.recordTokens(c.id, call, reply.tokens);
        if (reply == null || (!bot && reply.handoff) || reply.answers == null || reply.answers.size() != (bot ? 1 : texts.size())
                || reply.answers.stream().anyMatch(a -> !StringUtils.hasText(a))) {
            handoff(c, batch, tokens);
            return;
        }
        if (bot) {
            String restored = session.mask.restoreReply(Redactor.stripSecrets(reply.answers.get(0)));
            MeetingWorkflow.Reply draft = session.draft();
            String suffix = draft == null ? "" : "\n\n" + draft.text;
            String text = truncateBot(restored, 20480 - suffix.getBytes(UTF_8).length) + suffix;
            Message m = store.enqueue(c, batch, replyId(last), text, null, null, tokens, clock.millis(),
                    false, draft == null ? null : draft.meetingId);
            if (m != null) {
                deliver(c, m, false);
                if (draft == null) session.save(m.id);
            }
            return;
        }
        if (texts.size() == 1) {
            enqueue(c, batch, reply.answers.get(0), null, tokens);
            return;
        }
        // 先留足每条引用、换行和答案首字符。短答案用不完的份额留给长答案，输出仍按原序。
        List<String> lines = new ArrayList<>();
        List<Integer> order = new ArrayList<>();
        int[] minimum = new int[texts.size()];
        int spare = MAX_BYTES - (texts.size() - 1);
        for (int i = 0; i < texts.size(); i++) {
            String original = texts.get(i);
            int end = original.offsetByCodePoints(0, Math.min(20, original.codePointCount(0, original.length())));
            String prefix = "关于您问的「" + original.substring(0, end) + "」：";
            lines.add(prefix);
            order.add(i);
            String answer = reply.answers.get(i);
            minimum[i] = answer.substring(0, answer.offsetByCodePoints(0, 1)).getBytes(UTF_8).length;
            spare -= prefix.getBytes(UTF_8).length + minimum[i];
            if (spare < 0) {
                handoff(c, batch, tokens);
                return;
            }
        }
        List<String> answers = new ArrayList<>(reply.answers);
        order.sort(Comparator.comparingInt(i -> answers.get(i).getBytes(UTF_8).length - minimum[i]));
        int remaining = order.size();
        for (int i : order) {
            String answer = truncate(answers.get(i), minimum[i] + spare / remaining--);
            spare -= answer.getBytes(UTF_8).length - minimum[i];
            answers.set(i, answer);
            lines.set(i, lines.get(i) + answer);
        }
        enqueue(c, batch, String.join("\n", lines), String.join("\n", answers), null, tokens, false);
    }

    private static String masked(String text, boolean bot) {
        return bot ? Redactor.maskBot(text) : Redactor.mask(text);
    }

    private static String text(Message m) {
        return m.answerText == null ? m.text : m.answerText;
    }

    private static int length(Message m) {
        return text(m).length();
    }

    private static List<Turn> turns(List<Message> messages, boolean bot) {
        return messages.stream().map(m -> new Turn(m.role, masked(text(m), bot)))
                .collect(Collectors.toList());
    }

    private void handoff(Conversation c, List<Message> batch, int tokens) {
        if (!current(c)) return;
        if (batch.get(0).reqId != null) {
            LOG.error("[ALERT] conversation={} code=BOT_QUERY_FAILED", c.id);
            enqueue(c, batch, "查询出了点问题，请稍后再试。", null, tokens);
            return;
        }
        String code;
        try {
            code = wx.transfer(c.account, c.user, 2);
            if (!StringUtils.hasText(code)) throw new IllegalStateException();
        } catch (RuntimeException failure) {
            LOG.error("[ALERT] conversation={} code={}", c.id, errorCode(failure));
            enqueue(c, batch, "暂时无法接入人工客服，请稍候留言。", null, null, tokens, true);
            return;
        }
        enqueue(c, batch, "已转接至人工客服队列，请稍候。", null, code, tokens, true);
    }

    private void enqueue(Conversation c, List<Message> batch, String text, String code, int tokens) {
        enqueue(c, batch, text, null, code, tokens, false);
    }

    private void enqueue(Conversation c, List<Message> batch, String text, String answers, String code, int tokens, boolean handoff) {
        Message last = batch.get(batch.size() - 1);
        String id = replyId(last);
        Message m = store.enqueue(c, batch, id, truncate(text, MAX_BYTES), answers, code, tokens, clock.millis(), handoff);
        if (m != null) deliver(c, m, false);
    }

    private static String replyId(Message last) {
        // 撤回后重排可能仍以同一客户消息结尾，加入已取消的回复 id；重发直接读发件箱。
        String key = last.replyId == 0 ? last.msgid : last.msgid + "\0" + last.replyId;
        return DigestUtils.md5DigestAsHex(key.getBytes(UTF_8));
    }

    private static String truncateBot(String text, int limit) {
        if (text.getBytes(UTF_8).length <= limit) return text;
        String suffix = "内容较长，已截断";
        if (limit <= suffix.getBytes(UTF_8).length) return truncate(text, limit);
        String prefix = truncate(text, limit - suffix.getBytes(UTF_8).length);
        int line = prefix.lastIndexOf('\n') + 1;
        return (line == 0 ? prefix : prefix.substring(0, line)) + suffix;
    }

    private static String truncate(String text, int limit) {
        byte[] bytes = text.getBytes(UTF_8);
        if (bytes.length <= limit) return text;
        int end = limit;
        while ((bytes[end] & 0xc0) == 0x80) end--;
        return new String(bytes, 0, end, UTF_8);
    }

    private void deliver(Conversation c, Message m, boolean retry) {
        String error = wx.limit(store, c.id, clock.millis());
        if (error == null && retry && m.retries >= 3) error = "RETRY_LIMIT";
        int state = m.code == null && error == null ? wx.state(c.account, c.user) : 1;
        boolean increment = retry && error == null;
        if (!store.prepareSend(c, m, state == 2 || state == 3, increment, clock)) return;
        int attempt = m.retries + (increment ? 1 : 0);
        if (error == null) {
            if (clock.millis() >= c.lease) return;
            try {
                error = wx.sendReply(c, m);
            } catch (Rejected rejection) {
                if (!retry || !rejection.duplicate) error = errorCode(rejection);
            } catch (RuntimeException unknown) {
                if (!retry || attempt < 3) throw unknown;
                error = "RETRY_LIMIT";
            }
        }
        if (store.complete(c, m, attempt, error, clock) && error != null) {
            LOG.error("[ALERT] conversation={} code={}", c.id, error);
        }
    }

    private static String errorCode(RuntimeException error) {
        return error instanceof Rejected ? String.valueOf(((Rejected) error).code) : error.getClass().getSimpleName();
    }
}
