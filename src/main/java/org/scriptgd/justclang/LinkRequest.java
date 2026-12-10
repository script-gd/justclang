package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Links explicit object and library inputs. Arguments follow the listed inputs.
 * The optional toolchain overrides discovery for this invocation. Bundled
 * profiles supply their recorded system dependencies. Supply startup objects,
 * runtime libraries and entry-point flags explicitly when using a custom
 * toolchain.
 */
public record LinkRequest(
        Target target, OutputKind kind, Path output, List<Path> inputs,
        Toolchain toolchain, List<String> arguments) {

    public LinkRequest {
        target = Objects.requireNonNull(target, "target");
        kind = Objects.requireNonNull(kind, "kind");
        output = Options.path(output);
        if (output.getFileName() == null) {
            throw new IllegalArgumentException("Link output must be a file path");
        }
        inputs = Options.paths(inputs);
        if (inputs.contains(output)) {
            throw new IllegalArgumentException("Input and output must be different files");
        }
        arguments = Options.arguments(arguments);
    }

    public LinkRequest(Target target, OutputKind kind, Path output, List<Path> inputs,
                       List<String> arguments) {
        this(target, kind, output, inputs, null, arguments);
    }

    public LinkRequest(Target target, OutputKind kind, Path output, List<Path> inputs) {
        this(target, kind, output, inputs, null, List.of());
    }
}
