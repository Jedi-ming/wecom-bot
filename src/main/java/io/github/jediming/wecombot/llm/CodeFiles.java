package io.github.jediming.wecombot.llm;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.FileVisitResult.*;

/** 只读配置目录下的源码，不跟随目录或文件链接。 */
final class CodeFiles {
    private static final Pattern SOURCE = Pattern.compile(".+\\.(java|xml|md|sql|vue|ts|js)");
    private static final Pattern SENSITIVE = Pattern.compile("(?i)secret|credential|password|passwd|token|bootstrap|application|[.]env");

    private static boolean readable(Path path) {
        String name = path.getFileName().toString();
        return SOURCE.matcher(name).matches() && (name.endsWith(".java") || !SENSITIVE.matcher(name).find());
    }

    private final Path root;
    private final long deadline;

    CodeFiles(String project, long remaining) throws IOException {
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(10000, remaining));
        root = Paths.get(project).toRealPath();
        if (!Files.isDirectory(root)) throw new IllegalArgumentException();
    }

    private static boolean skipped(Path name) {
        String s = name.toString();
        return ".git".equalsIgnoreCase(s) || "target".equalsIgnoreCase(s) || "node_modules".equalsIgnoreCase(s);
    }

    private Path resolve(String relative) throws IOException {
        Path path = Paths.get(relative);
        if (path.isAbsolute()) throw new IllegalArgumentException();
        Path cursor = root;
        for (Path part : path) {
            cursor = cursor.resolve(part);
            if ("..".equals(part.toString()) || skipped(part) || Files.isSymbolicLink(cursor))
                throw new IllegalArgumentException();
        }
        Path real = cursor.toRealPath();
        if (!real.startsWith(root)) throw new IllegalArgumentException();
        return real;
    }

    private BufferedReader open(Path file) throws IOException {
        if (!readable(file) ||
                !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root))
            throw new IllegalArgumentException();
        return new BufferedReader(new InputStreamReader(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), UTF_8));
    }

    String read(String file, int start, int end) throws IOException {
        if (start < 1 || end < start) throw new IllegalArgumentException();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = open(resolve(file))) {
            for (int n = 1; n <= end && n - start < 400; n++) {
                checkTime();
                String line = reader.readLine();
                if (line == null) break;
                if (n >= start) out.append(n).append(": ").append(line).append('\n');
                if (out.length() > ToolProcess.RESULT_CHARS) break;
            }
        }
        return out.toString();
    }

    String grep(String pattern, String path) throws IOException {
        if (pattern.length() > 1000 || pattern.matches(".*\\([^()]*[+*][^()]*\\)[+*].*"))
            throw new IllegalArgumentException();
        Pattern regex = Pattern.compile(pattern);
        Path base = resolve(path);
        StringBuilder out = new StringBuilder();
        Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
            int hits;
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                checkTime();
                return !dir.equals(root) && skipped(dir.getFileName()) ? SKIP_SUBTREE : CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkTime();
                if (!attrs.isRegularFile() || !readable(file)) {
                    if (file.equals(base)) throw new IllegalArgumentException();
                    return CONTINUE;
                }
                try (BufferedReader reader = open(file)) {
                    int n = 0;
                    String line;
                    while ((line = reader.readLine()) != null) {
                        checkTime();
                        n++;
                        if (regex.matcher(new TimedText(line)).find()) {
                            out.append(root.relativize(file)).append(':').append(n).append(": ").append(line).append('\n');
                            if (++hits >= 80 || out.length() > ToolProcess.RESULT_CHARS) return TERMINATE;
                        }
                    }
                } catch (StackOverflowError pathologicalPattern) {
                    throw new IllegalArgumentException();
                }
                return CONTINUE;
            }
        });
        return out.toString();
    }

    static final class Deadline extends RuntimeException {}

    private void checkTime() {
        if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) throw new Deadline();
    }

    // Matcher 不响应 interrupt。回溯时每次取字符都核对同一截止时间。
    private final class TimedText implements CharSequence {
        final String text;
        TimedText(String text) { this.text = text; }
        public int length() { checkTime(); return text.length(); }
        public char charAt(int i) { checkTime(); return text.charAt(i); }
        public CharSequence subSequence(int from, int to) { return new TimedText(text.substring(from, to)); }
        public String toString() { return text; }
    }
}
