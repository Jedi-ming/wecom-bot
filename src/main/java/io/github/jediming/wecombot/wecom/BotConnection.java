package io.github.jediming.wecombot.wecom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.websocket.*;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

import static java.util.concurrent.TimeUnit.SECONDS;

/** 每次握手有独立的 Endpoint、连接标识和响应表，旧回调不能影响下一条连接。 */
final class BotConnection {
    private static final Logger LOG = LoggerFactory.getLogger(BotConnection.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI ADDRESS = URI.create("wss://openws.work.weixin.qq.com");
    private static final int TIMEOUT = 10;
    private final WebSocketContainer client;
    private final ScheduledExecutorService timer;
    private final String botId, secret;
    private final BiConsumer<String, JsonNode> callback;
    private volatile Link active;
    private boolean stopped;
    private int backoff = 1;
    private ScheduledFuture<?> reconnect;

    BotConnection(WebSocketContainer client, ScheduledExecutorService timer, String botId, String secret,
                  BiConsumer<String, JsonNode> callback) {
        this.client = client;
        this.timer = timer;
        this.botId = botId;
        this.secret = secret;
        this.callback = callback;
    }

    synchronized void start() {
        if (!stopped && reconnect == null) reconnect = timer.schedule(this::connect, 0, SECONDS);
    }

    private void connect() {
        Link link = new Link();
        synchronized (this) {
            if (stopped || active != null) return;
            active = link;
        }
        try {
            // Tomcat 的 wss 客户端默认使用 JVM 信任库并启用 HTTPS 主机名校验。禁止重定向。
            ClientEndpointConfig config = ClientEndpointConfig.Builder.create().build();
            config.getUserProperties().put("org.apache.tomcat.websocket.MAX_REDIRECTIONS", "0");
            config.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 10000L);
            client.connectToServer(link, config, ADDRESS);
        } catch (Exception failure) {
            disconnect(link, "CONNECT_FAILED", false, false);
        }
    }

    Link current() {
        Link link = active;
        return link != null && link.subscribed ? link : null;
    }

    void close() {
        Link link;
        synchronized (this) {
            stopped = true;
            if (reconnect != null) reconnect.cancel(false);
            link = active;
        }
        if (link != null) disconnect(link, null, false, true);
    }

    private void disconnect(Link link, String error, boolean rejected, boolean stop) {
        synchronized (this) {
            if (active != link) return;
            active = null;
            if (error != null) LOG.error("[ALERT] conversation=0 code={}", error);
            if (link.heartbeat != null) link.heartbeat.cancel(false);
            stopped |= stop;
            if (!stopped) {
                reconnect = timer.schedule(this::connect, rejected ? 60 : backoff, SECONDS);
                backoff = Math.min(60, backoff * 2);
            }
        }
        link.pending.values().forEach(f -> f.completeExceptionally(new IllegalStateException()));
        closeSession(link.session);
    }

    private static void closeSession(Session session) {
        try {
            if (session != null && session.isOpen()) session.close();
        } catch (IOException | RuntimeException failure) {
            LOG.error("[ALERT] conversation=0 code=CLOSE_FAILED");
        }
    }

    static ObjectNode frame(String command, String req) {
        ObjectNode frame = JSON.createObjectNode().put("cmd", command);
        frame.putObject("headers").put("req_id", req);
        return frame;
    }

    final class Link extends Endpoint {
        final String id = UUID.randomUUID().toString();
        private final ConcurrentMap<String, CompletableFuture<Long>> pending = new ConcurrentHashMap<>();
        // 没等到确认的进度帧。它与最终帧共用 req_id，迟到的确认不能算作最终帧成功。
        private final ConcurrentMap<String, CompletableFuture<Long>> late = new ConcurrentHashMap<>();
        // 已登记但还没写网络的请求。断线会先让等待失败，不能只靠异常类型判断写没写。
        private final Set<String> unwritten = ConcurrentHashMap.newKeySet();
        private volatile Session session;
        private volatile boolean subscribed;
        private ScheduledFuture<?> heartbeat;

        @Override public void onOpen(Session socket, EndpointConfig config) {
            session = socket;
            if (active != this) {
                closeSession(socket);
                return;
            }
            socket.setMaxTextMessageBufferSize(1024 * 1024);
            socket.addMessageHandler(String.class, (MessageHandler.Whole<String>) this::receive);
            control(true);
        }

        private void control(boolean subscribe) {
            if (active != this) return;
            String req = UUID.randomUUID().toString();
            ObjectNode request = frame(subscribe ? "aibot_subscribe" : "ping", req);
            if (subscribe) request.putObject("body").put("bot_id", botId).put("secret", secret);
            if (!subscribe) schedulePing();
            request(req, request).whenComplete((code, failure) -> {
                if (failure != null || code != 0) {
                    disconnect(this, (subscribe ? "SUBSCRIBE_" : "PING_") + (code == null ? "UNKNOWN" : code),
                            subscribe && code != null, false);
                    return;
                }
                if (subscribe) {
                    synchronized (BotConnection.this) {
                        if (active != this) return;
                        subscribed = true;
                        backoff = 1;
                        LOG.info("智能机器人已连接");
                        schedulePing();
                    }
                }
            });
        }

