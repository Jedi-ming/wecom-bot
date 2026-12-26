package io.github.jediming.wecombot.kb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FaqKnowledgeBaseTest {
    private JdbcTemplate jdbcTemplate;
    private FaqKnowledgeBase kb;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:faq;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbcTemplate = new JdbcTemplate(ds);
        jdbcTemplate.execute("DROP TABLE IF EXISTS kb_faq");
        jdbcTemplate.execute(
                "CREATE TABLE kb_faq ("
                + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, "
                + "question VARCHAR(500) NOT NULL, "
                + "answer TEXT NOT NULL, "
                + "enabled TINYINT NOT NULL DEFAULT 1)");
        kb = new FaqKnowledgeBase(jdbcTemplate);
    }

    @Test
    void scoresByQuestionBigramsIgnoresCaseWhitespacePunctuationAndDisabledRows() {
        insert(1L, "如何开发票？", "请在订单页面申请电子发票。", 1);
        insert(2L, "如何开发票流程说明（已停用）", "停用内容", 0);
        insert(3L, "联系客服方式", "如需开发票请联系在线客服。", 1);
        insert(4L, "营业时间说明", "周一至周五 9:00-18:00。", 1);

        List<KbEntry> results = kb.search("  如何，开 发票?! ", 5);

        assertEquals(2, results.size());
        assertEquals(1L, results.get(0).id);
        assertEquals(3L, results.get(1).id);
    }

    @Test
    void ignoresAsciiCaseAndPunctuation() {
        insert(10L, "Wi-Fi 怎么连接？", "打开设置连接即可。", 1);
        insert(11L, "API Key 在哪里查看", "控制台内查看。", 1);

        List<KbEntry> results = kb.search("api-key!!", 5);
        assertEquals(1, results.size());
        assertEquals(11L, results.get(0).id);
    }

    @Test
    void tiesBreakByIdAscendingAndRespectsLimit() {
        insert(5L, "退票规则", "详情见页面", 1);
        insert(2L, "退票流程", "按指引操作", 1);
        insert(8L, "退票说明", "详见公告", 1);

        List<KbEntry> results = kb.search("退票", 2);

        assertEquals(2, results.size());
        assertEquals(2L, results.get(0).id);
        assertEquals(5L, results.get(1).id);
    }

    @Test
    void returnsEmptyForNoMatchBlankQueryOrNonPositiveLimit() {
        insert(1L, "如何开发票", "线上申请", 1);

        assertTrue(kb.search("完全无关的词语", 5).isEmpty());
        assertTrue(kb.search(null, 5).isEmpty());
        assertTrue(kb.search("", 5).isEmpty());
        assertTrue(kb.search("   \t\n ", 5).isEmpty());
        assertTrue(kb.search("？！，。...", 5).isEmpty());
        assertTrue(kb.search("如何开发票", 0).isEmpty());
        assertTrue(kb.search("如何开发票", -1).isEmpty());
    }

    @Test
    void singleCharacterQueryWorks() {
        insert(1L, "卡", "卡片说明", 1);
        insert(2L, "怎么办理实体卡", "线上提交资料", 1);
        insert(3L, "常见疑问", "支持绑定信用卡支付", 1);
        insert(4L, "营业时间", "早九晚六", 1);

        List<KbEntry> results = kb.search("？卡！", 5);

        assertEquals(3, results.size());
        assertEquals(1L, results.get(0).id);
        assertEquals(2L, results.get(1).id);
        assertEquals(3L, results.get(2).id);
    }

    private void insert(long id, String question, String answer, int enabled) {
        jdbcTemplate.update(
                "INSERT INTO kb_faq (id, question, answer, enabled) VALUES (?, ?, ?, ?)",
                id, question, answer, enabled);
    }
}
