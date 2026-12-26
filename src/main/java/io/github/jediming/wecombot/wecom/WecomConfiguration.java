package io.github.jediming.wecombot.wecom;

import io.github.jediming.wecombot.store.ChatStore;
import me.chanjar.weixin.common.error.WxErrorException;
import me.chanjar.weixin.common.util.http.RequestExecutor;
import me.chanjar.weixin.common.util.http.apache.DefaultApacheHttpClientBuilder;
import me.chanjar.weixin.cp.api.WxCpKfService;
import me.chanjar.weixin.cp.api.impl.WxCpServiceImpl;
import me.chanjar.weixin.cp.config.impl.WxCpDefaultConfigImpl;
import me.chanjar.weixin.cp.util.crypto.WxCpCryptUtil;
import org.apache.tomcat.websocket.WsWebSocketContainer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.StringUtils;

import javax.websocket.WebSocketContainer;
import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Configuration
public class WecomConfiguration {
    private static boolean isDemo(Environment env) {
        return "demo".equalsIgnoreCase(env.getProperty("wecom.mode", "").trim());
    }

    private static boolean useBot(Environment env) {
        if (isDemo(env)) return false;
        if (StringUtils.hasText(env.getProperty("wecom.bot-id"))) return true;
        if (StringUtils.hasText(env.getProperty("wecom.corp-id"))) return false;
        throw new IllegalStateException("请配置 WECOM_BOT_ID、WECOM_CORP_ID，或设置 WECOM_MODE=demo 使用离线演示模式");
    }

    public static class Kf implements Condition {
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !isDemo(context.getEnvironment()) && !useBot(context.getEnvironment());
        }
    }

    static class Bot implements Condition {
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return !isDemo(context.getEnvironment()) && useBot(context.getEnvironment());
        }
    }

    public static class Demo implements Condition {
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return isDemo(context.getEnvironment());
        }
    }

    @Bean
    @Conditional(Demo.class)
    WecomGateway demoGateway() {
        return new DemoGateway();
    }

    @Bean
    ThreadPoolTaskExecutor applicationTaskExecutor() {
        return executor("wecom-reply-", 8);
    }

    @Bean
    ThreadPoolTaskExecutor receiveExecutor(Environment env) {
        // 机器人按回调顺序落库，客服按账号并行同步。
        ThreadPoolTaskExecutor pool = executor("wecom-receive-", useBot(env) ? 1 : 4);
        pool.setWaitForTasksToCompleteOnShutdown(true);
        return pool;
    }

    private static ThreadPoolTaskExecutor executor(String prefix, int size) {
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setThreadNamePrefix(prefix);
        pool.setCorePoolSize(size);
        pool.setMaxPoolSize(size);
        pool.setQueueCapacity(1024);
        pool.setAwaitTerminationSeconds(15);
        return pool;
    }

    @Bean(destroyMethod = "destroy")
    @Conditional(Bot.class)
    WsWebSocketContainer botClient() {
        return new WsWebSocketContainer();
    }

    // 存在 ScheduledExecutorService 时 Boot 不会自动创建调度器，避免数据库轮询占用心跳线程。
    @Bean
    @Conditional(Bot.class)
    ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("wecom-poll-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean(destroyMethod = "shutdownNow")
    @Conditional(Bot.class)
    ScheduledExecutorService botTimer() {
        return Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "wecom-socket"));
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @Conditional(Bot.class)
    BotGateway botGateway(@Value("${wecom.bot-id}") String id, @Value("${wecom.bot-secret:}") String secret,
                          WebSocketContainer client, ScheduledExecutorService timer,
                          @Qualifier("receiveExecutor") Executor receiver, ChatStore store, Clock clock) {
        if (!StringUtils.hasText(secret)) throw new IllegalStateException("请配置 WECOM_BOT_SECRET");
        return new BotGateway(id, secret, client, timer, receiver, store, clock);
    }

    @Bean
    Clock clock() {
        return Clock.systemDefaultZone();
    }

    @Bean
    @Conditional(Kf.class)
    WxCpDefaultConfigImpl wxConfig(@Value("${wecom.corp-id}") String corp,
                                   @Value("${wecom.secret}") String secret,
                                   @Value("${wecom.token}") String token,
                                   @Value("${wecom.aes-key}") String aesKey) {
        WxCpDefaultConfigImpl config = new WxCpDefaultConfigImpl();
        config.setCorpId(corp);
        config.setCorpSecret(secret);
        config.setToken(token);
        config.setAesKey(aesKey);
        DefaultApacheHttpClientBuilder http = DefaultApacheHttpClientBuilder.get();
        http.setConnectionRequestTimeout(5000);
        http.setConnectionTimeout(5000);
        http.setSoTimeout(10000);
        http.setHttpRequestRetryHandler((failure, count, context) -> false);
        config.setApacheHttpClientBuilder(http);
        return config;
    }

    @Bean
    @Conditional(Kf.class)
    WxCpCryptUtil wxCrypto(WxCpDefaultConfigImpl config) {
        return new WxCpCryptUtil(config);
    }

    @Bean
    @Conditional(Kf.class)
    WxCpKfService kfService(WxCpDefaultConfigImpl config) {
        // 4.8.0 的 execute 会重试 -1 并丢失错误码。直接走单次执行，保留 SDK 刷新 token 的逻辑。
        WxCpServiceImpl service = new WxCpServiceImpl() {
            @Override
            public <T, E> T execute(RequestExecutor<T, E> executor, String uri, E data) throws WxErrorException {
                return executeInternal(executor, uri, data, false);
            }
        };
        service.setWxCpConfigStorage(config);
        return service.getKfService();
    }
}
