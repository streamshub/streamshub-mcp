/*
 * Copyright StreamsHub authors.
 * License: Apache License 2.0 (see the file LICENSE or http://apache.org/licenses/LICENSE-2.0.html).
 */
package io.streamshub.mcp.common.service.log;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Utility for filtering log lines by regex patterns and keywords.
 *
 * <p>Used by log providers that do not support server-side filtering
 * (e.g., {@link KubernetesLogProvider}) to apply filter and keyword
 * matching after fetching raw logs.</p>
 *
 * <p>It also holds the single definition of the {@code errors} and {@code warnings}
 * filter shortcuts ({@link #ERRORS_REGEX}, {@link #WARNINGS_REGEX}). The Kubernetes
 * provider, the Loki provider (as a LogQL line filter) and the error counter in
 * {@link LogCollectionService} all use them. The patterns match whole words, so
 * configuration keys such as {@code errors.tolerance} do not count as errors, and a JVM option
 * such as {@code -XX:+ExitOnOutOfMemoryError} is not an error class name. They use only RE2
 * constructs (no lookaround, no backreferences).</p>
 *
 * <p>Custom {@code filter} regexes evaluated in the JVM use RE2/J, a linear-time engine, so a
 * pathological pattern such as {@code (a+)+$} does not backtrack exponentially. They therefore follow
 * the RE2 syntax, the same dialect Loki uses: no backreferences and no lookahead or lookbehind.
 * Linear time still scales with the size of the compiled program, so two further limits keep a
 * short pattern such as {@code (?:.{0,400}){0,400}x} from occupying a thread: a filter that compiles
 * to more than {@value #MAX_PROGRAM_SIZE} instructions (or overflows the stack while compiling) is
 * ignored, and matching one {@link #applyFilters} call (one container's fetched lines) is cut off
 * after {@code FILTER_BUDGET} (one second). A cut-off throws {@link FilterEvaluationException}, which
 * {@link LogCollectionService} turns into a {@code Filter ignored:} warning and unfiltered logs.</p>
 */
public final class LogFilterUtils {

    /**
     * Class-name alternative of the shortcut patterns: an exception/error class name such as
     * {@code IOException} or {@code OutOfMemoryError} (case-sensitive). The token must not follow
     * {@code +}, {@code -} or {@code :}, which excludes JVM options such as
     * {@code -XX:+ExitOnOutOfMemoryError} and {@code -XX:OnOutOfMemoryError=...}. RE2 has no
     * lookbehind, so the pattern consumes the preceding character instead.
     */
    private static final String CLASS_NAME_REGEX = "(?:^|[^\\w+:-])\\w*(?:Exception|Error)\\b";

    /**
     * Pattern for the {@code errors} filter: an ERROR or FATAL level token (any case,
     * e.g. Go's {@code level=error}) or an exception/error class name such as
     * {@code IOException} or {@code OutOfMemoryError} (case-sensitive). The filter cannot tell an
     * INFO line that names an exception class from an error line, so it returns such lines too;
     * {@link #isErrorLine(String)} is level-aware and does not count them.
     */
    public static final String ERRORS_REGEX = "(?i:\\b(?:ERROR|FATAL)\\b)|" + CLASS_NAME_REGEX;

    /**
     * Pattern for the {@code warnings} filter: everything {@link #ERRORS_REGEX} matches
     * plus a WARN or WARNING level token (any case).
     */
    public static final String WARNINGS_REGEX =
        "(?i:\\b(?:ERROR|FATAL|WARN|WARNING)\\b)|" + CLASS_NAME_REGEX;

    private static final Logger LOG = Logger.getLogger(LogFilterUtils.class);
    private static final int MAX_FILTER_LENGTH = 200;
    /** Maximum compiled RE2/J program size of a custom filter; the per-character matching cost grows with it. */
    private static final int MAX_PROGRAM_SIZE = 10_000;
    /** Matching time allowed for one {@link #applyFilters} call. */
    private static final long FILTER_BUDGET_NANOS = Duration.ofSeconds(1).toNanos();
    private static final Pattern ERRORS_PATTERN = Pattern.compile(ERRORS_REGEX);
    private static final Pattern WARNINGS_PATTERN = Pattern.compile(WARNINGS_REGEX);
    private static final Pattern ERROR_LEVEL_PATTERN = Pattern.compile("(?i:\\b(?:ERROR|FATAL)\\b)");
    /**
     * INFO, DEBUG or TRACE as a level: the upper-case token, or the value of a {@code level} key
     * ({@code level=info}, {@code "level":"debug"}). A lower-case word elsewhere (a class path such as
     * {@code api/trace/Tracer}, a thread name such as {@code [debug-sink|task-0]}) is not a level.
     */
    private static final Pattern LOW_LEVEL_PATTERN = Pattern.compile(
        "\\b(?:INFO|DEBUG|TRACE)\\b|(?i:\\blevel\"?\\s*[=:]\\s*\"?(?:info|debug|trace)\\b)");
    private static final Pattern CLASS_NAME_PATTERN = Pattern.compile(CLASS_NAME_REGEX);

    private LogFilterUtils() {
    }

    /**
     * Resolve a filter shortcut or custom regex into a regex pattern string.
     *
     * @param filter the filter: {@code errors}, {@code warnings} (trimmed, case-insensitive),
     *               or a custom regex
     * @return {@link #ERRORS_REGEX} or {@link #WARNINGS_REGEX} for the shortcuts, the trimmed
     *         custom regex otherwise, or null when the filter is null, blank or a custom regex
     *         longer than {@value #MAX_FILTER_LENGTH} characters (see {@link #filterProblem})
     */
    public static String resolveFilterRegex(final String filter) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        String trimmed = filter.trim();
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        if ("errors".equals(normalized)) {
            return ERRORS_REGEX;
        }
        if ("warnings".equals(normalized)) {
            return WARNINGS_REGEX;
        }
        return trimmed.length() > MAX_FILTER_LENGTH ? null : trimmed;
    }

    /**
     * Explain why a custom filter is ignored, or return null when it is applied. A custom regex
     * longer than {@value #MAX_FILTER_LENGTH} characters is ignored by every provider. When
     * {@code checkSyntax} is set (the provider evaluates the regex in the JVM) an expression that
     * is not valid RE2 syntax, or that compiles to more than {@value #MAX_PROGRAM_SIZE} instructions,
     * is ignored too. In both cases the logs come back unfiltered.
     *
     * @param filter      the filter: {@code errors}, {@code warnings}, a custom regex, or null
     * @param checkSyntax whether to also validate the regex as RE2 syntax
     * @return the reason the filter is ignored, or null when it is applied or absent
     */
    public static String filterProblem(final String filter, final boolean checkSyntax) {
        if (filter == null || filter.isBlank()) {
            return null;
        }
        String trimmed = filter.trim();
        String normalized = trimmed.toLowerCase(Locale.ROOT);
        if ("errors".equals(normalized) || "warnings".equals(normalized)) {
            return null;
        }
        if (trimmed.length() > MAX_FILTER_LENGTH) {
            return String.format("the filter is %d characters long, the maximum is %d",
                trimmed.length(), MAX_FILTER_LENGTH);
        }
        if (checkSyntax) {
            return compileCustom(trimmed).problem();
        }
        return null;
    }

    /**
     * Whether a request narrows lines by content: a non-blank filter or at least one non-blank keyword.
     * Backend providers use it to bound such searches when no time range is given.
     *
     * @param filter   the filter, or null
     * @param keywords the keywords, or null
     * @return true when the filter or a keyword will be applied
     */
    public static boolean hasLineFilters(final String filter, final List<String> keywords) {
        if (resolveFilterRegex(filter) != null) {
            return true;
        }
        return keywords != null && keywords.stream().anyMatch(k -> k != null && !k.isBlank());
    }

    /**
     * Whether a log line counts as an error, with the same rules as the {@code errors} filter but
     * level-aware:
     * <ol>
     *   <li>a line with an ERROR or FATAL level token (any case) is an error;</li>
     *   <li>otherwise a line with an INFO, DEBUG or TRACE level token is not, even when it names an
     *       exception class (for example a retried {@code CoordinatorLoadInProgressException});</li>
     *   <li>otherwise (stack-trace lines, WARN lines, lines without a level) it is an error when it
     *       names an exception or error class. JVM options such as
     *       {@code -XX:+ExitOnOutOfMemoryError} do not count.</li>
     * </ol>
     *
     * @param line the log line
     * @return true if the line counts as an error
     */
    public static boolean isErrorLine(final String line) {
        if (line == null) {
            return false;
        }
        if (ERROR_LEVEL_PATTERN.matcher(line).find()) {
            return true;
        }
        if (LOW_LEVEL_PATTERN.matcher(line).find()) {
            return false;
        }
        return CLASS_NAME_PATTERN.matcher(line).find();
    }

    /**
     * Apply filter and keyword matching to raw log content.
     * Returns only lines that match both the filter pattern and at least one keyword.
     *
     * @param rawLogs  the raw log string (newline-separated)
     * @param filter   optional filter: "errors", "warnings", or a regex pattern
     * @param keywords optional list of keywords for case-insensitive line matching
     * @return the filtered log string, or the original if no filters apply
     * @throws FilterEvaluationException when matching the custom filter exceeds the time budget
     */
    public static String applyFilters(final String rawLogs, final String filter,
                                       final List<String> keywords) {
        return applyFilters(rawLogs, filter, keywords, FILTER_BUDGET_NANOS);
    }

    static String applyFilters(final String rawLogs, final String filter,
                               final List<String> keywords, final long budgetNanos) {
        if (rawLogs == null || rawLogs.isEmpty()) {
            return rawLogs;
        }
        if ((filter == null || filter.isBlank()) && (keywords == null || keywords.isEmpty())) {
            return rawLogs;
        }

        Pattern filterPattern = compileLogFilter(filter);
        List<String> normalizedKeywords = normalizeKeywords(keywords);

        String[] lines = rawLogs.split("\n");
        Deadline deadline = new Deadline(budgetNanos);
        String filtered = java.util.Arrays.stream(lines)
            .filter(line -> matchesFilter(line, filterPattern, deadline))
            .filter(line -> matchesKeywords(line.toUpperCase(Locale.ENGLISH), normalizedKeywords))
            .collect(Collectors.joining("\n"));

        return filtered.isEmpty() ? null : filtered + "\n";
    }

    /**
     * Compile a log filter string into a regex pattern.
     * Supports "errors", "warnings" shortcuts (see {@link #resolveFilterRegex(String)}),
     * or a custom regex, compiled with RE2/J so that matching is linear-time. A custom pattern
     * longer than {@value #MAX_FILTER_LENGTH} characters or not valid RE2 syntax is ignored
     * (null); callers report that with {@link #filterProblem(String, boolean)}.
     *
     * @param filter the filter string
     * @return the compiled pattern, or null for no filtering
     */
    static Pattern compileLogFilter(final String filter) {
        String regex = resolveFilterRegex(filter);
        if (regex == null) {
            if (filter != null && filterProblem(filter, false) != null) {
                LOG.warnf("Log filter regex too long (%d chars, max %d), returning unfiltered logs",
                    filter.trim().length(), MAX_FILTER_LENGTH);
            }
            return null;
        }
        if (ERRORS_REGEX.equals(regex)) {
            return ERRORS_PATTERN;
        }
        if (WARNINGS_REGEX.equals(regex)) {
            return WARNINGS_PATTERN;
        }
        Compiled compiled = compileCustom(regex);
        if (compiled.problem() != null) {
            LOG.warnf("Log filter regex '%s' ignored, returning unfiltered logs: %s", filter, compiled.problem());
        }
        return compiled.pattern();
    }

    private static Compiled compileCustom(final String regex) {
        try {
            Pattern pattern = Pattern.compile(regex);
            if (pattern.programSize() > MAX_PROGRAM_SIZE) {
                return new Compiled(null, String.format(
                    "the filter is too complex (compiled size %d, the maximum is %d)",
                    pattern.programSize(), MAX_PROGRAM_SIZE));
            }
            return new Compiled(pattern, null);
        } catch (PatternSyntaxException e) {
            return new Compiled(null, "the filter is not a valid RE2 regular expression ("
                + e.getDescription() + ": " + e.getPattern() + ")");
        } catch (StackOverflowError e) {
            return new Compiled(null, "the filter is too deeply nested");
        }
    }

    private record Compiled(Pattern pattern, String problem) {
    }

    private static boolean matchesFilter(final String line, final Pattern filterPattern,
                                         final Deadline deadline) {
        if (filterPattern == null) {
            return true;
        }
        try {
            return filterPattern.matcher(new DeadlineCharSequence(line, deadline)).find();
        } catch (StackOverflowError e) {
            throw new FilterEvaluationException("matching the filter overflowed the stack");
        }
    }

    /**
     * Thrown when a custom filter cannot be evaluated within its budget. The collection ignores the
     * filter and returns the logs unfiltered.
     */
    public static final class FilterEvaluationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        FilterEvaluationException(final String message) {
            super(message);
        }
    }

    /** Time budget shared by all lines of one {@link #applyFilters} call. */
    private static final class Deadline {
        private static final int CHECK_MASK = 0xFF;
        private final long budgetNanos;
        private final long deadline;
        private int reads;

        Deadline(final long budgetNanos) {
            this.budgetNanos = budgetNanos;
            this.deadline = System.nanoTime() + budgetNanos;
        }

        void tick() {
            if ((++reads & CHECK_MASK) == 0 && System.nanoTime() - deadline > 0) {
                throw new FilterEvaluationException(String.format(
                    "matching the filter took longer than %d ms", budgetNanos / 1_000_000));
            }
        }
    }

    /** Character sequence that aborts matching once the shared deadline has passed. */
    private static final class DeadlineCharSequence implements CharSequence {
        private final CharSequence delegate;
        private final Deadline deadline;

        DeadlineCharSequence(final CharSequence delegate, final Deadline deadline) {
            this.delegate = delegate;
            this.deadline = deadline;
        }

        @Override
        public int length() {
            return delegate.length();
        }

        @Override
        public char charAt(final int index) {
            deadline.tick();
            return delegate.charAt(index);
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {
            return delegate.subSequence(start, end);
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    private static boolean matchesKeywords(final String upperLine, final List<String> normalizedKeywords) {
        return normalizedKeywords == null || normalizedKeywords.stream().anyMatch(upperLine::contains);
    }

    private static List<String> normalizeKeywords(final List<String> keywords) {
        if (keywords == null || keywords.isEmpty()) {
            return null;
        }
        return keywords.stream()
            .filter(k -> k != null && !k.isBlank())
            .map(k -> k.toUpperCase(Locale.ENGLISH).trim())
            .toList();
    }
}
