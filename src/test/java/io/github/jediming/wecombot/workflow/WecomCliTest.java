package io.github.jediming.wecombot.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.jediming.wecombot.llm.ToolProcess;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

class WecomCliTest {
    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(1800000000L), ZoneOffset.UTC);
    private final JsonNode args = new ObjectMapper().createObjectNode().put("subject", "评审");

    @Test void signedRequestPrivateDirectoryAndCache() throws Exception {
        AtomicInteger count = new AtomicInteger();
        WecomCli cli = new WecomCli("fake", "bot", "test-secret", clock, request -> {
            count.incrementAndGet();
            assertThat(request.size()).isEqualTo(5);
            assertThat(request.path("bot_id").asText()).isEqualTo("bot");
            assertThat(request.path("bind_source").asInt()).isEqualTo(1);
            assertThat(request.path("time").asLong()).isEqualTo(1800000000L);
            assertThat(request.path("nonce").asText()).isNotEmpty();
            String input = "test-secretbot1800000000" + request.get("nonce").asText();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(UTF_8));
            assertThat(request.path("signature").asText()).isEqualTo(String.format("%064x", new java.math.BigInteger(1, digest)));
            return "{\"errcode\":0,\"token\":\"fake-access\"}";
        }, (argv, env) -> {
            assertThat(argv).containsExactly("fake", "meeting", "create", "--json", args.toString());
            assertThat(env.get("WECOM_CLI_ACCESS_TOKEN")).isEqualTo("fake-access");
            Path dir = Paths.get(env.get("WECOM_CLI_CONFIG_DIR"));
            assertThat(dir.getParent().toRealPath()).isEqualTo(Paths.get(System.getProperty("java.io.tmpdir")).toRealPath());
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir))).isEqualTo("rwx------");
            return "{\"errcode\":1,\"errmsg\":\"fake-access\\\\ntest-secret\"}";
        });
        for (int i = 0; i < 2; i++)
            assertThat(cli.run("meeting create", args).path("errmsg").asText()).contains("\n").doesNotContain("fake-access", "test-secret");
        assertThat(count.get()).isEqualTo(1);
    }

    @Test void failedExitStillReadsStdout() throws Exception {
        String result = ToolProcess.stdout(Arrays.asList("/bin/sh", "-c",
                "echo stderr >&2; echo '{\"errcode\":850003}'; exit 7"), Collections.singletonMap("FAKE", "true"));
        assertThat(result.trim()).isEqualTo("{\"errcode\":850003}");
    }

    @Test void noCredentialInException() {
        WecomCli cli = new WecomCli("fake", "bot", "test-secret", clock,
                body -> "{\"errcode\":0,\"token\":\"fake-access\"}",
                (cmd, env) -> { throw new IOException(env.get("WECOM_CLI_ACCESS_TOKEN")); });
        assertThatThrownBy(() -> cli.run("meeting create", args)).isInstanceOf(IOException.class)
                .hasNoCause().hasMessage(null);
    }
}
