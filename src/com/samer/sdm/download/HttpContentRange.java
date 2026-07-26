package com.samer.sdm.download;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parsed values from an HTTP Content-Range header.
 */
record HttpContentRange(long start, long totalSize) {
    private static final Pattern PARTIAL_RANGE_PATTERN = Pattern.compile(
            "bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern UNSATISFIED_RANGE_PATTERN = Pattern.compile(
            "bytes\\s+\\*/(\\d+)",
            Pattern.CASE_INSENSITIVE
    );

    /**
     * Parses a successful partial response such as {@code bytes 1000-1999/5000}.
     */
    static Optional<HttpContentRange> parse(String value) {
        Matcher matcher = PARTIAL_RANGE_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }

        try {
            long start = Long.parseLong(matcher.group(1));
            long end = Long.parseLong(matcher.group(2));
            long total = matcher.group(3).equals("*")
                    ? -1
                    : Long.parseLong(matcher.group(3));

            if (end < start || (total >= 0 && end >= total)) {
                return Optional.empty();
            }
            return Optional.of(new HttpContentRange(start, total));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * Extracts the complete size from the Content-Range form used by HTTP 416.
     */
    static Optional<Long> parseUnsatisfiedTotal(String value) {
        Matcher matcher = UNSATISFIED_RANGE_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }

        try {
            return Optional.of(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    boolean startsAt(long expectedStart) {
        return start == expectedStart && (totalSize < 0 || totalSize >= expectedStart);
    }

    boolean hasKnownTotal() {
        return totalSize >= 0;
    }
}
