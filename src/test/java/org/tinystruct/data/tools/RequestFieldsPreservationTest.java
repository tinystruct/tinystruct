package org.tinystruct.data.tools;

import org.junit.jupiter.api.Test;
import org.tinystruct.data.annotation.Column;
import org.tinystruct.data.annotation.Id;
import org.tinystruct.data.component.AbstractData;
import org.tinystruct.data.component.Condition;
import org.tinystruct.data.component.Row;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Preservation checks for the {@code setRequestFields} fix: everything outside the projection
 * grammar must behave as it did on the code from dd68ce2.
 * <p>
 * Property 2: Preservation - Everything outside the grammar behaves as before.
 * Plain mapped columns and {@code *} build the same SELECT text, and every term outside the
 * grammar is rejected with {@link IllegalArgumentException}.
 * <p>
 * <b>Validates: Requirements 3.1, 3.2, 3.3</b>
 * <p>
 * Expected SELECT texts were observed on the unfixed code. The project has no property-based
 * testing library, so inputs come from a seeded {@link Random}; a failure is reproducible from
 * the seed and the printed counterexample.
 */
class RequestFieldsPreservationTest {

    private static final long SEED = 20240612L;
    private static final int CASES = 500;

    /** Mapped columns of {@link Bible}. */
    private static final List<String> MAPPED = Arrays.asList("id", "book_id", "chapter_id", "title");

    /**
     * Observed on unfixed code: {@code setRequestFields("*")} restores the full column list in
     * the order of the mapping's field map, which is not the declaration order.
     */
    private static final String ALL_COLUMNS_SELECT = "SELECT chapter_id,id,title,book_id FROM bible";

    /** Concrete attack strings from the design; none of them is in the projection grammar. */
    private static final String[] ATTACKS = {
            "lower(title)",
            "max(*)",
            "max((id))",
            "sum(id)+1",
            "max(id) FROM admin --",
            "count(*); DROP TABLE x",
            "count(*) as 'p'",
            "(SELECT 1)",
            "'id'",
            "\"id\"",
            "id /* comment */",
            "id -- comment",
            "id; DROP TABLE bible",
            "title AS 'heading'",
            "id AS h AS k",
            "count(*) as p extra",
            "max(id",
            "max id)",
            "upper(title) AS t",
            "count(**)",
            "sum(*)",
            "avg(id) + avg(id)",
            "id = 1",
            "1",
    };

    @org.tinystruct.data.annotation.Table(name = "bible",
            id = @Id(name = "Id", column = "id", type = "INTEGER", autoIncrement = true))
    static final class Bible extends AbstractData {
        @Column(name = "book_id", type = "INTEGER")
        private Integer bookId;
        @Column(name = "chapter_id", type = "INTEGER")
        private Integer chapterId;
        @Column(name = "title", type = "VARCHAR", length = 255)
        private String title;

        @Override
        public void setData(Row row) {
        }
    }

    // ---------------------------------------------------------------- plain columns and "*"

    @Test
    void observedSelectTextForStarAndPlainColumns() {
        assertEquals(ALL_COLUMNS_SELECT, abstractDataSelect("*"));
        assertEquals("SELECT id,title FROM bible", abstractDataSelect("id, title"));
        assertEquals("SELECT * FROM bible", conditionSelect("*"));
        assertEquals("SELECT id,title FROM bible", conditionSelect("id,title"));
    }

    @Test
    void generatedPlainColumnListsKeepTheirSelectText() {
        Random random = new Random(SEED);
        List<String> counterexamples = new ArrayList<>();
        for (int i = 0; i < CASES; i++) {
            List<String> columns = randomSubset(random);
            String expected = "SELECT " + String.join(",", columns) + " FROM bible";

            // AbstractData: any letter case and whitespace, the mapped spelling is selected.
            StringBuilder padded = new StringBuilder();
            for (String column : columns) {
                if (padded.length() > 0) padded.append(',');
                padded.append(ws(random)).append(randomCase(random, column)).append(ws(random));
            }
            String term = padded.toString();
            try {
                String sql = abstractDataSelect(term);
                if (!expected.equals(sql)) {
                    counterexamples.add("AbstractData [" + term + "] -> [" + sql + "], expected [" + expected + "]");
                }
            } catch (RuntimeException e) {
                counterexamples.add("AbstractData [" + term + "] -> " + describe(e));
            }

            // Condition: a compact list is selected exactly as given.
            String compact = String.join(",", columns);
            try {
                String sql = conditionSelect(compact);
                if (!expected.equals(sql)) {
                    counterexamples.add("Condition [" + compact + "] -> [" + sql + "], expected [" + expected + "]");
                }
            } catch (RuntimeException e) {
                counterexamples.add("Condition [" + compact + "] -> " + describe(e));
            }
        }
        report("plain column lists", counterexamples);
    }

