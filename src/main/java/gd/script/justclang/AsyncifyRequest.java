package gd.script.justclang;

import java.nio.file.Path;
import java.util.Objects;

/** Applies Asyncify to a linked Wasm module, writing a separate output file. */
public record AsyncifyRequest(Path input, Path output, AsyncifyOptions options) {
    public AsyncifyRequest {
        input = Options.path(input);
        output = Options.path(output);
        if (input.equals(output)) throw new IllegalArgumentException("Input and output must be different files");
        options = Objects.requireNonNull(options, "options");
    }

    public AsyncifyRequest(Path input, Path output) {
        this(input, output, AsyncifyOptions.builder().build());
    }
}
