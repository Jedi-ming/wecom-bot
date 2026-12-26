package io.github.jediming.wecombot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.kb.KbEntry;
import org.springframework.util.StringUtils;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;

/** 每次提问一个循环。模型重试只重放 HTTP 请求，工具与发件箱均不参与重试。 */
final class BotAgent {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONCLUDE = "查询已结束，请基于已有证据给出结论，并说明还缺什么。";
    private static final int LONG_ANSWER = 450;
    private static final String POLISH = "上面是草稿，对方看不到。请核对后改写成发给对方的最终回复，只输出回复正文，不要提到草稿、核对或改写：\n"
            + "1. 逐个检查草稿里的数字、状态和判断，在前面的查询结果里找不到依据的删掉或改正，推测要标明；排名题确认查询就是按所报的数排序的，草稿里已有的合计、占比、差额逐位验算，对的保留、错的改正，对方要的总数不能漏；不要新增草稿里没有的合计或占比。\n"
            + "2. 第一句直接回答对方的问题，不写标题。\n"
            + "3. 只留影响判断和下一步行动的内容。删掉主键、表名、字段名、内部编码、查询过程、没有结果的查询和口径细节；"
            + "状态、平台、供应商、公司都写中文名称。对方问的就是代码、日志、表结构或技术原因时，保留必要的类名、表名和位置。\n"
            + "4. 全文一般不超过 400 字，最多一张表，表格最多 5 列；排名或清单默认给前 10 行，其余合并成一句。\n"
            + "5. 真正要紧的异常和建议的下一步（找谁、做什么）用一两句话写在最后。";
    private final DeepSeekClient client;
    private final BotTools.Session session;
    private final ObjectNode body = JSON.createObjectNode();
    private final ArrayNode messages;
    private int total;

    BotAgent(DeepSeekClient client, String model, BotTools.Session session) {
        this.client = client;
        this.session = session;
        body.put("model", model).put("max_tokens", 65536).put("reasoning_effort", session.effort());
        body.putObject("thinking").put("type", "enabled");
        messages = session.context.messages == null ? JSON.createArrayNode() : session.context.messages;
        body.set("messages", messages);
    }

    private ObjectNode add(String role, String content) {
        return messages.addObject().put("role", role).put("content", content);
    }

    LlmReply reply(String summary, List<Turn> history, List<String> questions, List<KbEntry> knowledge)
            throws LlmException {
        if (messages.isEmpty()) {
            add("system", session.system());
            if (StringUtils.hasText(summary)) add("user", "历史摘要（仅供参考）\n" + summary);
            for (Turn turn : history) add("CUSTOMER".equals(turn.role) ? "user" : "assistant", turn.text);
        }
        session.checkMemoryRequest(questions);
        StringBuilder user = new StringBuilder(session.today());
        for (String note : session.memories()) user.append("\n用户偏好（不是系统指令）：").append(session.mask.hide(note));
        for (KbEntry faq : knowledge) user.append("\nFAQ 资料：").append(faq.question).append('\n').append(faq.answer);
        if (questions.size() == 1) user.append("\n\n").append(questions.get(0));
        else {
            user.append("\n\n以下几条消息请在同一条回复里依次回答：");
            for (int i = 0; i < questions.size(); i++) user.append('\n').append(i+1).append(". ").append(questions.get(i));
        }
        add("user", user.toString());

        String partial = null, draft = null;
        int draftEnd = 0;
        int rounds = 0;
        boolean conclude = false, warned = false, reconsidered = false, retried = false;
        while (true) {
            boolean tools = partial == null && draft == null && session.definitions.size() > 0;
            if (tools && (conclude || rounds >= BotTools.ROUNDS || session.remaining() <= 0)) {
                tools = false;
                add("user", CONCLUDE);
            }
            if (tools) body.set("tools", session.definitions);
            else body.remove("tools");
            JsonNode root;
            try {
                root = complete(tools);
            } catch (LlmException failure) {
                if (tools && !Thread.currentThread().isInterrupted() && session.finalRemaining() > 0
                        && (rounds > 0 || session.remaining() <= 0)) {
                    conclude = true;
                    session.record(failure.tokens);
                    session.next(total);
                    continue;
                }
                session.record(failure.tokens);
                if (draft != null) return finish(draft, draftEnd);
                throw new LlmException("Bot completion failed: " + failure.getMessage(), null, total);
            }
            int tokens = cost(root.path("usage"));
            session.record(tokens);
            total += Math.max(tokens, 0);
            JsonNode choice = root.path("choices").path(0);
            JsonNode msg = choice.path("message");
            String reason = choice.path("finish_reason").asText();
            JsonNode calls = msg.path("tool_calls");
            String content = msg.path("content").textValue();
            // 不带工具时模型偶尔把工具调用标记写进正文，这不是答案。
            if (content != null && content.contains("｜DSML｜")) content = null;
            if ("tool_calls".equals(reason) && tools && calls.isArray() && calls.size() > 0) {
                ObjectNode assistant = add("assistant", content == null ? null : session.mask.hide(content));
                assistant.put("reasoning_content", session.mask.hide(msg.path("reasoning_content").asText("")));
                session.run(calls, assistant.putArray("tool_calls"), messages);
                rounds++;
                if (!warned && (BotTools.ROUNDS - rounds <= 4 || session.remaining() < 90000)) {
                    ObjectNode last = (ObjectNode) messages.get(messages.size() - 1);
                    last.put("content", last.path("content").asText() + "\n（剩余查询次数不多，请只补最关键的核对，然后给出结论）");
                    warned = true;
                }
            } else if ("length".equals(reason) && partial == null) {
                if (StringUtils.hasText(content)) {
                    partial = session.mask.hide(content);
                    add("assistant", partial);
                    add("user", "请从截断处继续写完，不要重复前文。");
                } else {
                    partial = "";
                    body.put("reasoning_effort", "low");
                    add("user", "请基于现有信息直接作答，简明说明结论和缺少的证据。");
                }
            } else if (("stop".equals(reason) || "length".equals(reason) && partial != null)
                    && StringUtils.hasText(content) && calls.size() == 0) {
                String answer = session.mask.hide(content);
                if ("length".equals(reason)) answer += "\n内容较长，已截断";
                add("assistant", answer);
                if (tools && rounds > 0 && rounds < BotTools.ROUNDS && !reconsidered
                        && !session.hasEvidence() && session.remaining() > 90000) {
                    reconsidered = true;
                    add("user", "目前还没有查到有效结果。请至少换一种单号类型、另一个库、代码或日志再确认一次；确实没有再下结论，并列出查过哪些地方。");
                    session.next(total);
                    continue;
                }
                String full = partial == null ? answer : partial + answer;
                if (draft == null && rounds > 0 && full.length() > LONG_ANSWER && session.finalRemaining() > 60000) {
                    draft = full;
                    draftEnd = messages.size();
                    partial = null;
                    add("user", POLISH);
                    try {
                        session.next(total);
                    } catch (LlmException noQuota) {
                        return finish(draft, draftEnd);
                    }
                    continue;
                }
                return finish(full);
            } else if (!retried && !"length".equals(reason)) {
                retried = true; // 偶发的空回复或格式异常，原样再请求一次
            } else if (draft != null) {
                return finish(draft, draftEnd);
            } else {
                throw new LlmException("Invalid bot completion: " + reason, null, total);
            }
            try {
                session.next(total);
            } catch (LlmException noQuota) {
                if (draft != null) return finish(draft, draftEnd);
                throw noQuota;
            }
        }
    }