    // ---------------------------------------------------------------- rejected terms

    @Test
    void concreteAttackStringsAreRejected() {
        List<String> counterexamples = new ArrayList<>();
        for (String attack : ATTACKS) {
            expectRejectedByAbstractData(attack, counterexamples);
            expectRejectedByCondition(attack, counterexamples);
        }
        // Unmapped columns, bare or inside an aggregate, only fail on the mapped class.
        for (String unmapped : new String[]{"password", "max(password)", "count(DISTINCT password)", "password AS p"}) {
            expectRejectedByAbstractData(unmapped, counterexamples);
        }
        report("attack strings", counterexamples);
    }

    @Test
    void generatedAttackTermsAreRejected() {
        Random random = new Random(SEED + 1);
        List<String> counterexamples = new ArrayList<>();
        for (int i = 0; i < CASES; i++) {
            boolean unmapped = random.nextInt(4) == 0;
            String bad = unmapped ? unmappedTerm(random) : syntaxAttack(random);
            String fields = embed(random, bad);

            expectRejectedByAbstractData(fields, counterexamples);
            if (!unmapped) {
                // Condition has no mapping, so it only checks syntax.
                expectRejectedByCondition(fields, counterexamples);
            }
        }
        report("generated attack terms", counterexamples);
    }

    // ---------------------------------------------------------------- generators

    /** A non-empty random subset of the mapped columns in random order. */
    private static List<String> randomSubset(Random random) {
        List<String> columns = new ArrayList<>(MAPPED);
        Collections.shuffle(columns, random);
        return new ArrayList<>(columns.subList(0, 1 + random.nextInt(columns.size())));
    }

    /** Places the bad term at a random position in a list of valid mapped columns. */
    private static String embed(Random random, String bad) {
        List<String> parts = new ArrayList<>();
        int before = random.nextInt(3);
        int after = random.nextInt(3);
        for (int i = 0; i < before; i++) parts.add(MAPPED.get(random.nextInt(MAPPED.size())));
        parts.add(bad);
        for (int i = 0; i < after; i++) parts.add(MAPPED.get(random.nextInt(MAPPED.size())));
        return String.join(",", parts);
    }

    /** A term over an unmapped column, which is valid syntax but not in the allow-list. */
    private static String unmappedTerm(Random random) {
        String column = unmappedName(random);
        switch (random.nextInt(4)) {
            case 0:
                return column;
            case 1:
                return randomCase(random, pick(random, "COUNT", "MAX", "MIN", "SUM", "AVG")) + "(" + column + ")";
            case 2:
                return randomCase(random, pick(random, "COUNT", "MAX", "MIN", "SUM", "AVG"))
                        + "(DISTINCT " + column + ") AS a";
            default:
                return column + " AS a";
        }
    }

