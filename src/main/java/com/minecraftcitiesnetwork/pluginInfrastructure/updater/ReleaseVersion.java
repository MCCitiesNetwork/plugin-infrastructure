package com.minecraftcitiesnetwork.pluginInfrastructure.updater;

import org.jetbrains.annotations.NotNull;

import java.util.Arrays;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A dotted numeric version with an optional {@code -suffix}. Its text contains no path separators,
 * so it is safe to use in a file name.
 */
final class ReleaseVersion implements Comparable<ReleaseVersion> {

    // At most nine digits a part, so every part fits an int.
    private static final Pattern FORMAT =
            Pattern.compile("[vV]?(\\d{1,9}(?:\\.\\d{1,9})*)(?:-([0-9A-Za-z.-]+))?");

    private final String text;
    /** Without trailing zeros, so that 2.0 equals 2.0.0. */
    private final int[] parts;
    private final String suffix;

    private ReleaseVersion(@NotNull String numbers, @NotNull String suffix) {
        this.text = suffix.isEmpty() ? numbers : numbers + "-" + suffix;
        int[] parsed = Arrays.stream(numbers.split("\\.")).mapToInt(Integer::parseInt).toArray();
        int length = parsed.length;
        while (length > 0 && parsed[length - 1] == 0) {
            length--;
        }
        this.parts = Arrays.copyOf(parsed, length);
        this.suffix = suffix;
    }

    static @NotNull Optional<ReleaseVersion> parse(@NotNull String text) {
        Matcher matcher = FORMAT.matcher(text.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String suffix = matcher.group(2);
        return Optional.of(new ReleaseVersion(matcher.group(1), suffix == null ? "" : suffix));
    }

    boolean isSnapshot() {
        return this.suffix.endsWith("SNAPSHOT");
    }

    @Override
    public int compareTo(@NotNull ReleaseVersion other) {
        int numbers = Arrays.compare(this.parts, other.parts);
        if (numbers != 0) {
            return numbers;
        }
        if (this.suffix.isEmpty() || other.suffix.isEmpty()) {
            return Boolean.compare(this.suffix.isEmpty(), other.suffix.isEmpty());
        }
        return this.suffix.compareTo(other.suffix);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ReleaseVersion version && compareTo(version) == 0;
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(this.parts) + this.suffix.hashCode();
    }

    /** The version as written, without a leading {@code v}. */
    @Override
    public String toString() {
        return this.text;
    }
}
