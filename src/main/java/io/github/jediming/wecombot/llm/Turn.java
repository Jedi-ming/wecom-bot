package io.github.jediming.wecombot.llm;

/** 一条历史消息，role 为 CUSTOMER / BOT / HUMAN，text 已脱敏。 */
public final class Turn {
    public final String role;
    public final String text;

    public Turn(String role, String text) {
        this.role = role;
        this.text = text;
    }
}
