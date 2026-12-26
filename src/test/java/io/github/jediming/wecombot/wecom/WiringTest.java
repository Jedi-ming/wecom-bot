package io.github.jediming.wecombot.wecom;

import io.github.jediming.wecombot.chat.ReplyPoller;
import io.github.jediming.wecombot.chat.SyncService;
import io.github.jediming.wecombot.kb.KnowledgeBase;
import io.github.jediming.wecombot.llm.LlmClient;
import io.github.jediming.wecombot.store.ChatStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = WiringTest.Wiring.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:wiring;MODE=MySQL",
        "wecom.bot-id=",
        "wecom.bot-secret=",
        "wecom.corp-id=ww-test"
})
class WiringTest {
    @EnableAutoConfiguration
    @Import({WecomConfiguration.class, WxJavaGateway.class, CallbackController.class,
            ChatStore.class, SyncService.class, ReplyPoller.class})
    static class Wiring {}

    @Autowired ApplicationContext context;
    @MockBean LlmClient llm;
    @MockBean KnowledgeBase kb;

    @Test void A3_wiredWithRealSdkAndEmptyDatabase(@Autowired ReplyPoller poller, @Autowired ChatStore store,
                                                  @Autowired CallbackController controller) {
        assertThat(context.getBeansOfType(ScheduledAnnotationBeanPostProcessor.class)).isEmpty();
        assertThat(controller).isNotNull();
        assertThat(store.accounts()).isEmpty();
        poller.poll();
    }
}
