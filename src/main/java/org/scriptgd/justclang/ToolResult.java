package org.scriptgd.justclang;

import java.util.Objects;

/**
 * Outcome of a compiler or linker invocation.
 *
 * @param exitCode driver exit status
 * @param canRunAgain whether the native tool can accept another request
 * @param diagnostics captured native output
 */
public record ToolResult(int exitCode, boolean canRunAgain, String diagnostics) {
    public ToolResult {
        diagnostics = Objects.requireNonNull(diagnostics, "diagnostics");
    }

    public boolean succeeded() {
        return exitCode == 0 && canRunAgain;
    }
}
