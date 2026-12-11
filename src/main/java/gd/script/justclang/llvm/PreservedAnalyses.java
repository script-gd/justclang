package gd.script.justclang.llvm;

/** Describes which LLVM new pass manager analyses remain valid after a pass. */
public final class PreservedAnalyses {
    private static final PreservedAnalyses NONE = new PreservedAnalyses(0);
    private static final PreservedAnalyses ALL = new PreservedAnalyses(1);
    private static final PreservedAnalyses CFG = new PreservedAnalyses(2);

    private final int code;

    private PreservedAnalyses(int code) {
        this.code = code;
    }

    /** Invalidates all analyses affected by the pass. */
    public static PreservedAnalyses none() {
        return NONE;
    }

    /** Preserves all analyses, for example after a read-only pass. */
    public static PreservedAnalyses all() {
        return ALL;
    }

    /** Preserves analyses that depend only on the basic blocks and their CFG edges. */
    public static PreservedAnalyses preserveCFGAnalyses() {
        return CFG;
    }

    int nativeCode() {
        return code;
    }
}