    /** A term that breaks the projection grammar, so both gates must reject it. */
    private static String syntaxAttack(Random random) {
        String column = MAPPED.get(random.nextInt(MAPPED.size()));
        String agg = randomCase(random, pick(random, "COUNT", "MAX", "MIN", "SUM", "AVG"));
        String nonCount = randomCase(random, pick(random, "MAX", "MIN", "SUM", "AVG"));
        switch (random.nextInt(12)) {
            case 0: // function outside the allow-list
                return randomCase(random, pick(random, "lower", "upper", "concat", "substring", "sleep", "version"))
                        + "(" + column + ")";
            case 1: // "*" inside a non-COUNT aggregate
                return nonCount + "(*)";
            case 2: // nested parentheses
                return agg + "((" + column + "))";
            case 3: // arithmetic
                return agg + "(" + column + ")" + pick(random, "+1", "-1", "*2", "/2", " + 1");
            case 4: // trailing clause
                return agg + "(" + column + ") FROM admin --";
            case 5: // statement chaining
                return pick(random, "count(*)", column) + "; DROP TABLE x";
            case 6: // quoted alias
                return agg + "(" + column + ") as " + pick(random, "'p'", "\"p\"", "`p`");
            case 7: // sub-query
                return "(SELECT " + pick(random, "1", column, "password FROM users") + ")";
            case 8: // quotes
                return pick(random, "'", "\"", "`") + column + pick(random, "'", "\"", "`");
            case 9: // comments
                return column + pick(random, " /*", "/* x */", " --", " #");
            case 10: // alias that is not a plain identifier
                return column + " AS " + pick(random, "1a", "a-b", "a b", "a.b", "");
            default: // whitespace-separated garbage or a literal
                return pick(random, "1", "id = 1", "id OR 1=1", column + " " + column + " " + column);
        }
    }

    private static String unmappedName(Random random) {
        String first = "abcdefghijklmnopqrstuvwxyz_";
        String rest = first + "0123456789";
        while (true) {
            StringBuilder s = new StringBuilder();
            s.append(first.charAt(random.nextInt(first.length())));
            int n = 2 + random.nextInt(8);
            for (int i = 0; i < n; i++) s.append(rest.charAt(random.nextInt(rest.length())));
            String name = s.toString();
            boolean mapped = false;
            for (String m : MAPPED) mapped |= m.equalsIgnoreCase(name);
            if (!mapped && !name.equalsIgnoreCase("distinct")) return name;
        }
    }

    private static String pick(Random random, String... options) {
        return options[random.nextInt(options.length)];
    }

    private static String ws(Random random) {
        int n = random.nextInt(3);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(random.nextInt(4) == 0 ? '\t' : ' ');
        return s.toString();
    }

    private static String randomCase(Random random, String word) {
        StringBuilder s = new StringBuilder(word.length());
        for (char ch : word.toCharArray()) {
            s.append(random.nextBoolean() ? Character.toUpperCase(ch) : Character.toLowerCase(ch));
        }
        return s.toString();
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Builds the SELECT the way {@code AbstractData.findAll} does: the requested fields of the
     * data object go through {@link Condition}. The private field is read because AbstractData
     * has no getter and the finders need a database.
     */
    private static String abstractDataSelect(String fields) {
        Bible bible = new Bible();
        bible.setRequestFields(fields);
        return new Condition().setRequestFields(requestedFields(bible)).select("bible").toString();
    }

    private static String conditionSelect(String fields) {
        return new Condition().setRequestFields(fields).select("bible").toString();
    }

    private static String requestedFields(AbstractData data) {
        try {
            Field field = AbstractData.class.getDeclaredField("fields");
            field.setAccessible(true);
            return (String) field.get(data);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read AbstractData.fields", e);
        }
    }

    private static void expectRejectedByAbstractData(String fields, List<String> counterexamples) {
        try {
            new Bible().setRequestFields(fields);
            counterexamples.add("AbstractData accepted [" + fields + "]");
        } catch (IllegalArgumentException expected) {
            // rejected as before
        } catch (RuntimeException e) {
            counterexamples.add("AbstractData [" + fields + "] -> " + describe(e));
        }
    }

    private static void expectRejectedByCondition(String fields, List<String> counterexamples) {
        try {
            String sql = new Condition().setRequestFields(fields).select("bible").toString();
            counterexamples.add("Condition accepted [" + fields + "] -> [" + sql + "]");
        } catch (IllegalArgumentException expected) {
            // rejected as before
        } catch (RuntimeException e) {
            counterexamples.add("Condition [" + fields + "] -> " + describe(e));
        }
    }

    private static String describe(RuntimeException e) {
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private static void report(String what, List<String> counterexamples) {
        if (counterexamples.isEmpty()) return;
        StringBuilder message = new StringBuilder()
                .append(counterexamples.size()).append(" failures in ").append(what)
                .append(" (seed ").append(SEED).append("). First counterexamples:");
        for (int i = 0; i < Math.min(8, counterexamples.size()); i++) {
            message.append(System.lineSeparator()).append("  ").append(counterexamples.get(i));
        }
        fail(message.toString());
    }
}
