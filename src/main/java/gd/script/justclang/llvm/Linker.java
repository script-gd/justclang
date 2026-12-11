package gd.script.justclang.llvm;

import java.util.Objects;

/** Links LLVM IR modules in the same context. */
public final class Linker {
    private Linker() {}

    /**
     * Returns a linked module with the destination's identity and definitions from both inputs.
     * Each input retains its ownership and content, including when LLVM reports an error.
     */
    public static Module linkCopies(Module destination, Module source) {
        long dst = Objects.requireNonNull(destination, "destination").handle();
        long src = Objects.requireNonNull(source, "source").handle();
        return new Module(destination.context(), PassNative.linkCopies(dst, src));
    }
}
