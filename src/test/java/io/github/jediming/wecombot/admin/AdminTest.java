package io.github.jediming.wecombot.admin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.*;
import java.util.Base64;
import java.util.UUID;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AdminTest {
    // 东京时间 12-25 00:30，UTC 仍是 12-24
    static final long NOW = Instant.parse("2026-12-24T15:30:00Z").toEpochMilli();
    JdbcTemplate sql;
    MockMvc mvc;

    @BeforeEach
    void setup() {
        DriverManagerDataSource db = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db);
        sql = new JdbcTemplate(db);
        mvc = mvc("pw");
    }

    MockMvc mvc(String password) {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneId.of("Asia/Tokyo"));
        return MockMvcBuilders.standaloneSetup(new AdminController(sql, clock, 100))
                .addFilters(new AdminAuthFilter(password)).build();
    }

    static MockHttpServletRequestBuilder as(String password, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("admin:" + password).getBytes()));
    }

    void message(String id, long cid, String role, String status, String code, long time) {
        sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,content,status,handoff,send_time,created_at) " +
                "values(?,?,?,'text',?,?,?,?,?)", id, cid, role, "内容" + id, status, code == null ? 0 : 1, time, time);
    }

    @Test
    void requiresPassword() throws Exception {
        mvc.perform(get("/admin/api/stats")).andExpect(status().isUnauthorized());
        mvc.perform(as("bad", get("/admin/api/faqs"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/Admin/index.html")).andExpect(status().isUnauthorized());
        mvc("").perform(as("", get("/admin/api/stats"))).andExpect(status().isForbidden());
    }

    @Test
    void failuresIdentifyTheExactReplyEvenWhenTimestampsMatch() throws Exception {
        message("first", 1, "BOT", "FAILED", null, NOW);
        message("second", 1, "BOT", "FAILED", null, NOW);
        mvc.perform(as("pw", get("/admin/api/stats")))
                .andExpect(jsonPath("$.failures[0].messageId").value("2"))
                .andExpect(jsonPath("$.failures[1].messageId").value("1"));
        mvc.perform(as("pw", get("/admin/api/conversations/1/messages")))
                .andExpect(jsonPath("$[0].messageId").value("1"))
                .andExpect(jsonPath("$[1].messageId").value("2"));
    }

    @Test
    void countsByLocalDay() throws Exception {
        sql.update("insert into kf_conversation(open_kfid,external_userid) values('kf','u'),('kf','s:U')");
        message("a", 1, "CUSTOMER", "DONE", null, NOW);
        message("b", 2, "CUSTOMER", "DONE", null, NOW - 3600000);
        message("c", 1, "BOT", "SENT", null, NOW);
        message("d", 1, "BOT", "SENT", "code", NOW);
        message("e", 1, "BOT", "FAILED", null, NOW);
        message("old", 1, "CUSTOMER", "DONE", null, NOW - 40L * 86400000);
        sql.update("insert into kf_model_call(conversation_id,created_at,tokens) values(1,?,30),(1,?,12)", NOW, NOW);
        sql.update("insert into kf_tool_call(conversation_id,tool_name,masked_args,duration_ms,success,created_at) " +
                "values(1,'query_database','{}',5,1,?),(1,'query_database','{}',5,0,?)", NOW, NOW);
        mvc.perform(as("pw", get("/admin/api/stats"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.daily", hasSize(7)))
                .andExpect(jsonPath("$.daily[6].date").value("2026-12-25"))
                .andExpect(jsonPath("$.daily[6].customer").value(1))
                .andExpect(jsonPath("$.daily[5].customer").value(1))
                .andExpect(jsonPath("$.daily[6].reply").value(2))
                .andExpect(jsonPath("$.daily[6].queries").value(2))
                .andExpect(jsonPath("$.daily[6].queryErrors").value(1))
                .andExpect(jsonPath("$.daily[6].failed").value(1))
                .andExpect(jsonPath("$.daily[6].calls").value(2))
                .andExpect(jsonPath("$.daily[6].tokens").value(42))
                .andExpect(jsonPath("$.customers").value(2))
                .andExpect(jsonPath("$.failures", hasSize(1)));
        mvc.perform(as("pw", get("/admin/api/stats?days=9999"))).andExpect(status().isBadRequest());
        mvc.perform(as("pw", get("/admin/api/conversations"))).andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].count").value(5));
        mvc.perform(as("pw", get("/admin/api/conversations?user=U"))).andExpect(jsonPath("$", hasSize(1)));
        mvc.perform(as("pw", get("/admin/api/conversations/2/messages"))).andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].text").value("内容b"));
    }

    @Test
    void managesFaqs() throws Exception {
        mvc.perform(as("pw", post("/admin/api/faqs")).contentType("application/json")
                .content("{\"question\":\"问\",\"answer\":\"答\"}")).andExpect(status().isNoContent());
        mvc.perform(as("pw", put("/admin/api/faqs/1")).contentType("application/json")
                .content("{\"question\":\"问2\",\"answer\":\"答2\",\"enabled\":false}")).andExpect(status().isNoContent());
        mvc.perform(as("pw", get("/admin/api/faqs"))).andExpect(jsonPath("$[0].question").value("问2"))
                .andExpect(jsonPath("$[0].enabled").value(0));
        mvc.perform(as("pw", put("/admin/api/faqs/99")).contentType("application/json")
                .content("{\"question\":\"问\",\"answer\":\"答\"}")).andExpect(status().isNotFound());
        mvc.perform(as("pw", post("/admin/api/faqs")).contentType("application/json")
                .content("{\"question\":\" \",\"answer\":\"答\"}")).andExpect(status().isBadRequest());
        mvc.perform(as("pw", post("/admin/api/faqs")).contentType("application/x-www-form-urlencoded")
                .content("question=1&answer=2")).andExpect(status().isUnsupportedMediaType());
    }
}
