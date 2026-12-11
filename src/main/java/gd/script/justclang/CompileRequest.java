package gd.script.justclang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * The target, input, output and arguments for one compiler invocation.
 * The JustClang method selects the input and output formats. The optional
 * toolchain overrides discovery for this invocation.
 */
public record CompileRequest(
        Target target, Path source, Path output, Toolchain toolchain,
        List<String> arguments) {

    public CompileRequest {
        target = Objects.requireNonNull(target, "target");
        source = Options.path(source);
        output = Options.path(output);
        if (source.equals(output)) {
            throw new IllegalArgumentException("Source and output must be different files");
        }
        arguments = Options.arguments(arguments);
    }

    public CompileRequest(Target target, Path source, Path output, List<String> arguments) {
        this(target, source, output, null, arguments);
    }

    public CompileRequest(Target target, Path source, Path output) {
        this(target, source, output, null, List.of());
    }
}
