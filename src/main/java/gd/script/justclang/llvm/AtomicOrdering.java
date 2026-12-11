package gd.script.justclang.llvm;

/** LLVM memory ordering, from non-atomic through sequentially consistent. */
public enum AtomicOrdering {
    NOT_ATOMIC, UNORDERED, MONOTONIC, ACQUIRE, RELEASE, ACQUIRE_RELEASE, SEQUENTIALLY_CONSISTENT
}
