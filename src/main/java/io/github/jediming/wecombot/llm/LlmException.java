package io.github.jediming.wecombot.llm;

public class LlmException extends Exception {
    /** 平台返回的实际用量，-1 表示未知。 */
    public final int tokens;

    public LlmException(String message, Throwable cause) {
        this(message, cause, -1);
    }

    public LlmException(String message, Throwable cause, int tokens) {
        super(message, cause);
        this.tokens = tokens;
    }
}
