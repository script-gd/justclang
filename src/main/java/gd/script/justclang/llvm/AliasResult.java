package gd.script.justclang.llvm;

/** LLVM's alias relationship between two memory locations. */
public enum AliasResult {
    NO_ALIAS,
    MAY_ALIAS,
    PARTIAL_ALIAS,
    MUST_ALIAS;

    private static final AliasResult[] VALUES = values();

    static AliasResult fromNative(int kind) {
        return VALUES[kind];
    }
}
