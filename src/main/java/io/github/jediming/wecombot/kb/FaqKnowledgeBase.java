package io.github.jediming.wecombot.kb;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

@Component
public class FaqKnowledgeBase implements KnowledgeBase {
    private static final String SELECT_ENABLED_SQL =
            "SELECT id, question, answer FROM kb_faq WHERE enabled = 1";
    private static final double ANSWER_WEIGHT = 0.2;

    private final JdbcTemplate jdbcTemplate;

    public FaqKnowledgeBase(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<KbEntry> search(String query, int limit) {
        if (query == null || limit <= 0) {
            return Collections.emptyList();
        }
        int[] queryCodePoints = normalizeToCodePoints(query);
        if (queryCodePoints.length == 0) {
            return Collections.emptyList();
        }

        int gramSize = queryCodePoints.length == 1 ? 1 : 2;
        Set<String> queryGrams = extractGrams(queryCodePoints, gramSize);
        if (queryGrams.isEmpty()) {
            return Collections.emptyList();
        }

        // shortcut: 每次全表扫描，超过几千条时改用 MySQL 全文索引
        List<KbEntry> all = jdbcTemplate.query(
                SELECT_ENABLED_SQL,
                (rs, rowNum) -> new KbEntry(
                        rs.getLong("id"),
                        rs.getString("question"),
                        rs.getString("answer")));

        List<ScoredEntry> scored = new ArrayList<ScoredEntry>();
        for (KbEntry entry : all) {
            double score = scoreEntry(entry, queryGrams, gramSize);
            if (score > 0.0) {
                scored.add(new ScoredEntry(entry, score));
            }
        }

        if (scored.isEmpty()) {
            return Collections.emptyList();
        }

        scored.sort(new Comparator<ScoredEntry>() {
            @Override
            public int compare(ScoredEntry a, ScoredEntry b) {
                int byScore = Double.compare(b.score, a.score);
                if (byScore != 0) {
                    return byScore;
                }
                return Long.compare(a.entry.id, b.entry.id);
            }
        });

        int resultSize = Math.min(limit, scored.size());
        List<KbEntry> result = new ArrayList<KbEntry>(resultSize);
        for (int i = 0; i < resultSize; i++) {
            result.add(scored.get(i).entry);
        }
        return result;
    }

    private static double scoreEntry(KbEntry entry, Set<String> queryGrams, int gramSize) {
        int[] qCodePoints = normalizeToCodePoints(entry.question);
        int[] aCodePoints = normalizeToCodePoints(entry.answer);

        Set<String> qGrams = extractGrams(qCodePoints, gramSize);
        Set<String> aGrams = extractGrams(aCodePoints, gramSize);

        int qHits = countOverlap(queryGrams, qGrams);
        int aHits = countOverlap(queryGrams, aGrams);
        if (qHits == 0 && aHits == 0) {
            return 0.0;
        }

        double qScore = qHits == 0 ? 0.0 : (2.0 * qHits) / (queryGrams.size() + qGrams.size());
        double aScore = aHits == 0 ? 0.0 : ((double) aHits) / queryGrams.size();
        return qScore + ANSWER_WEIGHT * aScore;
    }

    private static int[] normalizeToCodePoints(String text) {
        if (text == null || text.isEmpty()) {
            return new int[0];
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int[] buffer = new int[lower.length()];
        int count = 0;
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                buffer[count++] = cp;
            }
        }
        int[] result = new int[count];
        System.arraycopy(buffer, 0, result, 0, count);
        return result;
    }

    private static Set<String> extractGrams(int[] codePoints, int n) {
        if (codePoints.length < n) {
            return Collections.emptySet();
        }
        Set<String> grams = new HashSet<String>();
        for (int i = 0; i <= codePoints.length - n; i++) {
            grams.add(new String(codePoints, i, n));
        }
        return grams;
    }

    private static int countOverlap(Set<String> queryGrams, Set<String> docGrams) {
        if (queryGrams.isEmpty() || docGrams.isEmpty()) {
            return 0;
        }
        int hits = 0;
        for (String gram : queryGrams) {
            if (docGrams.contains(gram)) {
                hits++;
            }
        }
        return hits;
    }

    private static final class ScoredEntry {
        final KbEntry entry;
        final double score;

        ScoredEntry(KbEntry entry, double score) {
            this.entry = entry;
            this.score = score;
        }
    }
}
