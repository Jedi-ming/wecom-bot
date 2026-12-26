package io.github.jediming.wecombot.llm;

import java.util.List;

public final class LlmReply {
    /** 与 questions 一一对应、等长；handoff 为 true 时可为空列表。 */
    public final List<String> answers;
    public final boolean handoff;
    public final int tokens;

    public LlmReply(List<String> answers, boolean handoff, int tokens) {
        this.answers = answers;
        this.handoff = handoff;
        this.tokens = tokens;
    }
}
