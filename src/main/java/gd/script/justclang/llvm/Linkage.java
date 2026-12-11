package gd.script.justclang.llvm;

/** LLVM GlobalValue linkage types. The order is shared with the JNI bridge. */
public enum Linkage {
    EXTERNAL,
    AVAILABLE_EXTERNALLY,
    LINK_ONCE_ANY,
    LINK_ONCE_ODR,
    WEAK_ANY,
    WEAK_ODR,
    APPENDING,
    INTERNAL,
    PRIVATE,
    EXTERNAL_WEAK,
    COMMON
}
