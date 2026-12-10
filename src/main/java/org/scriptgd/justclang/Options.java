package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

final class Options {
    private Options() {}

    static Path path(Path path) {
        return Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    }

    static Path optionalPath(Path path) {
        return path == null ? null : path(path);
    }

    static List<Path> paths(List<Path> paths) {
        return paths.stream().map(Options::path).toList();
    }

    static String argument(String value) {
        Objects.requireNonNull(value, "argument");
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Compiler and linker arguments cannot contain NUL");
        }
        return value;
    }

    static List<String> arguments(List<String> values) {
        return values.stream().map(Options::argument).toList();
    }
}
