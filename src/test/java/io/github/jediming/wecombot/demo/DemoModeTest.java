package io.github.jediming.wecombot.demo;

import io.github.jediming.wecombot.chat.SyncService;
import io.github.jediming.wecombot.wecom.BotGateway;
import io.github.jediming.wecombot.wecom.CallbackController;
import io.github.jediming.wecombot.wecom.DemoGateway;
import io.github.jediming.wecombot.wecom.WecomGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.profiles.active=demo",
        "spring.datasource.url=jdbc:h2:mem:demo_mode_test;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "wecom.bot-id=ambient-bot-id-must-be-ignored",
        "wecom.bot-secret=ambient-secret-must-be-ignored"
})
@AutoConfigureMockMvc
class DemoModeTest {
    @Autowired ApplicationContext context;
    @Autowired WecomGateway gateway;
    @Autowired JdbcTemplate sql;
    @Autowired MockMvc mvc;

    @Test void demoNeverCreatesExternalChannelsEvenWithAmbientBotCredentials() {
        assertThat(gateway).isInstanceOf(DemoGateway.class);
        assertThat(context.getBeansOfType(BotGateway.class)).isEmpty();
        assertThat(context.getBeansOfType(SyncService.class)).isEmpty();
        assertThat(context.getBeansOfType(CallbackController.class)).isEmpty();
        assertThat(sql.queryForObject("select count(*) from kf_message", Integer.class)).isPositive();
        assertThat(sql.queryForObject("select count(*) from kb_faq", Integer.class)).isPositive();
    }

    @Test void adminApiRequiresBasicAuthAndServesDemoStats() throws Exception {
        mvc.perform(get("/admin/api/stats?days=7")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/api/stats?days=7").header("Authorization", basic("demo-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.daily.length()").value(7))
                .andExpect(jsonPath("$.customers").isNumber());
        mvc.perform(get("/admin/api/conversations").header("Authorization", basic("demo-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].user").value(org.hamcrest.Matchers.startsWith("demo-user-")));
    }

    private static String basic(String password) {
        return "Basic " + java.util.Base64.getEncoder().encodeToString(("admin:" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
