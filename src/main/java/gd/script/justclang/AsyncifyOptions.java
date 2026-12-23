package gd.script.justclang;

import java.util.ArrayList;
import java.util.List;

/** Immutable selection of imports and functions for Binaryen Asyncify. */
public final class AsyncifyOptions {
    private final List<String> arguments;

    private AsyncifyOptions(Builder builder) {
        if (!builder.only.isEmpty() && (!builder.add.isEmpty() || !builder.remove.isEmpty())) {
            throw new IllegalArgumentException("onlyFunction cannot be combined with addFunction or removeFunction");
        }
        if (builder.ignoreImports && !builder.imports.isEmpty()) {
            throw new IllegalArgumentException("ignoreImports conflicts with addImport");
        }
        var args = new ArrayList<String>();
        if (builder.ignoreImports) args.addAll(List.of("asyncify-ignore-imports", "1"));
        if (builder.ignoreIndirect) args.addAll(List.of("asyncify-ignore-indirect", "1"));
        if (builder.propagate) args.addAll(List.of("asyncify-propagate-addlist", "1"));
        addList(args, "asyncify-imports", builder.imports);
        addList(args, "asyncify-addlist", builder.add);
        addList(args, "asyncify-removelist", builder.remove);
        addList(args, "asyncify-onlylist", builder.only);
        arguments = List.copyOf(args);
    }

    private static void addList(List<String> args, String key, List<String> values) {
        if (!values.isEmpty()) args.addAll(List.of(key, String.join(",", values)));
    }

    String[] arguments() { return arguments.toArray(String[]::new); }

    /** By default all imports and indirect calls may suspend. */
    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private boolean ignoreImports;
        private boolean ignoreIndirect;
        private boolean propagate;
        private final List<String> imports = new ArrayList<>();
        private final List<String> add = new ArrayList<>();
        private final List<String> remove = new ArrayList<>();
        private final List<String> only = new ArrayList<>();

        private Builder() {}

        private static String name(String value) {
            Options.argument(value);
            if (value.isBlank() || !value.equals(value.strip()) || value.startsWith("@")
                    || value.contains(",") || value.contains("\n") || value.contains("\r")) {
                throw new IllegalArgumentException("Expected one Asyncify name or pattern");
            }
            return value;
        }

        /** Assume imports other than Asyncify's own control imports cannot suspend. */
        public Builder ignoreImports(boolean value) { ignoreImports = value; return this; }

        /** Only use when indirect calls cannot suspend or the relevant callers are explicitly covered. */
        public Builder ignoreIndirectCalls(boolean value) { ignoreIndirect = value; return this; }

        /** Propagate additions to callers during call graph analysis. */
        public Builder propagateAddList(boolean value) { propagate = value; return this; }

        /** Restrict suspending imports to the specified module.field patterns. */
        public Builder addImport(String pattern) { imports.add(name(pattern)); return this; }

        /** Also instrument a named function or wildcard pattern from the input name section. */
        public Builder addFunction(String pattern) { add.add(name(pattern)); return this; }

        /** Exclude a function or pattern from instrumentation. */
        public Builder removeFunction(String pattern) { remove.add(name(pattern)); return this; }

        /** Restrict instrumentation to the named functions or patterns. */
        public Builder onlyFunction(String pattern) { only.add(name(pattern)); return this; }

        public AsyncifyOptions build() { return new AsyncifyOptions(this); }
    }
}
