package io.github.jediming.wecombot.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 一组受监护的子进程，数据库 MCP 可连续处理多次请求。 */
public final class ToolProcess implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static final String PARSE_HINT = "SQL 解析器不支持这种写法，请拆成更简单的语句";
    static final int RESULT_CHARS = 30000;
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_MS = 20000;
    private static final Pattern CONNECTION = Pattern.compile(
            "(?i)ECONNRESET|ECONNREFUSED|PROTOCOL_CONNECTION_LOST|connection is in closed state");
    private static final Pattern SQL_ERROR = Pattern.compile(
            "(?i)Unknown column '[\\w.$\\p{L}]{1,100}'|Table '[\\w.$\\p{L}]{1,150}' doesn't exist"
            + "|You have an error in your SQL syntax|Column '[\\w.$\\p{L}]{1,100}' in '[a-z ]{1,40}' is ambiguous"
            + "|only_full_group_by|Every derived table must have its own alias"
            + "|(?:incorrect|invalid) (?:date|datetime|integer) value|FUNCTION [\\w.]{1,150} does not exist"
            + "|Invalid use of group function|Query execution was interrupted, maximum statement execution time exceeded");

    static final class QueryError extends IOException {
        final boolean discard;
        QueryError(String message) { this(message, false); }
        QueryError(String message, boolean discard) {
            super(message);
            this.discard = discard;
        }
    }
    private static final class Disconnected extends IOException {}
    private static final class TimedOut extends IOException {}

    // 监护进程独占 Java 的 stdin，转发到独立管道。即使子进程不读、Java 被强杀，
    // 也能看到 EOF。非阻塞写避免卡在已满的子进程管道，进程组覆盖 npx/node 后代。
    private static final String SUPERVISE =
            "use POSIX qw(setpgid); use Fcntl qw(F_SETFL O_NONBLOCK); " +
            "my $mcp = shift; my ($pid,$stop); pipe(my $r,my $w) or exit 125; " +
            "$SIG{TERM} = sub { $stop = 1 }; $SIG{CHLD} = sub { $stop = 1 }; " +
            "$pid = fork; exit 125 unless defined $pid; " +
            "if (!$pid) { setpgid(0,0) or exit 125; close $w; open(STDIN,'<&',$r) or exit 125; " +
            "close $r; exec {$ARGV[0]} @ARGV; exit 126; } " +
            "setpgid($pid,$pid); close $r; close STDOUT; close STDERR; $SIG{PIPE}='IGNORE'; " +
            "fcntl($w,F_SETFL,O_NONBLOCK) or $stop=1; close $w unless $mcp; my $buf=''; " +
            "while (!$stop) { my ($a,$b)=('',''); vec($a,0,1)=1; vec($b,fileno($w),1)=1 if length $buf; " +
            "next unless select($a,$b,undef,0.1)>0; " +
            "if (vec($a,0,1)) { last unless sysread(STDIN,my $chunk,8192); $buf.=$chunk; last if length($buf)>1048576; } " +
            "if (length($buf) && vec($b,fileno($w),1)) { my $n=syswrite($w,$buf); " +
            "next if !defined($n) && $!{EAGAIN}; last unless $n; substr($buf,0,$n,''); } } " +
            "kill 9,-$pid; waitpid($pid,0); exit($? ? 1 : 0);";

    private final Process process;
    private final Reader in;
    private final Writer out;
    private int id;

    private ToolProcess(List<String> command, boolean mcp) throws IOException {
        this(command, mcp, Collections.emptyMap());
    }

    private ToolProcess(List<String> command, boolean mcp, Map<String, String> env) throws IOException {
        List<String> argv = new ArrayList<>(Arrays.asList("/usr/bin/perl", "-e", SUPERVISE, "--", mcp ? "1" : "0"));
        argv.addAll(command);
        ProcessBuilder builder = new ProcessBuilder(argv);
        builder.environment().putAll(env);
        if (mcp || !env.isEmpty()) builder.redirectError(new File("/dev/null"));
        process = builder.start();
        in = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8));
        out = new OutputStreamWriter(process.getOutputStream(), UTF_8);
    }

    @Override public void close() {
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static <T> FutureTask<T> start(Callable<T> work) {
        FutureTask<T> task = new FutureTask<>(work);
        Thread io = new Thread(task, "bot-tool-stdio");
        io.setDaemon(true);
        io.start();
        return task;
    }

    private static <T> T timed(Callable<T> work, long deadline) throws Exception {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new TimeoutException();
        FutureTask<T> task = start(work);
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof TimedOut) throw new TimeoutException();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failure;
        } finally {
            task.cancel(true);
        }
    }

    private static long deadline(long remaining) throws TimeoutException {
        long timeout = Math.min(MAX_MS, remaining);
        if (timeout <= 250) throw new TimeoutException();
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout - Math.min(1000, timeout / 10));
    }

    interface Query<T> { T run(ToolProcess mcp) throws IOException; }

    static final class Database implements AutoCloseable {
        private final String command;
        private final Clock clock;
        private final ReentrantLock queue = new ReentrantLock(true);
        private ToolProcess current;
        private long lastUse;
        private volatile boolean closed;

        Database(String command, Clock clock) {
            this.command = command;
            this.clock = clock;
        }

        <T> T execute(LongSupplier remaining, Query<T> query) throws Exception {
            if (!queue.tryLock(remaining.getAsLong(), TimeUnit.MILLISECONDS)) throw new TimeoutException();
            try {
                long end = deadline(remaining.getAsLong());
                if (current != null && (!current.process.isAlive() || clock.millis() - lastUse > 300000)) discard();
                for (int attempt = 0; ; attempt++) {
                    if (closed) throw new IOException();
                    try {
                        if (current == null) current = new ToolProcess(Collections.singletonList(command), true);
                        ToolProcess connection = current;
                        return timed(() -> {
                            if (connection.id == 0) connection.initialize();
                            return query.run(connection);
                        }, end);
                    } catch (QueryError sql) {
                        if (sql.discard) discard();
                        throw sql;
                    } catch (Exception failed) {
                        discard();
                        if (!(failed instanceof Disconnected) || attempt != 0) throw failed;
                    }
                }
            } finally {
                lastUse = clock.millis();
                queue.unlock();
            }
        }

        private void discard() {
            if (current != null) current.close();
            current = null;
        }

        @Override public void close() {
            closed = true;
            queue.lock();
            try { discard(); } finally { queue.unlock(); }
        }
    }

    static String run(List<String> command, String tool, ObjectNode precheck, ObjectNode args, long remainingMs) throws Exception {
        long end = deadline(remainingMs);
        try (ToolProcess group = new ToolProcess(command, tool != null)) {
            return timed(() -> {
                if (tool == null) return group.logs();
                group.initialize();
                if (precheck != null) ReadOnlySql.checkPlan(group.call(tool, precheck, true).text);
                return group.call(tool, args, false).text;
            }, end);
        }
    }

    // 官方 CLI 即使失败也把可判定的业务错误写到 stdout。
    public static String stdout(List<String> command, Map<String, String> env) throws Exception {
        long end = deadline(MAX_MS);
        try (ToolProcess group = new ToolProcess(command, false, env)) {
            return timed(() -> {
                String result = drain(group.in, MAX_FRAME);
                group.process.waitFor();
                if (result.length() == MAX_FRAME) throw new IOException();
                return result;
            }, end);
        }
    }

    private static String drain(Reader reader, int max) throws IOException {
        StringBuilder value = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = reader.read(buf)) != -1) value.append(buf, 0, Math.min(n, max - value.length()));
        return value.toString();
    }

    private String logs() throws Exception {
        FutureTask<String> stderr = start(() -> drain(new InputStreamReader(process.getErrorStream(), UTF_8), 8192));
        String result = drain(in, MAX_FRAME);
        if (process.waitFor() == 0) return result;
        String error = stderr.get().toLowerCase(Locale.ROOT);
        if (error.contains("logstorenotexist") || error.contains("logstore does not exist") || error.contains("logstorenotfound"))
            throw new QueryError("日志库不存在，请核对 source。");
        if (error.contains("indexnotexist") || error.contains("no index") || error.contains("index is not enabled")
                || error.contains("index not enabled") || error.contains("index does not exist") || error.contains("index is not created")
                || error.contains("indexnotenabled") || error.contains("index is not set"))
            throw new QueryError("没有开启索引，请改用已索引字段。");
        if (error.contains("syntax") || error.contains("invalidquery") || error.contains("invalid query") || error.contains("parse failed")
                || error.contains("parse error")) throw new QueryError("查询语法错误，请检查 SLS 语法。");
        throw new IOException();
    }

    private void initialize() throws IOException {
        ObjectNode init = request("initialize").put("id", ++id);
        ObjectNode params = init.putObject("params").put("protocolVersion", "2024-11-05");
        params.putObject("capabilities");
        params.putObject("clientInfo").put("name","wecom-bot").put("version","1");
        send(out, init);
        if (!"2024-11-05".equals(receive(in, id).path("protocolVersion").textValue())) throw new IOException();
        ObjectNode ready = request("notifications/initialized");
        ready.putObject("params");
        send(out, ready);
    }

    static final class Result {
        final String text;
        final JsonNode rows;

        Result(String text, JsonNode rows) {
            this.text = text;
            this.rows = rows;
        }
    }

    Result sql(String sql, boolean plan) throws IOException {
        return call("mysql_query", JSON.createObjectNode().put("sql", sql), plan);
    }

    private static IOException error(String error) {
        String lower = error.toLowerCase(Locale.ROOT);
        if (lower.contains("parsing failed")) return new QueryError(PARSE_HINT);
        Matcher known = SQL_ERROR.matcher(error);
        if (known.find()) return new QueryError("SQL 错误：" + known.group(),
                lower.contains("maximum statement execution time exceeded"));
        if (lower.contains("etimedout") || lower.contains("timeout") || lower.contains("timed out") || lower.contains("超时"))
            return new TimedOut();
        if (CONNECTION.matcher(error).find()) return new Disconnected();
        if (lower.contains("syntax") || lower.contains("sql error") || lower.contains("sql 错误")
                || lower.contains("ambiguous") || lower.contains("unknown table") || lower.contains("unknown column"))
            return new QueryError("SQL 错误，请检查表、字段和语法。");
        return new IOException();
    }

    private Result call(String tool, ObjectNode args, boolean firstOnly) throws IOException {
        ObjectNode call = request("tools/call").put("id", ++id);
        call.putObject("params").put("name", tool).set("arguments", args);
        send(out, call);
        JsonNode result = receive(in, id);
        if (!result.path("content").isArray()) throw new IOException();
        StringBuilder value = new StringBuilder();
        JsonNode rows = null;
        for (JsonNode item : result.path("content")) {
            if (!"text".equals(item.path("type").textValue()) || !item.path("text").isTextual()) continue;
            if (value.length() > 0) value.append('\n');
            String text = item.get("text").textValue();
            value.append(text);
            // 只判断完整的 MCP 文本块，不能把正文的一行或计数说明当作结果数组。
            if (!firstOnly && rows == null && "mysql_query".equals(tool) && text.trim().startsWith("[")) {
                try {
                    JsonNode data = JSON.readTree(text);
                    if (data.isArray()) rows = data;
                } catch (IOException plainText) { /* 普通文本 */ }
            }
            if (firstOnly && !result.path("isError").asBoolean(false)) break;
        }
        if (result.path("isError").asBoolean(false)) throw error(value.toString());
        if ("mysql_query".equals(tool) && value.length() == 0) throw new IOException();
        return new Result(value.toString(), rows);
    }

    private static ObjectNode request(String method) {
        return JSON.createObjectNode().put("jsonrpc", "2.0").put("method", method);
    }

    private static void send(Writer out, JsonNode msg) throws IOException {
        out.write(msg.toString());
        out.write('\n');
        out.flush();
    }

    private static JsonNode receive(Reader in, int id) throws IOException {
        while (true) {
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != '\n') {
                if (c == -1 || line.length() >= MAX_FRAME) throw new IOException();
                line.append((char)c);
            }
            JsonNode message = JSON.readTree(line.toString());
            if (message == null || !"2.0".equals(message.path("jsonrpc").textValue())) throw new IOException();
            if (!message.has("id") && message.path("method").isTextual()) continue;
            if (!message.path("id").isIntegralNumber() || message.path("id").asLong() != id) throw new IOException();
            if (message.has("error")) throw error(message.at("/error/message").asText());
            if (!message.path("result").isObject()) throw new IOException();
            return message.get("result");
        }
    }
}
