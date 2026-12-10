package org.scriptgd.justclang;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/** Controls native library loading and discovery of target resources. */
public final class Configuration {
    private final Path nativeLibrary;
    private final Path clangExecutable;
    private final Path cacheDirectory;
    private final boolean bundledNative;
    private final boolean bundledResources;
    private final Map<Target, Toolchain> toolchains;

    private Configuration(Builder builder) {
        nativeLibrary = Options.optionalPath(builder.nativeLibrary);
        clangExecutable = Options.optionalPath(builder.clangExecutable);
        cacheDirectory = Options.optionalPath(builder.cacheDirectory);
        bundledNative = builder.bundledNative;
        bundledResources = builder.bundledResources;
        toolchains = Map.copyOf(builder.toolchains);
        if (nativeLibrary == null && !bundledNative) {
            throw new IllegalArgumentException(
                    "Specify a native library when bundled native loading is disabled");
        }
    }

    public static Builder builder() { return new Builder(); }

    public Path nativeLibrary() { return nativeLibrary; }
    public Path clangExecutable() { return clangExecutable; }
    public Path cacheDirectory() { return cacheDirectory; }
    public boolean useBundledNative() { return bundledNative; }
    public boolean useBundledResources() { return bundledResources; }
    public Map<Target, Toolchain> toolchains() { return toolchains; }

    public static final class Builder {
        private Path nativeLibrary;
        private Path clangExecutable;
        private Path cacheDirectory;
        private boolean bundledNative = true;
        private boolean bundledResources = true;
        private final Map<Target, Toolchain> toolchains = new EnumMap<>(Target.class);

        private Builder() {}

        /** Loads this JNI library without looking up a bundled host library. */
        public Builder nativeLibrary(Path path) {
            nativeLibrary = Objects.requireNonNull(path);
            return this;
        }

        /**
         * Sets the executable identity used by Clang's driver for relative
         * discovery. This path is never executed and may be synthetic.
         */
        public Builder clangExecutable(Path path) {
            clangExecutable = Objects.requireNonNull(path);
            return this;
        }

        public Builder cacheDirectory(Path path) {
            cacheDirectory = Objects.requireNonNull(path);
            return this;
        }

        public Builder useBundledNative(boolean enabled) {
            bundledNative = enabled;
            return this;
        }

        public Builder useBundledResources(boolean enabled) {
            bundledResources = enabled;
            return this;
        }

        /** Uses this complete target configuration in place of bundled discovery. */
        public Builder toolchain(Target target, Toolchain paths) {
            toolchains.put(Objects.requireNonNull(target), Objects.requireNonNull(paths));
            return this;
        }

        public Configuration build() { return new Configuration(this); }
    }
}
