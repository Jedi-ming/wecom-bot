package io.github.jediming.wecombot.llm;

import io.github.jediming.wecombot.kb.KbEntry;

import java.util.List;

/** 所有入参文本由调用方先脱敏。 */
public interface LlmClient {
    LlmReply reply(String summary, List<Turn> history, List<String> questions, List<KbEntry> knowledge) throws LlmException;

    default LlmReply replyBot(String summary, List<Turn> history, List<String> questions, List<KbEntry> knowledge,
                              BotTools.Session session) throws LlmException {
        return reply(summary, history, questions, knowledge);
    }

    /** 把 turns 并入 oldSummary（可为 null），新摘要是 answers 的唯一一项。 */
    LlmReply summarize(String oldSummary, List<Turn> turns) throws LlmException;
}
