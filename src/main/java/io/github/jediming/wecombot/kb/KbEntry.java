package io.github.jediming.wecombot.kb;

public final class KbEntry {
    public final long id;
    public final String question;
    public final String answer;

    public KbEntry(long id, String question, String answer) {
        this.id = id;
        this.question = question;
        this.answer = answer;
    }
}
