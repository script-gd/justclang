package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;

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

    private static final Set<String> COFF_EMULATIONS = Set.of(
            "i386pe", "i386pep", "thumb2pe", "arm64pe", "arm64ecpe");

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
        validateArguments(target, arguments);
    }

    public LinkRequest(Target target, OutputKind kind, Path output, List<Path> inputs,
                       List<String> arguments) {
        this(target, kind, output, inputs, null, arguments);
    }

    public LinkRequest(Target target, OutputKind kind, Path output, List<Path> inputs) {
        this(target, kind, output, inputs, null, List.of());
    }

    private static void validateArguments(Target target, List<String> arguments) {
        for (int i = 0; i < arguments.size(); i++) {
            String argument = arguments.get(i);
            if (argument.startsWith("@")) {
                throw new IllegalArgumentException("Linker response files are unavailable. Pass each argument directly.");
            }
            if (argument.equals("-flavor") || argument.startsWith("-flavor=")) {
                throw new IllegalArgumentException("The target determines the linker flavor.");
            }
            if (target.family() == Target.Family.LINUX && argument.equals("-m")
                    && i + 1 < arguments.size() && COFF_EMULATIONS.contains(arguments.get(i + 1))) {
                throw new IllegalArgumentException("A COFF emulation requires a Windows link target.");
            }
            if (target.family() == Target.Family.WINDOWS
                    && (argument.startsWith("/") || argument.startsWith("-"))) {
                int prefixLength = argument.startsWith("/?") || argument.startsWith("-?") ? 2 : 1;
                String manifestInput = "manifestinput:";
                if (argument.regionMatches(true, prefixLength, manifestInput, 0, manifestInput.length())) {
                    throw new IllegalArgumentException("Manifest inputs can require an external linker tool.");
                }
            }
        }
    }
}
