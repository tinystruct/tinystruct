package org.tinystruct.data.tools;

import java.util.Collection;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Allow-list validation for the parts of a SQL statement that cannot be bound as parameters:
 * table names, column names, select-list projections and sort directions.
 * <p>
 * The framework's SQL injection defense follows the OWASP SQL Injection Prevention Cheat Sheet:
 * <ol>
 *   <li><b>Parameterized queries</b> for every value. Repositories bind all values with
 *       {@code ?} placeholders and never place them in the SQL text.</li>
 *   <li><b>Allow-list validation</b> (this class) for identifiers, which JDBC cannot bind.
 *       Mapping files are checked when they load, and {@code setRequestFields}, {@code orderBy}
 *       and {@code findOneByKey} accept only columns of the mapped class.
 *       {@code setRequestFields} also accepts simple projections over those columns
 *       ({@link #requireProjection}): {@code COUNT}, {@code MAX}, {@code MIN}, {@code SUM} or
 *       {@code AVG} with optional {@code DISTINCT}, {@code COUNT(*)}, and an optional plain
 *       {@code AS} alias. The projection is rebuilt from its validated parts.</li>
 *   <li><b>Defense in depth</b>: {@link SQLInjectionDetector} screens the final SQL text, which
 *       catches unsafe fragments passed to the raw predicate methods {@code Condition.and/or/with}
 *       and {@code findWith}. Those methods take SQL, so values must still use {@code ?}.</li>
 * </ol>
 */
public final class SQLIdentifier {

    /** A plain, unquoted identifier: a letter or underscore, then letters, digits, _ or $. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");
    /** One table part, optionally quoted for a dialect: name, `name`, "name" or [name]. */
    private static final Pattern TABLE_PART = Pattern.compile(
            "[A-Za-z_][A-Za-z0-9_$]*|`[A-Za-z_][A-Za-z0-9_$]*`|\"[A-Za-z_][A-Za-z0-9_$]*\"|\\[[A-Za-z_][A-Za-z0-9_$]*]");
    /**
     * One select-list projection: a column, or an aggregate over a column or {@code *}, with an
     * optional alias. Anchored by {@code matches()}; no nested quantifiers.
     */
    private static final Pattern PROJECTION = Pattern.compile(
            "\\s*(?:"
                    + "(?<func>COUNT|MAX|MIN|SUM|AVG)\\s*\\(\\s*(?:(?<distinct>DISTINCT)\\s+)?"
                    + "(?<arg>\\*|[A-Za-z_][A-Za-z0-9_$]*)\\s*\\)"
                    + "|(?<column>[A-Za-z_][A-Za-z0-9_$]*)"
                    + ")(?:\\s+AS\\s+(?<alias>[A-Za-z_][A-Za-z0-9_$]*))?\\s*",
            Pattern.CASE_INSENSITIVE);

    private SQLIdentifier() {
    }

    /**
     * Returns whether {@code name} is a plain identifier.
     *
     * @param name the candidate
     * @return true if it matches the identifier allow-list
     */
    public static boolean isName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /**
     * Requires a plain identifier, for example a column or schema name.
     *
     * @param name the candidate
     * @return the same name
     * @throws IllegalArgumentException if it is not a plain identifier
     */
    public static String requireName(String name) {
        if (!isName(name)) {
            throw new IllegalArgumentException("Invalid SQL identifier: " + name);
        }
        return name;
    }

    /**
     * Requires a simple Java class identifier (no package separators, dots, or path traversal).
     *
     * @param className the candidate simple class name
     * @return the validated simple class name
     * @throws IllegalArgumentException if it is not a valid simple Java identifier
     */
    public static String requireJavaClassName(String className) {
        if (className == null || !className.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid Java class identifier: " + className);
        }
        return className;
    }

    /**
     * Requires a table reference: {@code table} or {@code schema.table}, where each part may be
     * quoted for the dialect.
     *
     * @param table the candidate
     * @return the same table reference
     * @throws IllegalArgumentException if any part is not an allowed identifier
     */
    public static String requireTable(String table) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("Invalid SQL table name: " + table);
        }
        String[] parts = table.split("\\.", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("Invalid SQL table name: " + table);
        }
        for (String part : parts) {
            if (!TABLE_PART.matcher(part).matches()) {
                throw new IllegalArgumentException("Invalid SQL table name: " + table);
            }
        }
        return table;
    }

    /**
     * Requires a column that belongs to {@code allowed}, compared without regard to case.
     *
     * @param column  the candidate
     * @param allowed the mapped column names
     * @return the mapped spelling of the column
     * @throws IllegalArgumentException if the column is not mapped
     */
    public static String requireColumn(String column, Collection<String> allowed) {
        String candidate = column == null ? null : column.trim();
        for (String known : allowed) {
            if (known != null && known.equalsIgnoreCase(candidate)) {
                return known;
            }
        }
        throw new IllegalArgumentException("Unknown column: " + column);
    }

    /**
     * Requires one ORDER BY term: a column from {@code allowed}, optionally followed by
     * {@code ASC} or {@code DESC}. With {@code allowed == null} only the identifier syntax is
     * checked.
     *
     * @param term    the candidate, for example {@code "created_at DESC"}
     * @param allowed the mapped column names, or null
     * @return the normalized term
     * @throws IllegalArgumentException if the term is not allowed
     */
    public static String requireOrderTerm(String term, Collection<String> allowed) {
        String[] tokens = term == null ? new String[0] : term.trim().split("\\s+");
        if (tokens.length == 0 || tokens.length > 2 || tokens[0].isEmpty()) {
            throw new IllegalArgumentException("Invalid ORDER BY term: " + term);
        }
        String column = allowed == null ? requireName(tokens[0]) : requireColumn(tokens[0], allowed);
        if (tokens.length == 1) {
            return column;
        }
        String direction = tokens[1].toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) {
            throw new IllegalArgumentException("Invalid ORDER BY direction: " + term);
        }
        return column + " " + direction;
    }

    /**
     * Requires one select-list projection from a small fixed grammar:
     * <pre>
     * projection := (column | FUNC "(" [DISTINCT] column ")" | COUNT "(" "*" ")") [AS alias]
     * FUNC       := COUNT | MAX | MIN | SUM | AVG
     * </pre>
     * Keywords match in any letter case and any whitespace may surround the tokens. Columns
     * must belong to {@code allowed}; with {@code allowed == null} only the identifier syntax is
     * checked. The alias must be a plain identifier. Everything else is rejected, including
     * other functions, sub-queries, quotes, comments, arithmetic and nested parentheses.
     *
     * @param term    the candidate, for example {@code "max(chapter_id) as max_chapter"}
     * @param allowed the mapped column names, or null
     * @return the projection rebuilt from its validated parts, for example
     * {@code "MAX(chapter_id) AS max_chapter"}
     * @throws IllegalArgumentException if the term is not an allowed projection
     */
    public static String requireProjection(String term, Collection<String> allowed) {
        if (term == null) {
            throw new IllegalArgumentException("Invalid SQL projection: null");
        }
        Matcher m = PROJECTION.matcher(term);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid SQL projection: " + term);
        }

        StringBuilder projection = new StringBuilder();
        String function = m.group("func");
        if (function == null) {
            projection.append(column(m.group("column"), allowed));
        } else {
            function = function.toUpperCase(Locale.ROOT);
            boolean distinct = m.group("distinct") != null;
            String arg = m.group("arg");
            projection.append(function).append('(');
            if ("*".equals(arg)) {
                if (!function.equals("COUNT") || distinct) {
                    throw new IllegalArgumentException("Invalid SQL projection: " + term);
                }
                projection.append('*');
            } else {
                if (arg.equalsIgnoreCase("DISTINCT")) {
                    throw new IllegalArgumentException("Invalid SQL projection: " + term);
                }
                if (distinct) projection.append("DISTINCT ");
                projection.append(column(arg, allowed));
            }
            projection.append(')');
        }

        String alias = m.group("alias");
        if (alias != null) {
            projection.append(" AS ").append(requireName(alias));
        }
        return projection.toString();
    }

    private static String column(String column, Collection<String> allowed) {
        return allowed == null ? requireName(column) : requireColumn(column, allowed);
    }
}