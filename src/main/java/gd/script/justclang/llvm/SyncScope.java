package gd.script.justclang.llvm;

/** Built-in synchronization scopes for LLVM atomics. */
public enum SyncScope {
    SYSTEM(""), SINGLE_THREAD("singlethread");

    private final String nativeName;

    SyncScope(String nativeName) {
        this.nativeName = nativeName;
    }

    String nativeName() {
        return nativeName;
    }
}
