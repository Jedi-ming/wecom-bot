package io.github.jediming.wecombot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只识别查询所需的 MySQL 词法子集；无法确定引用、嵌套或 LIMIT 的边界时直接拒绝。 */
final class ReadOnlySql {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern TOKEN = Pattern.compile(
            "\\s+|'(?:[^'\\\\]++|'')*+'|`[A-Za-z0-9_$\\p{L}]+`|[A-Za-z0-9_$\\p{L}]+|[(),.*=<>!+%/|&^-]");
    // 结果按字段名去除密钥，改了别名就认不出，所以直接不许查这类字段。
    private static final Pattern SECRET = Pattern.compile("(?i)(?:" + Redactor.PRIVATE + ")|^KEY$|^PASSENGER[0-9]*$|^CONTACTS?_");
    private static final Pattern SHOW = Pattern.compile("(FULL )?(TABLES|COLUMNS)|TABLE STATUS|INDEX|KEYS|CREATE TABLE");
    // 只放行查表结构用的元数据，不放行 PROCESSLIST 等。
    private static final Pattern METADATA = Pattern.compile("[.](TABLES|COLUMNS|STATISTICS)");
    private static final long MAX_SCAN_ROWS = 200_000, MAX_RANGE_ROWS = 5_000_000;
    private static final Set<String> FORBIDDEN = new HashSet<>(Arrays.asList(
            "MYSQL", "PERFORMANCE_SCHEMA", "SYS", "UNION", "INTO", "OUTFILE", "DUMPFILE",
            "FOR", "LOCK", "LOAD_FILE", "SLEEP", "BENCHMARK", "GET_LOCK", "RELEASE_LOCK", "RELEASE_ALL_LOCKS",
            "MASTER_POS_WAIT", "SOURCE_POS_WAIT", "WAIT_FOR_EXECUTED_GTID_SET",
            "INSERT", "REPLACE", "DELETE", "UPDATE", "DROP", "ALTER", "CREATE", "CALL", "SET", "GRANT",
            "TRUNCATE", "REVOKE", "HANDLER", "PROCEDURE", "ANALYZE", "KILL", "SHUTDOWN", "RESET", "FLUSH"));

    /** 大表没走索引就不执行。临时派生表不算，元数据表没有行数估计。 */
    static void checkPlan(String plan) throws IOException {
        JsonNode rows;
        try {
            rows = JSON.readTree(plan);
            if (rows == null || !rows.isArray() || rows.isEmpty()) throw new IOException();
        } catch (IOException invalid) {
            throw new ToolProcess.QueryError("未执行：执行计划格式异常，无法核对扫描行数。", true);
        }
        Map<String, Double> joined = new HashMap<>();
        for (JsonNode row : rows) {
            if (!row.has("type")) throw new ToolProcess.QueryError("未执行：执行计划格式异常，无法核对扫描行数。", true);
            boolean scan = "ALL".equals(row.path("type").asText()) || "index".equals(row.path("type").asText());
            if (scan && !row.path("table").asText().startsWith("<") && row.path("rows").asLong() > MAX_SCAN_ROWS)
                throw new ToolProcess.QueryError("未执行：" + row.path("table").asText() + " 会扫描约 " + row.path("rows").asLong()
                        + " 行。请先用 SHOW INDEX 查看索引，再加上索引字段的条件，或缩小时间范围。");
            if (row.path("rows").asLong() > MAX_RANGE_ROWS
                    || joined.merge(row.path("id").asText(), Math.max(1, row.path("rows").asDouble()), (a, b) -> a * b) > 1e10)
                throw new ToolProcess.QueryError("未执行：预计扫描的行数过多。请缩小时间范围，并检查每个 JOIN 是否都有关联条件。");
        }
    }

    static boolean autoLimited(String sql, String checked) {
        String original = sql.trim();
        if (original.endsWith(";")) original = original.substring(0, original.length()-1).trim();
        return checked.equals(original + " LIMIT 100");
    }

