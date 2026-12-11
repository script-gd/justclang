package gd.script.justclang.llvm;

/** Operations supported by LLVM's atomic read-modify-write instruction. */
public enum AtomicRmwOperation {
    XCHG, ADD, SUB, AND, NAND, OR, XOR, MAX, MIN, UMAX, UMIN, FADD, FSUB, FMAX, FMIN,
    UINC_WRAP, UDEC_WRAP, USUB_COND, USUB_SAT
}
