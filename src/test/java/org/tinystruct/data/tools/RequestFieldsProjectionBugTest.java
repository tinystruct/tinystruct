package org.tinystruct.data.tools;

import org.junit.jupiter.api.Test;
import org.tinystruct.data.annotation.Column;
import org.tinystruct.data.annotation.Id;
import org.tinystruct.data.component.AbstractData;
import org.tinystruct.data.component.Condition;
import org.tinystruct.data.component.Row;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Bug condition exploration for the regression from dd68ce2: {@code setRequestFields} rejects
 * simple projections (aggregates, {@code COUNT(*)}, aliased columns) over mapped columns.
 * <p>
 * Property 1: Bug Condition - Simple projections are accepted.
 * For any term in the projection grammar over mapped columns, {@code setRequestFields} is
 * accepted on an {@link AbstractData} class and on {@link Condition}, and the SELECT built by
 * {@code Condition.select} contains the normalized projection.
 * <p>
 * <b>Validates: Requirements 1.1, 1.2, 1.3, 1.4</b> (expected behavior 2.1 to 2.5).
 * <p>
 * The project has no property-based testing library, so inputs come from a seeded
 * {@link Random}; a failure is reproducible from the seed and the printed counterexample.
 */
class RequestFieldsProjectionBugTest {

    private static final long SEED = 20240611L;
    private static final int CASES = 500;

    private static final String[] FUNCTIONS = {"COUNT", "MAX", "MIN", "SUM", "AVG"};
    private static final String[] COLUMNS = {"id", "book_id", "chapter_id", "title"};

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

    /** A generated term together with its normalized form. */
    private static final class Case {
        final String term;
        final String normalized;

        Case(String term, String normalized) {
            this.term = term;
            this.normalized = normalized;
        }
    }

    @Test
    void concreteBibleOnlineProjectionsAreAccepted() {
        List<Case> cases = new ArrayList<>();
        cases.add(new Case("max(chapter_id) as max_chapter", "MAX(chapter_id) AS max_chapter"));
        cases.add(new Case("count(*) as p", "COUNT(*) AS p"));
        cases.add(new Case("COUNT(DISTINCT book_id)", "COUNT(DISTINCT book_id)"));
        cases.add(new Case("title AS heading", "title AS heading"));
        check(cases);
    }

    @Test
    void generatedProjectionsAreAccepted() {
        Random random = new Random(SEED);
        List<Case> cases = new ArrayList<>();
        for (int i = 0; i < CASES; i++) {
            cases.add(generate(random));
        }
        check(cases);
    }

    private static void check(List<Case> cases) {
        List<String> counterexamples = new ArrayList<>();
        for (Case c : cases) {
            String problem = evaluate(c);
            if (problem != null) {
                counterexamples.add("[" + c.term + "] -> " + problem);
            }
        }
        if (!counterexamples.isEmpty()) {
            StringBuilder message = new StringBuilder()
                    .append(counterexamples.size()).append(" of ").append(cases.size())
                    .append(" projections failed (seed ").append(SEED).append("). First counterexamples:");
            for (int i = 0; i < Math.min(8, counterexamples.size()); i++) {
                message.append(System.lineSeparator()).append("  ").append(counterexamples.get(i));
            }
            fail(message.toString());
        }
    }

    /** Returns null when the term behaves as expected, else a description of the failure. */
    private static String evaluate(Case c) {
        // Both paths are checked independently so each gate reports its own counterexample.
        List<String> problems = new ArrayList<>();
        try {
            new Bible().setRequestFields(c.term);
        } catch (RuntimeException e) {
            problems.add("AbstractData: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        try {
            String sql = new Condition().setRequestFields(c.term).select("bible").toString();
            if (!sql.contains(c.normalized)) {
                problems.add("Condition SELECT [" + sql + "] does not contain [" + c.normalized + "]");
            }
        } catch (RuntimeException e) {
            problems.add("Condition: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return problems.isEmpty() ? null : String.join(" | ", problems);
    }

    /**
     * Generates one term that satisfies isBugCondition: an aggregate over a mapped column,
     * COUNT(*), or an aliased mapped column. Plain columns without an alias are excluded
     * because they already work.
     */
    private static Case generate(Random random) {
        int shape = random.nextInt(3);
        String column = COLUMNS[random.nextInt(COLUMNS.length)];
        StringBuilder term = new StringBuilder(ws(random, 0));
        StringBuilder normalized = new StringBuilder();

        boolean alias;
        if (shape == 0) {
            // column AS alias (alias is mandatory for this shape)
            term.append(column);
            normalized.append(column);
            alias = true;
        } else {
            boolean star = shape == 2;
            String function = star ? "COUNT" : FUNCTIONS[random.nextInt(FUNCTIONS.length)];
            boolean distinct = !star && random.nextBoolean();
            term.append(randomCase(random, function)).append(ws(random, 0)).append('(').append(ws(random, 0));
            normalized.append(function).append('(');
            if (star) {
                term.append('*');
                normalized.append('*');
            } else {
                if (distinct) {
                    term.append(randomCase(random, "DISTINCT")).append(ws(random, 1));
                    normalized.append("DISTINCT ");
                }
                term.append(column);
                normalized.append(column);
            }
            term.append(ws(random, 0)).append(')');
            normalized.append(')');
            alias = random.nextBoolean();
        }

        if (alias) {
            String name = alias(random);
            term.append(ws(random, 1)).append(randomCase(random, "AS")).append(ws(random, 1)).append(name);
            normalized.append(" AS ").append(name);
        }
        term.append(ws(random, 0));
        return new Case(term.toString(), normalized.toString());
    }

    private static String ws(Random random, int min) {
        int n = min + random.nextInt(3);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) {
            s.append(random.nextInt(4) == 0 ? '\t' : ' ');
        }
        return s.toString();
    }

    private static String randomCase(Random random, String word) {
        StringBuilder s = new StringBuilder(word.length());
        for (char ch : word.toCharArray()) {
            s.append(random.nextBoolean()
                    ? Character.toUpperCase(ch)
                    : Character.toLowerCase(ch));
        }
        return s.toString();
    }

    private static String alias(Random random) {
        String first = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_";
        String rest = first + "0123456789$";
        StringBuilder s = new StringBuilder();
        s.append(first.charAt(random.nextInt(first.length())));
        int n = random.nextInt(10);
        for (int i = 0; i < n; i++) {
            s.append(rest.charAt(random.nextInt(rest.length())));
        }
        String name = s.toString();
        // Keep keywords of the grammar out of the alias so the expected form is unambiguous.
        String upper = name.toUpperCase(Locale.ROOT);
        if (upper.equals("AS") || upper.equals("DISTINCT")) {
            return "a_" + name;
        }
        return name;
    }
}
