package gd.script.justclang.llvm;

import java.util.Optional;

/**
 * Cached LLVM function analyses for a Java pass callback.
 * Query them on the callback thread while the callback is active.
 * After an IR edit that invalidates an analysis, call {@link #invalidate()} on
 * the affected function's manager before querying that analysis again.
 */
public final class FunctionAnalysisManager {
    /** Unknown size for a pointer-based memory location query. */
    public static final long UNKNOWN_SIZE = -1;

    private final Function function;
    private final long token;
    private final Thread thread = Thread.currentThread();

    FunctionAnalysisManager(Function function, long token) {
        this.function = function;
        this.token = token;
    }

    /** Discards cached analyses of this function so the next query recomputes them. */
    public void invalidate() {
        AnalysisNative.invalidate(token(), functionId());
    }

    public DominatorTree getDominatorTree() {
        return new DominatorTree(function, this);
    }

    public PostDominatorTree getPostDominatorTree() {
        return new PostDominatorTree(function, this);
    }

    public LoopInfo getLoopInfo() {
        return new LoopInfo(function, this);
    }

    public boolean dominates(BasicBlock first, BasicBlock second) {
        return getDominatorTree().dominates(first, second);
    }

    /** Tests whether the definition dominates every use position in the instruction. */
    public boolean dominates(Value definition, Instruction user) {
        return getDominatorTree().dominates(definition, user);
    }

    public Optional<BasicBlock> getImmediateDominator(BasicBlock block) {
        return getDominatorTree().getImmediateDominator(block);
    }

    /** Returns zero for blocks outside loops. */
    public int getLoopDepth(BasicBlock block) {
        return getLoopInfo().getLoopDepth(block);
    }

    /** Finds the header of the innermost loop containing the block. */
    public Optional<BasicBlock> getLoopHeader(BasicBlock block) {
        return getLoopInfo().getLoopHeader(block);
    }

    /** Finds the preheader of the innermost loop, if it has one. */
    public Optional<BasicBlock> getLoopPreheader(BasicBlock block) {
        return getLoopInfo().getLoopFor(block).flatMap(Loop::getLoopPreheader);
    }

    /** Finds the latch of the innermost loop, if it has exactly one. */
    public Optional<BasicBlock> getLoopLatch(BasicBlock block) {
        return getLoopInfo().getLoopFor(block).flatMap(Loop::getLoopLatch);
    }

    /**
     * Queries alias analysis using the size and aliasing metadata of each access.
     * Each instruction must have a single memory location, such as a load or store.
     */
    public AliasResult alias(Instruction first, Instruction second) {
        return AliasResult.fromNative(AnalysisNative.aliasAccesses(token(), functionId(), id(first), id(second)));
    }

    /** Queries locations described by pointers and byte sizes. Use {@link #UNKNOWN_SIZE} when needed. */
    public AliasResult alias(Value firstPointer, long firstBytes, Value secondPointer, long secondBytes) {
        return AliasResult.fromNative(
                AnalysisNative.aliasPointers(token(), functionId(), id(firstPointer), firstBytes,
                        id(secondPointer), secondBytes));
    }

    /** Queries an instruction's possible read and write access to the given memory location. */
    public ModRefInfo getModRefInfo(Instruction access, Value pointer, long bytes) {
        return ModRefInfo.fromNative(AnalysisNative.modRef(token(), functionId(), id(access), id(pointer), bytes));
    }

    /**
     * Tests whether an integer, integer vector, or pointer is known to be nonzero when defined.
     * Pass null for a query without a specific program position.
     */
    public boolean isKnownNonZero(Value value, Instruction at) {
        return AnalysisNative.knownNonZero(token(), functionId(), id(value), at == null ? 0 : id(at));
    }

    /** Tests whether LLVM can rule out both undef and poison, optionally at a specific instruction. */
    public boolean isGuaranteedNotToBeUndefOrPoison(Value value, Instruction at) {
        return AnalysisNative.guaranteedDefined(token(), functionId(), id(value), at == null ? 0 : id(at));
    }

    private long functionId() {
        return function.handle();
    }

    private long id(Value value) {
        return function.context().check(value);
    }

    long token() {
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("LLVM function analyses belong to the active pass thread");
        }
        return token;
    }
}
