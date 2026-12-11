package gd.script.justclang.llvm;

/** LLVM tail-call marker on a call instruction. */
public enum TailCallKind {
    NONE,
    TAIL,
    MUSTTAIL,
    NOTAIL
}
