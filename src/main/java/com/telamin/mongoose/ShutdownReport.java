package com.telamin.mongoose;

import java.util.List;
import java.util.Objects;

/**
 * The outcome and diagnostics from one shutdown attempt. Completion does not imply delivery.
 * Warnings name groups and problems, never application exception text or an estimated loss count.
 * Separate from the six-component {@link StopResult} so existing record patterns remain valid.
 */
public record ShutdownReport(StopResult result, List<String> warnings) {
    public ShutdownReport {
        Objects.requireNonNull(result);
        warnings = List.copyOf(warnings);
    }
}
