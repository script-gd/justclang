package gd.script.justclang.llvm;

import gd.script.justclang.BitcodeLtoInfo;

import java.io.IOException;

/** Native operations registered by the JustClang library. */
final class PassNative {
    private PassNative() {}

    static native long parseModule(long context, String path) throws IOException;
    static native void writeModule(long module, String path, boolean bitcode) throws IOException;
    static native byte[] serializeModule(long module, boolean bitcode);
    static native void writeThinLtoBitcode(long module, String path) throws IOException;
    static native byte[] serializeThinLtoBitcode(long module);
    static native BitcodeLtoInfo inspectBitcode(String path) throws IOException;
    static native String verifyModule(long module);
    static native String printModule(long module);
    static native void configureModule(long module, String triple);
    static native String moduleTriple(long module);
    static native String moduleDataLayout(long module);
    static native void runModule(long module, Pipeline pipeline);
    static native void runFunction(long function, long expectedModule, Pipeline pipeline);
    static native long linkCopies(long destination, long source);

    // A step is an OptimizationLevel, LLVM pipeline text, a Java callback, or a function adaptor's pipeline.
    record Pipeline(Object[] steps) {}

    @FunctionalInterface
    interface Callback {
        int invoke(long unit, long analysisScope);
    }
}