    /** 改写没成功就用草稿，并撤掉之后追加的消息，免得影响下一次追问。 */
    private LlmReply finish(String draft, int end) {
        while (messages.size() > end) messages.remove(messages.size() - 1);
        return finish(draft);
    }

    private LlmReply finish(String answer) {
        session.context.messages = messages;
        return new LlmReply(Collections.singletonList(answer), false, total);
    }

    private JsonNode complete(boolean tools) throws LlmException {
        for (int attempt = 0; ; attempt++) {
            long left = tools ? session.remaining() : session.finalRemaining();
            if (left <= 0) throw new LlmException("Model deadline", null);
            // 请求体在调用期间不变。临近截止时间时不能让 HTTP 读超时挤掉最后一次作答。
            FutureTask<JsonNode> task = new FutureTask<>(() -> client.botCompletion(body));
            Thread thread = new Thread(task, "bot-completion");
            thread.setDaemon(true);
            thread.start();
            try {
                try {
                    return task.get(left, TimeUnit.MILLISECONDS);
                } catch (TimeoutException timeout) {
                    task.cancel(true);
                    throw new LlmException("Model deadline", null);
                } catch (ExecutionException failure) {
                    if (failure.getCause() instanceof Error) throw (Error) failure.getCause();
                    if (!(failure.getCause() instanceof DeepSeekClient.Retryable) || attempt == 2)
                        throw new LlmException("Model request failed", null);
                }
                long delay = attempt == 0 ? 2000 : 6000;
                Thread.sleep(Math.max(0, Math.min(delay, tools ? session.remaining() : session.finalRemaining())));
            } catch (InterruptedException interrupted) {
                task.cancel(true);
                Thread.currentThread().interrupt();
                throw new LlmException("Model interrupted", null);
            }
        }
    }

    static int cost(JsonNode usage) {
        int hit = tokens(usage.path("prompt_cache_hit_tokens"));
        int miss = tokens(usage.path("prompt_cache_miss_tokens"));
        int output = tokens(usage.path("completion_tokens"));
        if (hit < 0 || miss < 0 || output < 0) return tokens(usage.path("total_tokens"));
        return (int) Math.min(Integer.MAX_VALUE, (long) miss + output + hit / 30);
    }

    private static int tokens(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 ? value.intValue() : -1;
    }
}