        private void schedulePing() {
            synchronized (BotConnection.this) {
                if (active == this) heartbeat = timer.schedule(() -> control(false), 30, SECONDS);
            }
        }

        private void receive(String raw) {
            if (active != this) return;
            try {
                JsonNode frame = JSON.readTree(raw);
                String command = frame.path("cmd").asText();
                if (!frame.has("cmd") && frame.path("errcode").isIntegralNumber()) {
                    String req = frame.at("/headers/req_id").asText();
                    long code = frame.get("errcode").longValue();
                    CompletableFuture<Long> response = pending.get(req);
                    if (response == null || !response.complete(code)) {
                        CompletableFuture<Long> second = late.get(req);
                        if (second != null) second.complete(code);
                    }
                } else if ("aibot_event_callback".equals(command)) {
                    if ("disconnected_event".equals(frame.at("/body/event/eventtype").asText())) {
                        disconnect(this, "DISCONNECTED_EVENT", false, true);
                    }
                } else if ("aibot_msg_callback".equals(command) && !frame.path("body").has("compat_info")) {
                    callback.accept(id, frame);
                }
            } catch (IOException | RuntimeException invalid) {
                LOG.error("[ALERT] conversation=0 code=INVALID_CALLBACK");
            }
        }

        // 只有写帧串行，等待确认时不占用写锁，也不占用心跳或接收线程。
        private synchronized CompletableFuture<Long> request(String req, ObjectNode frame) {
            CompletableFuture<Long> response = new CompletableFuture<>();
            unwritten.add(req);
            if (active != this || pending.putIfAbsent(req, response) != null) {
                response.completeExceptionally(new IllegalStateException());
                return response;
            }
            try {
                ScheduledFuture<?> deadline = timer.schedule(() -> {
                    response.completeExceptionally(new TimeoutException());
                }, TIMEOUT, SECONDS);
                response.whenComplete((code, failure) -> {
                    deadline.cancel(false);
                    pending.remove(req, response);
                });
                if (active != this) throw new IllegalStateException();
                unwritten.remove(req);
                session.getBasicRemote().sendText(frame.toString());
            } catch (IOException | RuntimeException failure) {
                pending.remove(req, response);
                response.completeExceptionally(new IllegalStateException());
            }
            return response;
        }

        boolean pending(String req) { return pending.containsKey(req); }

        void progress(String req, ObjectNode frame) {
            request(req, frame).whenComplete((code, failure) -> {
                if (failure instanceof TimeoutException || failure instanceof CancellationException)
                    late.put(req, new CompletableFuture<>());
            });
        }

        // 进度与收尾共用 req_id。get 返回与 whenComplete 清理之间可能有竞态，
        // 所以在允许写最终帧之前按 future 身份再移除一次。
        void awaitProgress(String req) {
            CompletableFuture<Long> response = pending.get(req);
            if (response == null) return;
            try {
                response.get(TIMEOUT, SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException();
            } catch (ExecutionException | TimeoutException ignored) {
                // 进度未确认不影响最终回复。
            } finally {
                response.cancel(false);
                pending.remove(req, response);
            }
        }

        void send(String req, ObjectNode frame) {
            CompletableFuture<Long> second = late.get(req);
            if (second != null && second.isDone()) second = null;
            CompletableFuture<Long> response = request(req, frame);
            try {
                long code = response.get(TIMEOUT, SECONDS);
                if (second != null) {
                    // 进度帧的确认还没到，先到的这个可能是它的；稍等第二个，等不到再按第一个算。
                    try { code = second.get(TIMEOUT, SECONDS); } catch (TimeoutException onlyOne) { /* 进度确认已丢失 */ }
                }
                if (code != 0) throw new WecomGateway.Rejected(code, false);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException();
            } catch (ExecutionException | TimeoutException unknown) {
                if (unwritten.contains(req)) throw new NotWritten();
                throw new IllegalStateException();
            } finally {
                response.cancel(false);
                late.remove(req);
                unwritten.remove(req);
            }
        }

        @Override public void onClose(Session socket, CloseReason reason) {
            disconnect(this, reason.getCloseCode().getCode() == 1009 ? "FRAME_TOO_LARGE" : "SOCKET_CLOSED",
                    false, false);
        }

        @Override public void onError(Session socket, Throwable failure) {
            disconnect(this, "SOCKET_ERROR", false, false);
        }
    }

    /** 确定还没有写到网络，可以放心换一条连接重发。 */
    static final class NotWritten extends IllegalStateException {}
}
