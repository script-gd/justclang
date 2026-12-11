package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Loop-nesting queries over a function's current control-flow graph. */
public final class LoopInfo {
    enum LoopBlock { PARENT_HEADER, PREHEADER, LATCH }
    enum LoopBlocks { MEMBERS, SUBLOOP_HEADERS, UNIQUE_EXITS }

    private final Function function;
    private final FunctionAnalysisManager analyses;

    /** Uses a fresh loop analysis result for each query. */
    public LoopInfo(Function function) {
        this(function, null);
    }

    LoopInfo(Function function, FunctionAnalysisManager analyses) {
        this.function = Objects.requireNonNull(function, "function");
        this.analyses = analyses;
    }

    public int getLoopDepth(BasicBlock block) {
        return AnalysisNative.loopDepth(token(), function.handle(), id(block));
    }

    /** Returns the header of the innermost loop containing the block. */
    public Optional<BasicBlock> getLoopHeader(BasicBlock block) {
        return wrap(AnalysisNative.loopHeader(token(), function.handle(), id(block)));
    }

    public boolean isLoopHeader(BasicBlock block) {
        return getLoopHeader(block).filter(block::equals).isPresent();
    }

    /** Returns the innermost natural loop containing the block. */
    public Optional<Loop> getLoopFor(BasicBlock block) {
        return getLoopHeader(block).map(header -> new Loop(this, header));
    }

    public List<Loop> getTopLevelLoops() {
        return function.context().values(AnalysisNative.topLevelLoopHeaders(token(), function.handle()),
                BasicBlock.class).stream().map(header -> new Loop(this, header)).toList();
    }

    Optional<BasicBlock> getBlock(BasicBlock header, LoopBlock kind) {
        return wrap(AnalysisNative.loopBlock(token(), function.handle(), id(header), kind.ordinal()));
    }

    List<BasicBlock> getBlocks(BasicBlock header, LoopBlocks kind) {
        return function.context().values(AnalysisNative.loopBlocks(token(), function.handle(), id(header),
                kind.ordinal()), BasicBlock.class);
    }

    private Optional<BasicBlock> wrap(long id) {
        return Optional.ofNullable((BasicBlock) Value.wrap(function.context(), id));
    }

    private long id(BasicBlock block) {
        return function.context().check(block);
    }

    private long token() {
        return analyses == null ? 0 : analyses.token();
    }
}
