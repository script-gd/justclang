package gd.script.justclang;

/** The output format for LLVM IR emitted by Clang. */
public enum IrFormat {
    /** Human-readable LLVM assembly, conventionally written to a {@code .ll} file. */
    TEXT,
    /** Binary LLVM bitcode, conventionally written to a {@code .bc} file. */
    BITCODE
}