    static String check(String sql) {
        if (sql == null) throw new IllegalArgumentException("缺少 sql。");
        sql = sql.trim();
        if (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1).trim();
        if (sql.isEmpty() || sql.length() > 8192) throw new IllegalArgumentException("SQL 长度须为 1 至 8192 个字符。");
        if (sql.contains("--") || sql.contains("/*") || sql.contains("#"))
            throw new IllegalArgumentException("不允许 SQL 注释（--、/*、#）。");
        Matcher matcher = TOKEN.matcher(sql);
        List<String> outer = new ArrayList<>();
        int depth = 0, start = 0, limit = -1;
        String metadata = null, previous = "";
        while (start < sql.length()) {
            matcher.region(start, sql.length());
            if (!matcher.lookingAt()) throw new IllegalArgumentException(sql.charAt(start) == ';'
                    ? "只允许单条 SELECT，不能用分号拼接语句。" : "含不支持的字符或引号未闭合，字符串用单引号，不允许反斜杠。");
            start = matcher.end();
            String raw = matcher.group();
            if (raw.trim().isEmpty()) continue;
            String word = raw.replace("`", "").toUpperCase(Locale.ROOT);
            if (metadata != null) {
                metadata += word;
                if (!METADATA.matcher(metadata).matches() && !metadata.equals(".")) throw new IllegalArgumentException("information_schema 只允许 tables、columns、statistics。");
                if (metadata.length() > 1) metadata = null;
            } else if (word.equals("INFORMATION_SCHEMA")) {
                metadata = "";
            }
            boolean showCreate = word.equals("CREATE") && outer.size() == 1 && outer.get(0).equals("SHOW");
            if (!showCreate && FORBIDDEN.contains(word)) throw new IllegalArgumentException("只允许单条 SELECT 或只读元数据查询，禁止关键字 " + word + "。");
            if (!raw.startsWith("'") && SECRET.matcher(word).find()) throw new IllegalArgumentException("不允许查询隐私或密钥字段。");
            // UNION 或子查询里的 * 会给列换名，按字段名脱敏就认不出来了；COUNT(*) 不受影响。
            if (raw.equals("*") && depth > 0 && previous.matches("SELECT|DISTINCT|ALL|[,.]")) throw new IllegalArgumentException("子查询里不能用 *，请列出字段名。");
            previous = word;
            if (raw.equals(")") && --depth < 0) throw new IllegalArgumentException("多余的右括号。");
            if (depth == 0) {
                if (word.equals("LIMIT")) {
                    if (limit >= 0) throw new IllegalArgumentException("外层只能有一个 LIMIT。");
                    limit = matcher.start();
                }
                outer.add(raw.toUpperCase(Locale.ROOT));
            }
            if (raw.equals("(")) depth++;
        }
        if (metadata != null) throw new IllegalArgumentException("information_schema 后须指定允许的元数据表。");
        if (depth != 0) throw new IllegalArgumentException("缺少右括号。");
        if (outer.isEmpty()) throw new IllegalArgumentException("缺少 SQL 语句。");
        switch (outer.get(0)) {
            case "SHOW":
                if (!SHOW.matcher(String.join(" ", outer.subList(1, Math.min(3, outer.size())))).lookingAt())
                    throw new IllegalArgumentException("SHOW 只允许 TABLES、TABLE STATUS、COLUMNS、INDEX、KEYS 或 CREATE TABLE。");
                return sql;
            case "DESCRIBE":
                return sql;
            case "EXPLAIN":
                if (outer.size() < 2 || !outer.get(1).equals("SELECT")) throw new IllegalArgumentException("EXPLAIN 后只允许 SELECT。");
                return sql;
            case "SELECT":
                if (limit < 0) return sql + " LIMIT 100";
                Matcher tail = Pattern.compile("(?i)LIMIT\\s+(?:(\\d+)\\s*,\\s*)?(\\d+)(?:\\s+OFFSET\\s+(\\d+))?")
                        .matcher(sql.substring(limit));
                if (!tail.matches() || (tail.group(1) != null && tail.group(3) != null)) throw new IllegalArgumentException("LIMIT 只允许非负整数，可用 LIMIT 数量 OFFSET 偏移量。");
                long count;
                try {
                    count = Long.parseLong(tail.group(2));
                } catch (NumberFormatException overflow) {
                    throw new IllegalArgumentException("LIMIT 数量超出整数范围。");
                }
                String offset = tail.group(1) != null ? tail.group(1) : tail.group(3);
                if (offset != null && Long.parseLong(offset) > 10000)
                    throw new IllegalArgumentException("OFFSET 最大 10000，请改用主键或时间条件缩小范围。");
                return sql.substring(0, limit) + "LIMIT " + Math.min(100L, count)
                        + (offset == null ? "" : " OFFSET " + offset);
            default:
                throw new IllegalArgumentException("只允许单条 SELECT、DESCRIBE、EXPLAIN SELECT 或只读 SHOW。");
        }
    }
}
