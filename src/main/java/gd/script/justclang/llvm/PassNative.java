package gd.script.justclang.llvm;

import java.io.IOException;

/** Native operations registered by the JustClang library. */
final class PassNative {
    private PassNative() {}

    static native long parseModule(long context, String path) throws IOException;
    static native void writeModule(long module, String path, boolean bitcode) throws IOException;
    static native byte[] serializeModule(long module, boolean bitcode);
    static native String verifyModule(long module);
    static native String printModule(long module);
    static native void configureModule(long module, String triple);
    static native String moduleTriple(long module);
    static native String moduleDataLayout(long module);
    static native void runModule(long module, int level, String[] pipelines);
    static native void runFunction(long function, long expectedModule, int level, String[] pipelines);
    static native long linkCopies(long destination, long source);
    static native boolean dominates(long function, long first, long second);
    static native long immediateDominator(long function, long block);
    static native int loopDepth(long function, long block);
    static native long loopHeader(long function, long block);
}
