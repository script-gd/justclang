package gd.script.justclang.llvm;

/** LLVM's conservative summary of whether an instruction reads or writes a memory location. */
public enum ModRefInfo {
    NO_MOD_REF,
    REF,
    MOD,
    MOD_REF;

    private static final ModRefInfo[] VALUES = values();

    static ModRefInfo fromNative(int kind) {
        return VALUES[kind];
    }

    public boolean mayRead() {
        return this == REF || this == MOD_REF;
    }

    public boolean mayWrite() {
        return this == MOD || this == MOD_REF;
    }
}
