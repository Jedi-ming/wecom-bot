package io.github.jediming.wecombot.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

/** 写接口只接受 JSON，跨站表单无法提交。 */
@Controller
@RequestMapping("/admin")
public class AdminController {
    private static final long DAY_MS = 86400000;
    private final JdbcTemplate sql;
    private final Clock clock;
    private final long budget;

    public AdminController(JdbcTemplate sql, Clock clock, @Value("${bot.daily-token-budget}") long budget) {
        this.sql = sql;
        this.clock = clock;
        this.budget = budget;
    }

    public static class Faq {
        public String question, answer;
        public boolean enabled = true;
    }

    @GetMapping({"", "/"})
    public String page() {
        return "redirect:/admin/index.html";
    }

    // shortcut: 按时间直接扫描消息表，超过百万行时改为每日汇总表。按固定时差分日，不支持夏令时地区。
    @ResponseBody
    @GetMapping("/api/stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "7") int days) {
        if (days != 7 && days != 30) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        LocalDate today = LocalDate.now(clock);
        long offset = clock.getZone().getRules().getOffset(clock.instant()).getTotalSeconds() * 1000L;
        long first = today.minusDays(days - 1).toEpochDay();
        long from = first * DAY_MS - offset;

        List<Map<String, Object>> daily = new ArrayList<>();
        for (int i = 0; i < days; i++) {
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", LocalDate.ofEpochDay(first + i).toString());
            for (String key : Arrays.asList("customer", "reply", "failed", "calls", "tokens", "queries", "queryErrors")) day.put(key, 0L);
            daily.add(day);
        }
        fill(daily, first, "select floor((send_time+?)/86400000) d," +
                "sum(case when role='CUSTOMER' then 1 else 0 end)," +
                "sum(case when role='BOT' and status='SENT' then 1 else 0 end)," +
                "sum(case when role='BOT' and status='FAILED' then 1 else 0 end) " +
                "from kf_message where send_time>=? group by d", offset, from, "customer", "reply", "failed");
        fill(daily, first, "select floor((created_at+?)/86400000) d,count(*),sum(tokens) " +
                "from kf_model_call where created_at>=? group by d", offset, from, "calls", "tokens");
        fill(daily, first, "select floor((created_at+?)/86400000) d,count(*),sum(case when success=0 then 1 else 0 end) " +
                "from kf_tool_call where created_at>=? group by d", offset, from, "queries", "queryErrors");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("daily", daily);
        result.put("customers", sql.queryForObject("select count(distinct conversation_id) from kf_message " +
                "where role='CUSTOMER' and send_time>=?", Long.class, from));
        result.put("tokenBudget", budget);
        result.put("failures", rows("select concat('',id),conversation_id,error,send_time from kf_message where role='BOT' " +
                "and status='FAILED' and send_time>=? order by id desc limit 20",
                new String[]{"messageId", "conversationId", "error", "time"}, from));
        return result;
    }

    private void fill(List<Map<String, Object>> daily, long first, String query, long offset, long from, String... keys) {
        sql.query(query, rs -> {
            int index = (int) (rs.getLong(1) - first);
            if (index < 0 || index >= daily.size()) return; // 企业微信时钟略快于本机
            for (int i = 0; i < keys.length; i++) daily.get(index).put(keys[i], rs.getLong(i + 2));
        }, offset, from);
    }

    @ResponseBody
    @GetMapping("/api/conversations")
    public List<Map<String, Object>> conversations(@RequestParam(defaultValue = "") String user) {
        return rows("select c.id,c.external_userid,m.role,m.msgtype,m.content,m.status,m.send_time," +
                "(select count(*) from kf_message n where n.conversation_id=c.id) " +
                "from kf_conversation c join kf_message m on m.id=" +
                "(select max(x.id) from kf_message x where x.conversation_id=c.id) " +
                "where ?='' or c.external_userid in (?,concat('s:',?)) order by m.id desc limit 50",
                new String[]{"id", "user", "role", "type", "text", "status", "time", "count"}, user.trim(), user.trim(), user.trim());
    }

    @ResponseBody
    @GetMapping("/api/conversations/{id}/messages")
    public List<Map<String, Object>> messages(@PathVariable long id) {
        List<Map<String, Object>> list = rows("select concat('',id),role,msgtype,content,status,error,send_time from kf_message " +
                "where conversation_id=? order by id desc limit 200",
                new String[]{"messageId", "role", "type", "text", "status", "error", "time"}, id);
        Collections.reverse(list);
        return list;
    }

    @ResponseBody
    @GetMapping("/api/faqs")
    public List<Map<String, Object>> faqs() {
        return rows("select id,question,answer,enabled from kb_faq order by id desc",
                new String[]{"id", "question", "answer", "enabled"});
    }

    @ResponseBody
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PostMapping(value = "/api/faqs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void create(@RequestBody Faq faq) {
        check(faq);
        sql.update("insert into kb_faq(question,answer,enabled) values(?,?,?)",
                faq.question.trim(), faq.answer.trim(), faq.enabled ? 1 : 0);
    }

    @ResponseBody
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PutMapping(value = "/api/faqs/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public void update(@PathVariable long id, @RequestBody Faq faq) {
        check(faq);
        if (sql.update("update kb_faq set question=?,answer=?,enabled=? where id=?",
                faq.question.trim(), faq.answer.trim(), faq.enabled ? 1 : 0, id) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private static void check(Faq faq) {
        if (!StringUtils.hasText(faq.question) || faq.question.trim().length() > 500
                || !StringUtils.hasText(faq.answer) || faq.answer.trim().length() > 5000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private List<Map<String, Object>> rows(String query, String[] names, Object... args) {
        return sql.query(query, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < names.length; i++) row.put(names[i], rs.getObject(i + 1));
            return row;
        }, args);
    }
}
