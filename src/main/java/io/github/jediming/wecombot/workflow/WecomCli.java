package io.github.jediming.wecombot.workflow;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.llm.ToolProcess;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import com.fasterxml.jackson.databind.node.MissingNode;

import static java.nio.charset.StandardCharsets.UTF_8;

public final class WecomCli {
    private static final ObjectMapper JSON = new ObjectMapper().enable(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final String URL_CONFIG = "https://qyapi.weixin.qq.com/cgi-bin/aibot/cli/get_cli_config";

    interface Exchange { String post(ObjectNode request) throws Exception; }
    interface Command { String run(List<String> argv, Map<String, String> env) throws Exception; }

    private final String executable, botId, secret;
    private final Clock clock;
    private final Exchange exchange;
    private final Command command;
    private String token, directory;

    public WecomCli(String executable, String botId, String secret, Clock clock) {
        this(executable, botId, secret, clock, WecomCli::post, ToolProcess::stdout);
    }

    WecomCli(String executable, String botId, String secret, Clock clock, Exchange exchange, Command command) {
        this.executable = executable;
        this.botId = botId;
        this.secret = secret;
        this.clock = clock;
        this.exchange = exchange;
        this.command = command;
    }

    private static String post(ObjectNode request) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(URL_CONFIG).openConnection();
        try {
            http.setConnectTimeout(5000);
            http.setReadTimeout(10000);
            http.setInstanceFollowRedirects(false);
            http.setRequestMethod("POST");
            http.setRequestProperty("Content-Type", "application/json");
            http.setDoOutput(true);
            try (OutputStream out = http.getOutputStream()) {
                out.write(JSON.writeValueAsBytes(request));
            }
            try (InputStream in = http.getInputStream()) {
                return JSON.readTree(in).toString();
            }
        } finally {
            http.disconnect();
        }
    }

    private synchronized String access(String expired) throws Exception {
        if (token != null && !token.equals(expired)) return token;
        token = null;
        if (directory == null) {
            File dir = Files.createTempDirectory("wecom-bot-", PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------"))).toFile();
            dir.deleteOnExit();
            directory = dir.getAbsolutePath();
        }
        long time = clock.instant().getEpochSecond();
        String nonce = UUID.randomUUID().toString().replace("-", "");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest((secret + botId + time + nonce).getBytes(UTF_8));
        StringBuilder signature = new StringBuilder();
        for (byte b : digest) signature.append(String.format("%02x", b));
        ObjectNode request = JSON.createObjectNode().put("bot_id", botId).put("time", time).put("nonce", nonce)
                .put("signature", signature.toString()).put("bind_source", 1);
        JsonNode response = JSON.readTree(exchange.post(request));
        String value = response.path("token").textValue();
        if (code(response) != 0 || value == null || value.trim().isEmpty()) throw new IOException();
        token = value;
        return token;
    }

    static final int NO_CODE = Integer.MIN_VALUE;

    static int code(JsonNode response) {
        JsonNode value = response.path("errcode");
        if (value.isMissingNode()) value = response.at("/error/code");
        if (!value.isIntegralNumber() && !value.isTextual()) return NO_CODE;
        try { return Integer.parseInt(value.asText()); }
        catch (NumberFormatException invalid) { return NO_CODE; }
    }

    // 三路查询共用一次工具的时间预算，重查楼栋不重新计时。取消会中断 ToolProcess 的等待并关闭进程组。
    final class Queries implements AutoCloseable {
        private final ExecutorService pool = Executors.newFixedThreadPool(3);
        private final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        private final LongSupplier remaining;

        Queries(LongSupplier remaining) { this.remaining = remaining; }

        private long left() {
            return Math.min(remaining.getAsLong(), TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime()));
        }

        Future<JsonNode> submit(String method, JsonNode args) {
            return pool.submit(() -> left() <= 0 ? null : run(method, args, () -> left() > 0));
        }

        JsonNode await(Future<JsonNode> task) {
            try {
                JsonNode result = task.get(Math.max(0, left()), TimeUnit.MILLISECONDS);
                if (result != null) return result;
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException failed) {
                if (failed.getCause() instanceof Error) throw (Error) failed.getCause();
            }
            task.cancel(true);
            return MissingNode.getInstance();
        }

        @Override public void close() { pool.shutdownNow(); }
    }

    JsonNode run(String method, JsonNode args) throws IOException {
        return run(method, args, () -> true);
    }

    JsonNode run(String method, JsonNode args, BooleanSupplier current) throws IOException {
        try {
            List<String> argv = new ArrayList<>();
            argv.add(executable);
            Collections.addAll(argv, method.split(" "));
            argv.add("--json");
            argv.add(args.toString());
            String expired = null;
            for (int attempt = 0; ; attempt++) {
                String access = access(expired);
                Map<String, String> env = new HashMap<>();
                env.put("WECOM_CLI_CONFIG_DIR", directory);
                env.put("WECOM_CLI_ACCESS_TOKEN", access);
                // 换令牌可能耗时，重试也必须在实际发出命令前再检查一次。
                if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) return null;
                String stdout = command.run(argv, env);
                JsonNode response = JSON.readTree(stdout);
                if (response == null || !response.isObject()) throw new IOException();
                if (code(response) == 853004) {
                    if (attempt == 0) {
                        expired = access;
                        continue;
                    }
                    synchronized (this) {
                        if (access.equals(token)) token = null;
                    }
                }
                ObjectNode result = (ObjectNode) response;
                JsonNode error = response.path("error");
                if (error.isObject()) {
                    if (!result.hasNonNull("errmsg")) result.set("errmsg", error.get("message"));
                    if (!result.hasNonNull("help_message")) result.set("help_message", error.get("help_message"));
                }
                for (String key : Arrays.asList("help_message", "errmsg")) {
                    if (result.path(key).isTextual()) result.put(key, result.get(key).asText()
                            .replace(access, "[已删除]").replace(secret, "[已删除]").replace("\\n", "\n")
                            .replaceAll("(?i)\\s*\\(callid\\s*:[^)]*\\)", "").trim());
                }
                return response;
            }
        } catch (Exception failure) {
            // Jackson 异常和子进程异常可能带原始报文。
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IOException();
        }
    }
}
