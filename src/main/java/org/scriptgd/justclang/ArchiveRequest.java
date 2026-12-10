package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Creates a deterministic static library from target object files. */
public record ArchiveRequest(Target target, Path output, List<Path> objects) {
    public ArchiveRequest {
        target = Objects.requireNonNull(target, "target");
        output = Options.path(output);
        objects = Options.paths(objects);
        if (objects.isEmpty()) {
            throw new IllegalArgumentException("A static archive needs at least one object file");
        }
        if (objects.contains(output)) {
            throw new IllegalArgumentException("Object and archive output must be different files");
        }
    }
}
