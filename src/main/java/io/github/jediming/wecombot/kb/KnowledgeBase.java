package io.github.jediming.wecombot.kb;

import java.util.List;

public interface KnowledgeBase {
    /** 按相关度降序返回启用的 FAQ；没有相关内容时返回空列表。 */
    List<KbEntry> search(String query, int limit);
}
